@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.litert

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.resources.LocalInferenceResources
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.Foundation.NSCondition
import platform.Foundation.NSRecursiveLock
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait

/** Creates an explicitly loaded CPU provider for an app-installed `.litertlm` model. */
public fun createIosLiteRtProvider(
    model: LiteRtModel,
    resources: LocalInferenceResources,
    providerId: ProviderId = ProviderId("litert-local"),
): LiteRtProvider = LiteRtProvider(IosLiteRtBackend(), model, resources, providerId)

/**
 * Direct iOS C API binding. Each request owns a fresh conversation. All blocking
 * native work and terminal callbacks run on a worker; cancellation returns promptly
 * and joins its native stop action before draining or deleting the conversation.
 * Failed cleanup retains ownership and prevents inference until unload succeeds.
 * Discardable CPU weight caches live in the app's Caches/OnDeviceAI/LiteRT directory,
 * separated by the installed model's full path. Models may reside in read-only directories.
 */
public class IosLiteRtBackend internal constructor(
    private val runtime: IosLiteRtRuntime,
    private val processingDispatcher: CoroutineDispatcher,
) : LiteRtStructuredBackend {
    public constructor(processingDispatcher: CoroutineDispatcher = Dispatchers.Default) :
        this(CapiIosLiteRtRuntime(), processingDispatcher)

    private val operations = Mutex()
    private var engine: IosLiteRtEngine? = null
    private var loadedModel: LiteRtModel? = null
    private var cleanupRequired = false
    private val quarantined = mutableListOf<IosLiteRtConversation>()

    public override fun load(
        model: LiteRtModel,
        callback: LiteRtCompletionCallback,
    ): LiteRtOperation {
        var created: IosLiteRtEngine? = null
        return operation(
            failure = callback::onFailure,
            success = { callback.onSuccess() },
            cancellationCleanup = { if (created != null) cleanup() },
        ) { pending ->
            if (engine != null || cleanupRequired || quarantined.isNotEmpty()) iosLiteRtFail(FailureReason.INVALID_REQUEST)
            created = runtime.createEngine(model)
            engine = created
            loadedModel = model
            pending.requireActive()
        }
    }

    public override fun unload(callback: LiteRtCompletionCallback): LiteRtOperation =
        operation(callback::onFailure, { callback.onSuccess() }, cancellationWins = false) {
            cleanup()
        }

    public override fun countTokens(
        prompt: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation = count(prompt, null, callback)

    public override fun countStructuredTokens(
        prompt: String,
        schemaJson: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation = count(prompt, schemaJson, callback)

    private fun count(
        prompt: String,
        schemaJson: String?,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation =
        operation(callback::onFailure, { callback.onCount(it, false) }) { pending ->
            iosLiteRtSchema(schemaJson)
            val message = iosLiteRtUserMessage(prompt)
            val active = requireEngine()
            val conversation = active.conversation(schemaJson)
            try {
                pending.requireActive()
                val rendered = conversation.renderInput(message)
                pending.requireActive()
                val tokens = active.tokenize(rendered)
                if (tokens < 0) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
                // C rendering/tokenization is separate from the SDK's complete
                // CountTokens preprocessing, so this remains a conservative estimate.
                val reserve = schemaJson?.let { iosLiteRtUtf8(it, FailureReason.INVALID_REQUEST).size.toLong() + 64 } ?: 0L
                val total = tokens.toLong() + reserve
                if (total > Int.MAX_VALUE) iosLiteRtFail(FailureReason.INVALID_REQUEST)
                total.toInt()
            } finally {
                closeConversation(conversation)
            }
        }

    public override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation = generate(prompt, null, maxOutputTokens, callback)

    public override fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation = generate(prompt, schemaJson, maxOutputTokens, callback)

    private fun generate(
        prompt: String,
        schemaJson: String?,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation =
        operation(callback::onFailure, { callback.onCompleted(-1, -1) }) { pending ->
            iosLiteRtSchema(schemaJson)
            val message = iosLiteRtUserMessage(prompt)
            val active = requireEngine()
            val model = loadedModel ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
            if (maxOutputTokens <= 0 || maxOutputTokens > model.maxOutputTokens) iosLiteRtFail(FailureReason.INVALID_REQUEST)
            val conversation = active.conversation(schemaJson)
            val state = IosLiteRtStreamState(pending, callback)
            var startAttempted = false
            var failure: FailureReason? = null
            try {
                pending.setWakeUp(state::wake)
                pending.requireActive()
                startAttempted = true
                conversation.start(message, maxOutputTokens, schemaJson, state::receive)
                // Never overlap cancel with stream startup. A pending stop is
                // replayed as soon as native callback registration has returned.
                pending.installNativeCancellation(conversation::cancel)
                state.await()
                failure = state.failure
            } catch (error: Throwable) {
                failure = iosLiteRtReason(error)
            } finally {
                pending.retireCancellation()
                state.wake()
                try {
                    if (startAttempted) conversation.waitUntilDone()
                    closeConversation(conversation)
                } catch (error: Throwable) {
                    quarantine(conversation)
                    failure = iosLiteRtReason(error)
                }
            }
            failure?.let { iosLiteRtFail(it) }
            Unit
        }

    private fun requireEngine(): IosLiteRtEngine {
        if (cleanupRequired || quarantined.isNotEmpty()) iosLiteRtFail(FailureReason.UNAVAILABLE)
        return engine ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
    }

    private fun quarantine(conversation: IosLiteRtConversation) {
        if (conversation !in quarantined) quarantined += conversation
        cleanupRequired = true
    }

    private fun closeConversation(conversation: IosLiteRtConversation) {
        try {
            conversation.close()
        } catch (error: Throwable) {
            quarantine(conversation)
            throw error
        }
    }

    private fun cleanup() {
        try {
            while (quarantined.isNotEmpty()) {
                val conversation = quarantined.first()
                conversation.waitUntilDone()
                conversation.close()
                quarantined.removeAt(0)
            }
            engine?.close()
            engine = null
            loadedModel = null
            cleanupRequired = false
        } catch (error: Throwable) {
            cleanupRequired = true
            throw error
        }
    }

    private fun <T> operation(
        failure: (FailureReason) -> Unit,
        success: (T) -> Unit,
        cancellationCleanup: () -> Unit = {},
        cancellationWins: Boolean = true,
        action: (IosLiteRtOperation) -> T,
    ): LiteRtOperation {
        val pending = IosLiteRtOperation()
        CoroutineScope(processingDispatcher).launch {
            val result =
                operations.withLock {
                    var result: IosLiteRtOutcome<T> =
                        try {
                            if (cancellationWins) pending.requireActive()
                            IosLiteRtOutcome.Success(action(pending))
                        } catch (error: Throwable) {
                            IosLiteRtOutcome.Failed(iosLiteRtReason(error))
                        }
                    if (pending.retireCancellation() && cancellationWins) {
                        try {
                            cancellationCleanup()
                            if (result is IosLiteRtOutcome.Success) result = IosLiteRtOutcome.Failed(FailureReason.UNAVAILABLE)
                        } catch (error: Throwable) {
                            result = IosLiteRtOutcome.Failed(iosLiteRtReason(error))
                        }
                    }
                    result
                }
            // Never invoke application callbacks under the operation mutex or
            // native callback stack, and never issue a second terminal on throw.
            try {
                when (result) {
                    is IosLiteRtOutcome.Success -> success(result.value)
                    is IosLiteRtOutcome.Failed -> failure(result.reason)
                }
            } catch (_: Throwable) {
                // Native/app diagnostics remain private; native ownership is already drained.
            }
        }
        return pending
    }
}

internal interface IosLiteRtRuntime {
    fun createEngine(model: LiteRtModel): IosLiteRtEngine
}

internal interface IosLiteRtEngine {
    fun conversation(schemaJson: String?): IosLiteRtConversation

    fun tokenize(text: String): Int

    fun close()
}

internal interface IosLiteRtConversation {
    fun renderInput(message: String): String

    fun start(
        message: String,
        maxOutputTokens: Int,
        schemaJson: String?,
        receive: (IosLiteRtChunk) -> Unit,
    )

    fun cancel()

    fun waitUntilDone()

    fun close()
}

internal data class IosLiteRtChunk(
    val json: String? = null,
    val isFinal: Boolean = false,
    val failure: FailureReason? = null,
)

internal class IosLiteRtFailure(
    val reason: FailureReason,
) : Exception()

internal fun iosLiteRtFail(reason: FailureReason): Nothing = throw IosLiteRtFailure(reason)

internal fun iosLiteRtReason(error: Throwable): FailureReason = (error as? IosLiteRtFailure)?.reason ?: FailureReason.PROTOCOL_VIOLATION

private sealed interface IosLiteRtOutcome<out T> {
    data class Success<T>(
        val value: T,
    ) : IosLiteRtOutcome<T>

    data class Failed(
        val reason: FailureReason,
    ) : IosLiteRtOutcome<Nothing>
}

/** Joins native stop actions before allowing their captured handle to be freed. */
internal class IosLiteRtOperation : LiteRtOperation {
    private val condition = NSCondition()
    private var cancelled = false
    private var finished = false
    private var stopRequested = false
    private var dispatched = false
    private var pendingActions = 0
    private var nativeCancellation: (() -> Unit)? = null
    private var wakeUp: (() -> Unit)? = null

    val isCancelled: Boolean
        get() {
            condition.lock()
            return try {
                cancelled
            } finally {
                condition.unlock()
            }
        }

    override fun cancel() {
        condition.lock()
        if (!finished) cancelled = true
        condition.unlock()
        requestNativeStop()
    }

    fun requireActive() {
        if (isCancelled) iosLiteRtFail(FailureReason.UNAVAILABLE)
    }

    fun requestNativeStop() {
        condition.lock()
        if (finished) {
            condition.unlock()
            return
        }
        stopRequested = true
        val wake = wakeUp
        scheduleLocked()
        condition.unlock()
        if (wake != null) dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { wake() }
    }

    fun setWakeUp(wake: () -> Unit) {
        condition.lock()
        wakeUp = wake
        val alreadyStopped = stopRequested
        condition.unlock()
        if (alreadyStopped) dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { wake() }
    }

    fun installNativeCancellation(action: () -> Unit) {
        condition.lock()
        nativeCancellation = action
        scheduleLocked()
        condition.unlock()
    }

    private fun scheduleLocked() {
        val action = nativeCancellation ?: return
        if (!stopRequested || finished || dispatched) return
        dispatched = true
        pendingActions++
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) {
            try {
                action()
            } catch (_: Throwable) {
                // A stop request is not a drain acknowledgment. The worker must still wait.
            } finally {
                condition.lock()
                pendingActions--
                condition.broadcast()
                condition.unlock()
            }
        }
    }

    fun retireCancellation(): Boolean {
        condition.lock()
        finished = true
        nativeCancellation = null
        wakeUp = null
        while (pendingActions > 0) condition.wait()
        return try {
            cancelled
        } finally {
            condition.unlock()
        }
    }
}

private class IosLiteRtStreamState(
    private val pending: IosLiteRtOperation,
    private val callback: LiteRtStreamCallback,
) {
    private val lock = NSRecursiveLock()
    private val done = dispatch_semaphore_create(0)
    private var ended = false
    private var characters = 0
    private var storedFailure: FailureReason? = null

    val failure: FailureReason?
        get() {
            lock.lock()
            return try {
                storedFailure
            } finally {
                lock.unlock()
            }
        }

    fun receive(chunk: IosLiteRtChunk) {
        lock.lock()
        try {
            if (ended) return
            if (chunk.failure != null) {
                storedFailure = chunk.failure
                pending.requestNativeStop()
                finish()
                return
            }
            try {
                if (!pending.isCancelled) {
                    val delta = chunk.json?.let(::iosLiteRtTextDelta).orEmpty()
                    if (delta.length > 262_144 - characters) iosLiteRtFail(FailureReason.INVALID_OUTPUT)
                    characters += delta.length
                    if (delta.isNotEmpty()) callback.onDelta(delta)
                }
            } catch (error: Throwable) {
                storedFailure = iosLiteRtReason(error)
                pending.requestNativeStop()
                finish()
                return
            }
            if (chunk.isFinal) finish()
        } finally {
            lock.unlock()
        }
    }

    fun wake() {
        lock.lock()
        finish()
        lock.unlock()
    }

    fun await() {
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER)
    }

    private fun finish() {
        if (!ended) {
            ended = true
            dispatch_semaphore_signal(done)
        }
    }
}
