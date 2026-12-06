package dev.ondevice.ai.onnx

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import dev.ondevice.ai.core.FailureReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/** Official CPU ONNX Runtime binding. Constructing this object does not initialize the SDK. */
public class AndroidOnnxEmbeddingBackend internal constructor(
    private val runtime: OnnxCpuRuntime,
    dispatcher: CoroutineDispatcher,
) : OnnxEmbeddingBackend {
    public constructor() : this(OrtCpuRuntime(), Dispatchers.IO)

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private var busy = false
    private var session: OnnxCpuSession? = null
    private var model: OnnxEmbeddingModel? = null
    private val retiredRuns = mutableListOf<OnnxCpuRun>()

    public override fun load(
        model: OnnxEmbeddingModel,
        completion: OnnxCompletionCallback,
    ): OnnxOperation {
        val callback = completion
        val operation = NativeOperation()
        if (!claim()) {
            callback.onFailure(FailureReason.UNAVAILABLE)
            return operation
        }
        scope.launch {
            var reason: FailureReason? = null
            try {
                if (session != null || retiredRuns.isNotEmpty() || runtime.needsCleanup) throw CpuFailure(FailureReason.UNAVAILABLE)
                if (operation.cancelled) throw CpuFailure(FailureReason.UNAVAILABLE)
                session = runtime.open(model)
                this@AndroidOnnxEmbeddingBackend.model = model
                if (operation.cancelled) {
                    cleanup()
                    throw CpuFailure(FailureReason.UNAVAILABLE)
                }
            } catch (failure: Throwable) {
                reason = failure.safeReason()
            }
            finish(operation)
            if (reason == null) callback.onSuccess() else callback.onFailure(reason)
        }
        return operation
    }

    public override fun unload(completion: OnnxCompletionCallback): OnnxOperation {
        val callback = completion
        val operation = NativeOperation()
        if (!claim()) {
            callback.onFailure(FailureReason.UNAVAILABLE)
            return operation
        }
        scope.launch {
            val reason =
                try {
                    cleanup()
                    null
                } catch (failure: Throwable) {
                    failure.safeReason()
                }
            finish(operation)
            if (reason == null) callback.onSuccess() else callback.onFailure(reason)
        }
        return operation
    }

    public override fun embed(
        input: OnnxTokenInput,
        callback: OnnxEmbeddingCallback,
    ): OnnxOperation {
        val operation = NativeOperation()
        if (!claim()) {
            callback.onFailure(FailureReason.UNAVAILABLE)
            return operation
        }
        scope.launch {
            var run: OnnxCpuRun? = null
            var values: FloatArray? = null
            var reason: FailureReason? = null
            val configuration = model
            try {
                val loaded = session ?: throw CpuFailure(FailureReason.UNAVAILABLE)
                if (configuration == null || retiredRuns.isNotEmpty() || runtime.needsCleanup) throw CpuFailure(FailureReason.UNAVAILABLE)
                if (operation.cancelled) throw CpuFailure(FailureReason.UNAVAILABLE)
                if (input.sequenceLength > configuration.maxSequenceTokens ||
                    configuration.padToMaximum &&
                    input.sequenceLength != configuration.maxSequenceTokens ||
                    input.ids().any { it >= configuration.vocabularySize }
                ) {
                    throw CpuFailure(FailureReason.INVALID_REQUEST)
                }
                run = loaded.prepare(input)
                operation.attach(run)
                values = run.execute()
                if (operation.cancelled) reason = FailureReason.UNAVAILABLE
            } catch (failure: Throwable) {
                reason = failure.safeReason()
            } finally {
                operation.retire()
                run?.let {
                    try {
                        it.close()
                    } catch (_: Throwable) {
                        retiredRuns += it
                        reason = FailureReason.PROTOCOL_VIOLATION
                    }
                }
            }
            finish(operation)
            if (reason != null) {
                callback.onFailure(reason!!)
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
        if (failed || retiredRuns.isNotEmpty() || session != null || runtime.needsCleanup) throw CpuFailure(FailureReason.UNAVAILABLE)
    }

    private fun claim(): Boolean =
        synchronized(lock) {
            if (busy) {
                false
            } else {
                busy = true
                true
            }
        }

    private fun finish(operation: NativeOperation) {
        operation.finish()
        synchronized(lock) { busy = false }
    }
}

internal interface OnnxCpuRuntime {
    val needsCleanup: Boolean

    fun open(model: OnnxEmbeddingModel): OnnxCpuSession

    fun cleanup()
}

internal interface OnnxCpuSession : AutoCloseable {
    fun prepare(input: OnnxTokenInput): OnnxCpuRun
}

internal interface OnnxCpuRun : AutoCloseable {
    fun execute(): FloatArray

    fun terminate()
}

private class NativeOperation : OnnxOperation {
    private val lock = Any()
    private var stopped = false
    private var finished = false
    private var run: OnnxCpuRun? = null
    val cancelled: Boolean get() = synchronized(lock) { stopped }

    override fun cancel() {
        synchronized(lock) {
            if (!finished) {
                stopped = true
                try {
                    run?.terminate()
                } catch (_: Throwable) {
                    // The worker still drains before completion.
                }
            }
        }
    }

    fun attach(value: OnnxCpuRun) {
        synchronized(lock) {
            run = value
            if (stopped) {
                try {
                    value.terminate()
                } catch (_: Throwable) {
                    // Drain remains mandatory.
                }
            }
        }
    }

    fun retire() {
        synchronized(lock) { run = null }
    }

    fun finish() {
        synchronized(lock) {
            finished = true
            run = null
        }
    }
}

private class OrtCpuRuntime : OnnxCpuRuntime {
    private val retained = CloseGroup()
    override val needsCleanup: Boolean get() = !retained.empty

    override fun cleanup() = retained.close()

    override fun open(model: OnnxEmbeddingModel): OnnxCpuSession {
        val owned = CloseGroup()
        try {
            val environment = OrtEnvironment.getEnvironment(OrtLoggingLevel.ORT_LOGGING_LEVEL_FATAL, "ondevice-ai-embeddings")
            environment.setTelemetry(false)
            if (environment.version != model.runtimeVersion) throw CpuFailure(FailureReason.UNAVAILABLE)
            val options = OrtSession.SessionOptions().also(owned::add)
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            options.setIntraOpNumThreads(model.intraOpThreads)
            options.setInterOpNumThreads(1)
            options.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_FATAL)
            val session = environment.createSession(model.path, options).also(owned::add)
            validateSession(session, model)
            options.close()
            owned.remove(options)
            owned.remove(session)
            return OrtCpuSession(environment, session, model)
        } catch (failure: Throwable) {
            try {
                owned.close()
            } catch (_: Throwable) {
                retained.take(owned)
                throw CpuFailure(FailureReason.PROTOCOL_VIOLATION)
            }
            throw failure
        }
    }
}

private class OrtCpuSession(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
    private val model: OnnxEmbeddingModel,
) : OnnxCpuSession {
    private val retained = CloseGroup()
    private var closed = false

    override fun prepare(input: OnnxTokenInput): OnnxCpuRun {
        if (!retained.empty) throw CpuFailure(FailureReason.UNAVAILABLE)
        val owned = CloseGroup()
        try {
            val options = OrtSession.RunOptions().also(owned::add)
            val shape = longArrayOf(1, input.sequenceLength.toLong())
            val inputs = linkedMapOf<String, OnnxTensor>()

            fun tensor(
                name: String,
                values: LongArray,
            ) {
                inputs[name] =
                    OnnxTensor.createTensor(environment, LongBuffer.wrap(values), shape).also(owned::add)
            }
            tensor(model.inputIdsName, input.ids())
            tensor(model.attentionMaskName, input.mask())
            model.tokenTypeIdsName?.let { tensor(it, input.types()) }
            val size = input.sequenceLength * model.dimensions
            val buffer = ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val output =
                OnnxTensor
                    .createTensor(
                        environment,
                        buffer,
                        longArrayOf(1, input.sequenceLength.toLong(), model.dimensions.toLong()),
                    ).also(owned::add)
            return OrtCpuRun(session, model.outputName, inputs, options, output, buffer, size, owned)
        } catch (failure: Throwable) {
            try {
                owned.close()
            } catch (_: Throwable) {
                retained.take(owned)
                throw CpuFailure(FailureReason.PROTOCOL_VIOLATION)
            }
            throw failure
        }
    }

    override fun close() {
        retained.close()
        if (!closed) {
            session.close()
            closed = true
        }
    }
}

private class OrtCpuRun(
    private val session: OrtSession,
    private val outputName: String,
    private val inputs: Map<String, OnnxTensor>,
    private val options: OrtSession.RunOptions,
    private val output: OnnxTensor,
    private val buffer: FloatBuffer,
    private val size: Int,
    private val owned: CloseGroup,
) : OnnxCpuRun {
    override fun execute(): FloatArray {
        session.run(inputs, emptySet(), mapOf(outputName to output), options).also(owned::add)
        return FloatArray(size).also { buffer.duplicate().apply { position(0) }.get(it) }
    }

    override fun terminate() = options.setTerminate(true)

    override fun close() = owned.close()
}

private fun validateSession(
    session: OrtSession,
    model: OnnxEmbeddingModel,
) {
    val names = listOfNotNull(model.inputIdsName, model.attentionMaskName, model.tokenTypeIdsName).toSet()
    if (session.inputInfo.keys != names) throw CpuFailure(FailureReason.INVALID_REQUEST)

    fun sequence(value: Long): Boolean = value == -1L || model.padToMaximum && value == model.maxSequenceTokens.toLong()
    for (node in session.inputInfo.values) {
        val tensor = node.info as? TensorInfo ?: throw CpuFailure(FailureReason.INVALID_REQUEST)
        if (tensor.type != OnnxJavaType.INT64 ||
            tensor.shape.size != 2 ||
            tensor.shape[0] !in longArrayOf(-1, 1) ||
            !sequence(tensor.shape[1])
        ) {
            throw CpuFailure(FailureReason.INVALID_REQUEST)
        }
    }
    val tensor = session.outputInfo[model.outputName]?.info as? TensorInfo ?: throw CpuFailure(FailureReason.INVALID_REQUEST)
    if (tensor.type != OnnxJavaType.FLOAT ||
        tensor.shape.size != 3 ||
        tensor.shape[0] !in longArrayOf(-1, 1) ||
        !sequence(tensor.shape[1]) ||
        tensor.shape[2] != model.dimensions.toLong()
    ) {
        throw CpuFailure(FailureReason.INVALID_REQUEST)
    }
}

private class CloseGroup {
    private val values = mutableListOf<AutoCloseable>()
    val empty: Boolean get() = values.isEmpty()

    fun add(value: AutoCloseable) {
        values += value
    }

    fun remove(value: AutoCloseable) {
        values.remove(value)
    }

    fun take(other: CloseGroup) {
        values += other.values
        other.values.clear()
    }

    fun close() {
        var failed = false
        for (index in values.indices.reversed()) {
            try {
                values[index].close()
                values.removeAt(index)
            } catch (_: Throwable) {
                failed = true
            }
        }
        if (failed) throw CpuFailure(FailureReason.UNAVAILABLE)
    }
}

private class CpuFailure(
    val reason: FailureReason,
) : Exception()

private fun Throwable.safeReason(): FailureReason =
    when (this) {
        is CpuFailure -> reason
        is OrtException ->
            when (code) {
                OrtException.OrtErrorCode.ORT_INVALID_ARGUMENT,
                OrtException.OrtErrorCode.ORT_INVALID_GRAPH,
                OrtException.OrtErrorCode.ORT_INVALID_PROTOBUF,
                -> FailureReason.INVALID_REQUEST
                else -> FailureReason.UNAVAILABLE
            }
        is IllegalArgumentException -> FailureReason.INVALID_REQUEST
        is LinkageError -> FailureReason.UNAVAILABLE
        else -> FailureReason.PROTOCOL_VIOLATION
    }
