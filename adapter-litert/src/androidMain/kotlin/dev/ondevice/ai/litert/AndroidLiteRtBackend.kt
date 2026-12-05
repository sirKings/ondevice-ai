package dev.ondevice.ai.litert

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.Role
import com.google.ai.edge.litertlm.ThinkingConfig
import dev.ondevice.ai.core.FailureReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Android CPU binding for the pinned LiteRT-LM SDK.
 *
 * Native initialization, rendering, and resource destruction run on [processingDispatcher],
 * which must not be Main. Calls return promptly and are serialized within this backend.
 * Every request uses a new conversation. Native callbacks never destroy native objects;
 * terminal callbacks run on the processing worker only after conversation cleanup.
 *
 * Cancellation requests native stop and drains its terminal acknowledgment before release.
 * The SDK provides no bounded wait API: a broken native cancellation can keep an operation
 * draining. Failed cleanup quarantines native resources until a successful [unload].
 * No jobs or private threads are kept running when there are no operations. The loaded
 * engine remains allocated until the owner explicitly unloads it.
 */
public class AndroidLiteRtBackend internal constructor(
    private val processingDispatcher: CoroutineDispatcher,
    private val engineFactory: AndroidEngineFactory,
) : LiteRtStructuredBackend {
    /** Creates the production Android CPU backend. Use a worker dispatcher for overrides. */
    public constructor(processingDispatcher: CoroutineDispatcher = Dispatchers.IO) :
        this(processingDispatcher, SdkEngineFactory)

    private val operations: Mutex = Mutex()
    private var engine: AndroidEngine? = null
    private var loadedModel: LiteRtModel? = null
    private var cleanupRequired: Boolean = false
    private val pendingConversations: MutableList<ConversationLease> = mutableListOf()

    public override fun load(
        model: LiteRtModel,
        callback: LiteRtCompletionCallback,
    ): LiteRtOperation {
        var created: AndroidEngine? = null
        return runOperation(
            failure = callback::onFailure,
            success = { callback.onSuccess() },
            cancellationCleanup = {
                val owned = created
                if (owned != null) releaseCreatedEngine(owned, model)
            },
        ) { operation ->
            if (engine != null || cleanupRequired || pendingConversations.isNotEmpty()) fail(FailureReason.INVALID_REQUEST)
            try {
                created = engineFactory.create(model)
                created!!.initialize()
                operation.ensureNotCancelled()
                engine = created
                loadedModel = model
            } catch (failure: Throwable) {
                val owned = created
                if (owned != null) {
                    withContext(NonCancellable) { releaseCreatedEngine(owned, model) }
                    created = null
                }
                throw LoadFailure(classifyLoadFailure(failure))
            }
        }
    }

    public override fun unload(callback: LiteRtCompletionCallback): LiteRtOperation =
        runOperation(
            failure = callback::onFailure,
            success = { callback.onSuccess() },
            cancellationWins = false,
        ) {
            // Retain failed cleanup handles so the owner can retry without releasing its lease.
            while (pendingConversations.isNotEmpty()) {
                pendingConversations.first().close()
                pendingConversations.removeAt(0)
            }
            try {
                engine?.close()
            } catch (failure: Throwable) {
                cleanupRequired = true
                throw failure
            }
            engine = null
            loadedModel = null
            cleanupRequired = false
        }

    public override fun countTokens(
        prompt: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation = countTokens(prompt, null, callback)

    public override fun countStructuredTokens(
        prompt: String,
        schemaJson: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation = countTokens(prompt, schemaJson, callback)

    private fun countTokens(
        prompt: String,
        schemaJson: String?,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation =
        runOperation(
            failure = callback::onFailure,
            success = { callback.onCount(it, false) },
        ) { operation ->
            val model = requireModel()
            val conversation = ConversationLease(requireEngine().conversation(model.maxOutputTokens, schemaJson != null))
            try {
                operation.ensureNotCancelled()
                val rendered = conversation.render(prompt)
                operation.ensureNotCancelled()
                val renderedBytes = rendered.encodeToByteArray().size.toLong()
                val schemaBytes = schemaJson?.encodeToByteArray()?.size?.toLong() ?: 0L
                estimateRenderedTokens(renderedBytes + schemaBytes)
            } finally {
                withContext(NonCancellable) { closeConversation(conversation) }
            }
        }

    public override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation = stream(prompt, null, maxOutputTokens, callback)

    public override fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation = stream(prompt, schemaJson, maxOutputTokens, callback)

    private fun stream(
        prompt: String,
        schemaJson: String?,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation =
        runOperation(
            failure = callback::onFailure,
            success = { callback.onCompleted(-1, -1) },
        ) { operation ->
            val model = requireModel()
            if (maxOutputTokens <= 0 || maxOutputTokens > model.maxOutputTokens) fail(FailureReason.INVALID_REQUEST)
            val conversation = ConversationLease(requireEngine().conversation(maxOutputTokens, schemaJson != null))
            val terminal = CompletableDeferred<NativeTerminal>()
            val listenerLock = Any()
            var callbackFailure: FailureReason? = null
            var started = false
            val listener =
                object : AndroidMessageListener {
                    override fun onDelta(text: String) {
                        synchronized(listenerLock) {
                            if (terminal.isCompleted || operation.isCancelled || callbackFailure != null) return
                            try {
                                if (text.isNotEmpty()) callback.onDelta(text)
                            } catch (_: Throwable) {
                                callbackFailure = FailureReason.PROTOCOL_VIOLATION
                                scheduleCancel(conversation)
                            }
                        }
                    }

                    override fun onInvalidContent() {
                        synchronized(listenerLock) {
                            if (terminal.isCompleted) return
                            callbackFailure = FailureReason.INVALID_OUTPUT
                            scheduleCancel(conversation)
                        }
                    }

                    override fun onDone() {
                        synchronized(listenerLock) {
                            terminal.complete(callbackFailure?.let(NativeTerminal::Failed) ?: NativeTerminal.Done)
                        }
                    }

                    override fun onError(reason: FailureReason) {
                        synchronized(listenerLock) {
                            terminal.complete(NativeTerminal.Failed(callbackFailure ?: reason))
                        }
                    }
                }
            try {
                operation.ensureNotCancelled()
                started = true
                try {
                    conversation.start(prompt, maxOutputTokens, listener, schemaJson)
                } catch (failure: Throwable) {
                    // The SDK promises callbacks only when starting returns normally.
                    started = false
                    throw failure
                }
                // Stop only after the SDK has registered its native tasks. Cancellation
                // accepted during start is replayed by setCancelAction.
                operation.setCancelAction { scheduleCancel(conversation) }
                when (val result = terminal.await()) {
                    NativeTerminal.Done -> Unit
                    is NativeTerminal.Failed -> fail(result.reason)
                }
                operation.ensureNotCancelled()
            } finally {
                withContext(NonCancellable) {
                    if (started && !terminal.isCompleted) {
                        conversation.cancel()
                        terminal.await()
                    }
                    operation.clearCancelAction()
                    // Complete runs inside the SDK callback; coordinate with the remainder
                    // of its Java listener before native deletion. The SDK's native session
                    // destructor then waits for the producing native task on this worker.
                    synchronized(listenerLock) { }
                    closeConversation(conversation)
                }
            }
        }

    private fun requireEngine(): AndroidEngine {
        if (cleanupRequired || pendingConversations.isNotEmpty()) fail(FailureReason.PROTOCOL_VIOLATION)
        return engine ?: fail(FailureReason.UNAVAILABLE)
    }

    private fun scheduleCancel(conversation: ConversationLease) {
        // cancel() may be called by UI code or a native callback. Native stop is
        // scheduled on the worker so neither caller can block on handle ownership.
        CoroutineScope(processingDispatcher).launch { conversation.cancel() }
    }

    private fun requireModel(): LiteRtModel {
        requireEngine()
        return loadedModel ?: fail(FailureReason.UNAVAILABLE)
    }

    private fun closeConversation(conversation: ConversationLease) {
        try {
            conversation.close()
        } catch (failure: Throwable) {
            if (conversation !in pendingConversations) pendingConversations += conversation
            throw failure
        }
    }

    private fun releaseCreatedEngine(
        owned: AndroidEngine,
        model: LiteRtModel,
    ) {
        try {
            owned.close()
            if (engine === owned) {
                engine = null
                loadedModel = null
                cleanupRequired = false
            }
        } catch (failure: Throwable) {
            // Failed-load cleanup still needs an explicit, confirmed unload before its
            // reservation can be released by the common lifecycle owner.
            engine = owned
            loadedModel = model
            cleanupRequired = true
            throw failure
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> runOperation(
        failure: (FailureReason) -> Unit,
        success: (T) -> Unit,
        cancellationCleanup: suspend () -> Unit = {},
        cancellationWins: Boolean = true,
        block: suspend (AndroidOperation) -> T,
    ): LiteRtOperation {
        val operation = AndroidOperation()
        val job =
            CoroutineScope(processingDispatcher).launch(start = CoroutineStart.ATOMIC) {
                val result =
                    try {
                        operations.withLock {
                            var outcome: OperationOutcome<T> =
                                try {
                                    operation.ensureNotCancelled()
                                    OperationOutcome.Success(block(operation))
                                } catch (error: Throwable) {
                                    OperationOutcome.Failed(classifyFailure(error))
                                }
                            val cancelled = operation.claimTerminal()
                            if (cancelled && (cancellationWins || outcome !is OperationOutcome.Success)) {
                                withContext(NonCancellable) { cancellationCleanup() }
                                outcome = OperationOutcome.Failed(FailureReason.UNAVAILABLE)
                            }
                            outcome
                        }
                    } catch (error: Throwable) {
                        operation.claimTerminal()
                        OperationOutcome.Failed(classifyFailure(error))
                    }
                // Terminal callbacks are synchronous notifications outside native callback
                // threads. A throwing terminal consumer never receives a second terminal.
                try {
                    when (result) {
                        is OperationOutcome.Success -> success(result.value)
                        is OperationOutcome.Failed -> failure(result.reason)
                    }
                } catch (_: Throwable) {
                    // Callbacks must not throw. Do not leak application or native diagnostics
                    // through a worker's uncaught-exception logger or issue a false completion.
                }
            }
        operation.attach(job)
        return operation
    }
}

private class AndroidOperation : LiteRtOperation {
    private val lock = Any()
    private var cancelled = false
    private var terminal = false
    private var job: Job? = null
    private var cancelAction: (() -> Unit)? = null

    val isCancelled: Boolean get() = synchronized(lock) { cancelled }

    override fun cancel() {
        val action =
            synchronized(lock) {
                if (terminal || cancelled) return
                cancelled = true
                job?.cancel()
                cancelAction
            }
        invokeQuietly(action)
    }

    fun attach(worker: Job) {
        synchronized(lock) {
            job = worker
            if (cancelled && !terminal) worker.cancel()
        }
    }

    fun setCancelAction(action: () -> Unit) {
        val run =
            synchronized(lock) {
                if (terminal) return
                cancelAction = action
                cancelled
            }
        if (run) invokeQuietly(action)
    }

    fun clearCancelAction() {
        synchronized(lock) { cancelAction = null }
    }

    fun claimTerminal(): Boolean =
        synchronized(lock) {
            terminal = true
            cancelAction = null
            cancelled
        }

    suspend fun ensureNotCancelled() {
        currentCoroutineContext().ensureActive()
        if (isCancelled) throw CancellationException("LiteRT operation cancelled")
    }
}

/** Protect native cancel and close from racing over the same handle. */
private class ConversationLease(
    private val conversation: AndroidConversation,
) {
    private val lock = Any()
    private var closed = false
    private var started = false
    private var stopRequested = false
    private var stopSent = false

    fun render(prompt: String): String = conversation.render(prompt)

    fun start(
        prompt: String,
        maxOutputTokens: Int,
        listener: AndroidMessageListener,
        schemaJson: String?,
    ) {
        conversation.start(prompt, maxOutputTokens, listener, schemaJson)
        synchronized(lock) {
            started = true
            stopIfReady()
        }
    }

    fun cancel() {
        synchronized(lock) {
            if (closed) return
            stopRequested = true
            stopIfReady()
        }
    }

    private fun stopIfReady() {
        if (!started || !stopRequested || stopSent) return
        stopSent = true
        try {
            conversation.cancel()
        } catch (_: Throwable) {
            // A cancellation request must never throw; native terminal acknowledgment
            // is still drained before ownership is released.
        }
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            conversation.close()
            closed = true
        }
    }
}

private sealed interface NativeTerminal {
    data object Done : NativeTerminal

    data class Failed(
        val reason: FailureReason,
    ) : NativeTerminal
}

private sealed interface OperationOutcome<out T> {
    data class Success<T>(
        val value: T,
    ) : OperationOutcome<T>

    data class Failed(
        val reason: FailureReason,
    ) : OperationOutcome<Nothing>
}

private class LoadFailure(
    val reason: FailureReason,
) : RuntimeException()

private fun fail(reason: FailureReason): Nothing = throw LoadFailure(reason)

private fun classifyLoadFailure(error: Throwable): FailureReason =
    try {
        when (error) {
            is LoadFailure -> error.reason
            is CancellationException -> FailureReason.UNAVAILABLE
            is LinkageError -> FailureReason.UNAVAILABLE
            is LiteRtLmJniException, is IOException, is IllegalArgumentException -> FailureReason.INVALID_REQUEST
            else -> FailureReason.PROTOCOL_VIOLATION
        }
    } catch (_: LinkageError) {
        // Resolving the SDK exception type can itself fail on an incompatible or
        // incomplete SDK classpath. Still issue a safe terminal notification.
        FailureReason.UNAVAILABLE
    }

private fun classifyFailure(error: Throwable): FailureReason =
    try {
        when (error) {
            is LoadFailure -> error.reason
            is CancellationException -> FailureReason.UNAVAILABLE
            is LinkageError -> FailureReason.UNAVAILABLE
            is LiteRtLmJniException -> FailureReason.INVALID_OUTPUT
            is IllegalArgumentException -> FailureReason.INVALID_REQUEST
            else -> FailureReason.PROTOCOL_VIOLATION
        }
    } catch (_: LinkageError) {
        FailureReason.UNAVAILABLE
    }

private fun invokeQuietly(action: (() -> Unit)?) {
    try {
        action?.invoke()
    } catch (_: Throwable) {
        // Best-effort signaling never releases ownership or reports completion.
    }
}

internal fun estimateRenderedTokens(bytes: Long): Int {
    if (bytes < 0 || bytes > Int.MAX_VALUE.toLong() - 64) fail(FailureReason.INVALID_REQUEST)
    return (bytes + 64).coerceAtLeast(1).toInt()
}

internal fun interface AndroidEngineFactory {
    fun create(model: LiteRtModel): AndroidEngine
}

internal interface AndroidEngine {
    fun initialize()

    fun conversation(
        maxOutputTokens: Int,
        structured: Boolean,
    ): AndroidConversation

    fun close()
}

internal interface AndroidConversation {
    fun render(prompt: String): String

    fun start(
        prompt: String,
        maxOutputTokens: Int,
        listener: AndroidMessageListener,
        schemaJson: String?,
    )

    fun cancel()

    fun close()
}

internal interface AndroidMessageListener {
    fun onDelta(text: String)

    fun onInvalidContent()

    fun onDone()

    fun onError(reason: FailureReason)
}

private object SdkEngineFactory : AndroidEngineFactory {
    override fun create(model: LiteRtModel): AndroidEngine = SdkAndroidEngine(Engine(model.androidEngineConfig()))
}

private class SdkAndroidEngine(
    private val engine: Engine,
) : AndroidEngine {
    override fun initialize() = engine.initialize()

    override fun conversation(
        maxOutputTokens: Int,
        structured: Boolean,
    ): AndroidConversation = SdkAndroidConversation(engine.createConversation(androidConversationConfig(maxOutputTokens, structured)))

    override fun close() {
        if (engine.isInitialized()) engine.close()
    }
}

private class SdkAndroidConversation(
    private val conversation: Conversation,
) : AndroidConversation {
    @OptIn(ExperimentalApi::class)
    override fun render(prompt: String): String = conversation.renderMessageIntoString(Message.user(prompt))

    override fun start(
        prompt: String,
        maxOutputTokens: Int,
        listener: AndroidMessageListener,
        schemaJson: String?,
    ) {
        conversation.sendMessageAsync(
            text = prompt,
            maxOutputToken = maxOutputTokens,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            responseFormat = androidResponseFormat(schemaJson),
            callback =
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        val text = androidTextChunk(message)
                        if (text == null) listener.onInvalidContent() else listener.onDelta(text)
                    }

                    override fun onDone() = listener.onDone()

                    override fun onError(throwable: Throwable) {
                        listener.onError(
                            if (throwable is CancellationException) FailureReason.UNAVAILABLE else FailureReason.INVALID_OUTPUT,
                        )
                    }
                },
        )
    }

    override fun cancel() = conversation.cancelProcess()

    override fun close() = conversation.close()
}

internal fun LiteRtModel.androidEngineConfig(): EngineConfig =
    EngineConfig(
        modelPath = path,
        backend = Backend.CPU(),
        maxNumTokens = contextWindowTokens,
    )

internal fun androidConversationConfig(
    maxOutputTokens: Int,
    structured: Boolean = false,
): ConversationConfig =
    ConversationConfig(
        tools = emptyList(),
        automaticToolCalling = false,
        channels = emptyList(),
        prefillPrefaceOnInit = false,
        maxOutputToken = maxOutputTokens,
        thinkingConfig = ThinkingConfig(enableThinking = false),
        enableResponseFormat = structured,
    )

internal fun androidResponseFormat(schemaJson: String?): ResponseFormat? = schemaJson?.let { ResponseFormat.json(it) }

internal fun androidTextChunk(message: Message): String? {
    if (message.role != Role.MODEL) return null
    if (message.toolCalls.isNotEmpty() || message.channels.isNotEmpty()) return null
    if (message.contents.contents.any { it !is Content.Text }) return null
    return message.contents.contents.joinToString("") { (it as Content.Text).text }
}
