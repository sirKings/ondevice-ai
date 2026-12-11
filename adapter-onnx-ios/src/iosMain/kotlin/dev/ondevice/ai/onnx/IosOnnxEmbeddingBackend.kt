@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.onnx

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.onnx.cinterop.OAIOnnxCancel
import dev.ondevice.ai.onnx.cinterop.OAIOnnxDeleteRun
import dev.ondevice.ai.onnx.cinterop.OAIOnnxDeleteSession
import dev.ondevice.ai.onnx.cinterop.OAIOnnxExecute
import dev.ondevice.ai.onnx.cinterop.OAIOnnxLoad
import dev.ondevice.ai.onnx.cinterop.OAIOnnxOutput
import dev.ondevice.ai.onnx.cinterop.OAIOnnxPrepare
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.Foundation.NSLock

/**
 * Creates a local CPU provider backed by the statically linked iOS ONNX runtime.
 * Construction does not read model files, initialize ONNX, or reserve model memory.
 * The application explicitly calls [OnnxEmbeddingProvider.load] and [OnnxEmbeddingProvider.unload].
 */
public fun createIosOnnxEmbeddingProvider(
    model: OnnxEmbeddingModel,
    tokenizer: BertWordPieceTokenizer,
    resources: LocalInferenceResources,
    providerId: ProviderId = ProviderId("onnx-local-embeddings"),
): OnnxEmbeddingProvider = OnnxEmbeddingProvider(IosOnnxEmbeddingBackend(), model, tokenizer, resources, providerId)

/**
 * iOS CPU binding with explicit session ownership. Native work runs off the calling thread.
 * Cancellation requests termination; the terminal callback follows native drain and run cleanup.
 */
public class IosOnnxEmbeddingBackend internal constructor(
    private val runtime: IosOnnxCpuRuntime,
    dispatcher: CoroutineDispatcher,
) : OnnxEmbeddingBackend {
    public constructor() : this(OrtIosCpuRuntime(), Dispatchers.Default)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = NSLock()
    private var busy = false
    private var session: IosOnnxCpuSession? = null
    private var model: OnnxEmbeddingModel? = null
    private val retiredRuns = mutableListOf<IosOnnxCpuRun>()

    public override fun load(
        model: OnnxEmbeddingModel,
        completion: OnnxCompletionCallback,
    ): OnnxOperation {
        val operation = IosOnnxOperation()
        if (!claim()) {
            completion.onFailure(FailureReason.UNAVAILABLE)
            return operation
        }
        scope.launch {
            var candidate: IosOnnxCpuSession? = null
            var reason: FailureReason? = null
            try {
                if (session != null || retiredRuns.isNotEmpty() || runtime.needsCleanup || operation.cancelled) {
                    throw IosOnnxFailure(FailureReason.UNAVAILABLE)
                }
                candidate = runtime.open(model)
            } catch (failure: Throwable) {
                reason = failure.iosOnnxReason()
            }
            // Retire cancellation before publishing the session. A cancellation that
            // won the race must dispose the new session before its terminal callback.
            val cancelled = operation.retireCancellation()
            if (candidate != null) {
                session = candidate
                this@IosOnnxEmbeddingBackend.model = model
                if (cancelled || reason != null) {
                    try {
                        cleanup()
                    } catch (_: Throwable) {
                        reason = FailureReason.PROTOCOL_VIOLATION
                    }
                }
            }
            release()
            val terminalReason = reason ?: if (cancelled) FailureReason.UNAVAILABLE else null
            if (terminalReason == null) completion.onSuccess() else completion.onFailure(terminalReason)
        }
        return operation
    }

    public override fun unload(completion: OnnxCompletionCallback): OnnxOperation {
        val operation = IosOnnxOperation()
        if (!claim()) {
            completion.onFailure(FailureReason.UNAVAILABLE)
            return operation
        }
        scope.launch {
            val reason =
                try {
                    cleanup()
                    null
                } catch (failure: Throwable) {
                    failure.iosOnnxReason()
                }
            operation.retireCancellation()
            release()
            // Unload completes cleanup even when its caller cancelled the request.
            if (reason == null) completion.onSuccess() else completion.onFailure(reason)
        }
        return operation
    }

    public override fun embed(
        input: OnnxTokenInput,
        callback: OnnxEmbeddingCallback,
    ): OnnxOperation {
        val operation = IosOnnxOperation()
        if (!claim()) {
            callback.onFailure(FailureReason.UNAVAILABLE)
            return operation
        }
        scope.launch {
            var run: IosOnnxCpuRun? = null
            var values: FloatArray? = null
            var reason: FailureReason? = null
            val configuration = model
            try {
                val loaded = session ?: throw IosOnnxFailure(FailureReason.UNAVAILABLE)
                if (configuration == null || retiredRuns.isNotEmpty() || runtime.needsCleanup || operation.cancelled) {
                    throw IosOnnxFailure(FailureReason.UNAVAILABLE)
                }
                if (input.sequenceLength > configuration.maxSequenceTokens ||
                    configuration.padToMaximum &&
                    input.sequenceLength != configuration.maxSequenceTokens ||
                    input.ids().any { it >= configuration.vocabularySize }
                ) {
                    throw IosOnnxFailure(FailureReason.INVALID_REQUEST)
                }
                run = loaded.prepare(input)
                operation.attach(run)
                values = run.execute()
            } catch (failure: Throwable) {
                reason = failure.iosOnnxReason()
            } finally {
                // Holding the operation lock joins any in-flight terminate call.
                // No later cancellation can touch run options after this detach.
                operation.detach()
                run?.let {
                    try {
                        it.close()
                    } catch (_: Throwable) {
                        retiredRuns += it
                        reason = FailureReason.PROTOCOL_VIOLATION
                    }
                }
            }
            val cancelled = operation.retireCancellation()
            release()
            val terminalReason = reason ?: if (cancelled) FailureReason.UNAVAILABLE else null
            if (terminalReason != null) {
                callback.onFailure(terminalReason)
            } else {
                callback.onOutput(checkNotNull(values), input.sequenceLength, checkNotNull(configuration).dimensions)
            }
        }
        return operation
    }

    private fun cleanup() {
        var failed = false
        val iterator = retiredRuns.iterator()
        while (iterator.hasNext()) {
            try {
                iterator.next().close()
                iterator.remove()
            } catch (_: Throwable) {
                failed = true
            }
        }
        if (retiredRuns.isEmpty()) {
            try {
                session?.close()
                session = null
                model = null
            } catch (_: Throwable) {
                failed = true
            }
        }
        try {
            runtime.cleanup()
        } catch (_: Throwable) {
            failed = true
        }
        if (failed || retiredRuns.isNotEmpty() || session != null || runtime.needsCleanup) {
            throw IosOnnxFailure(FailureReason.UNAVAILABLE)
        }
    }

    private fun claim(): Boolean =
        lock.iosOnnxLocked {
            if (busy) false else true.also { busy = true }
        }

    private fun release() {
        lock.iosOnnxLocked { busy = false }
    }
}

internal interface IosOnnxCpuRuntime {
    val needsCleanup: Boolean

    fun open(model: OnnxEmbeddingModel): IosOnnxCpuSession

    fun cleanup()
}

internal interface IosOnnxCpuSession {
    fun prepare(input: OnnxTokenInput): IosOnnxCpuRun

    fun close()
}

internal interface IosOnnxCpuRun {
    fun execute(): FloatArray

    fun terminate()

    fun close()
}

private class IosOnnxOperation : OnnxOperation {
    private val lock = NSLock()
    private var stopped = false
    private var finished = false
    private var run: IosOnnxCpuRun? = null
    val cancelled: Boolean get() = lock.iosOnnxLocked { stopped }

    override fun cancel() {
        lock.iosOnnxLocked {
            if (!finished && !stopped) {
                stopped = true
                terminate()
            }
        }
    }

    fun attach(value: IosOnnxCpuRun) {
        lock.iosOnnxLocked {
            run = value
            if (stopped) terminate()
        }
    }

    fun detach() {
        lock.iosOnnxLocked { run = null }
    }

    fun retireCancellation(): Boolean =
        lock.iosOnnxLocked {
            finished = true
            run = null
            stopped
        }

    private fun terminate() {
        try {
            run?.terminate()
        } catch (_: Throwable) {
            // The worker still drains and cleans up before the terminal callback.
        }
    }
}

private class OrtIosCpuRuntime : IosOnnxCpuRuntime {
    override val needsCleanup: Boolean get() = false

    override fun cleanup() = Unit

    override fun open(model: OnnxEmbeddingModel): IosOnnxCpuSession =
        memScoped {
            val output = alloc<COpaquePointerVar>()
            output.value = null
            iosOnnxCheck(
                OAIOnnxLoad(
                    model.path.cstr.ptr,
                    model.runtimeVersion.cstr.ptr,
                    model.dimensions,
                    model.vocabularySize,
                    model.maxSequenceTokens,
                    if (model.padToMaximum) 1 else 0,
                    model.intraOpThreads,
                    model.inputIdsName.cstr.ptr,
                    model.attentionMaskName.cstr.ptr,
                    model.tokenTypeIdsName?.cstr?.ptr,
                    model.outputName.cstr.ptr,
                    output.ptr.reinterpret(),
                ),
            )
            OrtIosCpuSession(output.value ?: throw IosOnnxFailure(FailureReason.PROTOCOL_VIOLATION), model.dimensions)
        }
}

private class OrtIosCpuSession(
    private var handle: COpaquePointer?,
    private val dimensions: Int,
) : IosOnnxCpuSession {
    override fun prepare(input: OnnxTokenInput): IosOnnxCpuRun {
        val active = requireOpen()
        val ids = input.ids()
        val mask = input.mask()
        val types = input.types()
        return memScoped {
            val output = alloc<COpaquePointerVar>()
            output.value = null
            ids.usePinned { a ->
                mask.usePinned { b ->
                    types.usePinned { c ->
                        iosOnnxCheck(
                            OAIOnnxPrepare(
                                active.reinterpret(),
                                a.addressOf(0),
                                b.addressOf(0),
                                c.addressOf(0),
                                input.sequenceLength,
                                output.ptr.reinterpret(),
                            ),
                        )
                    }
                }
            }
            OrtIosCpuRun(
                this@OrtIosCpuSession,
                output.value ?: throw IosOnnxFailure(FailureReason.PROTOCOL_VIOLATION),
                input.sequenceLength * dimensions,
            )
        }
    }

    fun requireOpen(): COpaquePointer = handle ?: throw IosOnnxFailure(FailureReason.UNAVAILABLE)

    override fun close() {
        handle?.let { OAIOnnxDeleteSession(it.reinterpret()) }
        handle = null
    }
}

private class OrtIosCpuRun(
    private val owner: OrtIosCpuSession,
    private var handle: COpaquePointer?,
    private val count: Int,
) : IosOnnxCpuRun {
    override fun execute(): FloatArray {
        owner.requireOpen()
        val active = handle ?: throw IosOnnxFailure(FailureReason.UNAVAILABLE)
        iosOnnxCheck(OAIOnnxExecute(active.reinterpret()))
        val values = OAIOnnxOutput(active.reinterpret()) ?: throw IosOnnxFailure(FailureReason.PROTOCOL_VIOLATION)
        return FloatArray(count) { values[it] }
    }

    override fun terminate() {
        handle?.let { iosOnnxCheck(OAIOnnxCancel(it.reinterpret())) }
    }

    override fun close() {
        handle?.let { OAIOnnxDeleteRun(it.reinterpret()) }
        handle = null
    }
}

private class IosOnnxFailure(
    val reason: FailureReason,
) : Exception()

private fun Throwable.iosOnnxReason(): FailureReason =
    when (this) {
        is IosOnnxFailure -> reason
        is IllegalArgumentException -> FailureReason.INVALID_REQUEST
        else -> FailureReason.PROTOCOL_VIOLATION
    }

private fun iosOnnxCheck(status: Int) {
    if (status != 0) {
        throw IosOnnxFailure(
            when (status) {
                1 -> FailureReason.INVALID_REQUEST
                3 -> FailureReason.PROTOCOL_VIOLATION
                else -> FailureReason.UNAVAILABLE
            },
        )
    }
}

private inline fun <T> NSLock.iosOnnxLocked(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}
