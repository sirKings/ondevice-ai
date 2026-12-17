package dev.ondevice.ai.experiment.vision

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.Role
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** States of this deliberately bounded, in-memory vision experiment. */
enum class VisionPhase { EMPTY, LOADING, READY, GENERATING, STOPPING, RESETTING, CLEANUP_REQUIRED, CLOSED }

/** Only complete responses are retained; a cancelled conversation is discarded. */
data class VisionTurn(
    val question: String,
    val answer: String,
)

/** Conflated UI state; paths identify app-owned files and must never be logged. */
data class VisionState(
    val phase: VisionPhase = VisionPhase.EMPTY,
    val modelLoaded: Boolean = false,
    val imagePath: String? = null,
    val turns: List<VisionTurn> = emptyList(),
    val preview: String = "",
    val notice: String = "Load the model, then choose an image.",
) {
    val busy: Boolean
        get() = phase in setOf(VisionPhase.LOADING, VisionPhase.GENERATING, VisionPhase.STOPPING, VisionPhase.RESETTING)

    val cleanupRequired: Boolean
        get() = phase == VisionPhase.CLEANUP_REQUIRED

    val canSend: Boolean
        get() = phase == VisionPhase.READY && imagePath != null && turns.size < VisionConversation.MAX_TURNS
}

/**
 * Owns one LiteRT engine and at most one native conversation. Call actions on the
 * owning scope's main dispatcher. Native operations run on [worker], including
 * initialization, cancellation and deletion. The scope must outlive [close].
 *
 * The selected image must be an immutable, normalized app-private file. Its owner
 * keeps it until image replacement or close finishes. The first message sends the
 * image and text; two follow-ups use the same native conversation and visual context.
 * There is no durable replay, token-count claim or portable SDK API in this spike.
 */
class VisionConversation internal constructor(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher,
    private val factory: VisionEngineFactory,
) {
    constructor(scope: CoroutineScope) : this(scope, Dispatchers.IO, SdkVisionEngineFactory)

    private val mutableState = MutableStateFlow(VisionState())
    val state: StateFlow<VisionState> = mutableState.asStateFlow()
    private var engine: VisionEngine? = null
    private var conversation: VisionNativeConversation? = null
    private var action: Job? = null
    private var actionRunning = false
    private var closing = false
    private var closeAction: Job? = null
    private var cleanupFailed = false

    /** Loads a previously verified model. The caller owns model/license verification. */
    fun load(
        modelPath: String,
        cacheDirectory: String? = null,
    ): Job? {
        if (!validPath(modelPath) || cacheDirectory?.let { !validPath(it) } == true) return null
        return launchAction(VisionPhase.LOADING) {
            releaseAll()
            try {
                engine = factory.create(modelPath, cacheDirectory)
                engine!!.initialize()
                currentCoroutineContext().ensureActive()
                mutableState.update { it.copy(modelLoaded = true, turns = emptyList(), preview = "") }
                idle("Model loaded. Choose an image and ask a question.")
            } catch (failure: Throwable) {
                withContext(NonCancellable) { releaseAll() }
                throw failure
            }
        }
    }

    /** Replaces the image only after the previous native conversation has closed. */
    fun selectImage(imagePath: String): Job? {
        if (!validPath(imagePath)) return null
        return launchAction(VisionPhase.RESETTING) {
            releaseConversation()
            mutableState.update { it.copy(imagePath = imagePath, turns = emptyList(), preview = "") }
            idle("Image selected. Ask a question, then up to two follow-ups.")
        }
    }

    /** Starts one bounded response. Repeated taps cannot enqueue hidden work. */
    fun send(prompt: String): Job? {
        if (closing || actionRunning || !state.value.canSend) return null
        val question = prompt.trim()
        if (question.isEmpty() || question.length > MAX_QUESTION_CHARACTERS) {
            mutableState.update { it.copy(notice = "Enter a question of 1–$MAX_QUESTION_CHARACTERS characters.") }
            return null
        }
        val imagePath = state.value.imagePath ?: return null
        return launchAction(VisionPhase.GENERATING) {
            val requestContext = currentCoroutineContext()
            val answer = generate(question, imagePath)
            val turn = VisionTurn(question, answer)
            val completed =
                mutableState.updateAndGet {
                    // Stop publishes STOPPING before cancelling the job. Commit and
                    // readiness must share one CAS so completion cannot overwrite Stop.
                    if (it.phase != VisionPhase.GENERATING || !requestContext.isActive) {
                        it
                    } else {
                        val turns = it.turns + turn
                        it.copy(
                            phase = VisionPhase.READY,
                            turns = turns,
                            preview = "",
                            notice =
                                if (turns.size == MAX_TURNS) {
                                    "Three turns complete. Start a new conversation to continue."
                                } else {
                                    "Response complete. Ask a follow-up about the same image."
                                },
                        )
                    }
                }
            if (completed.turns.lastOrNull() !== turn) throw CancellationException("Conversation stopped before commit")
        }
    }

    /** Requests cancellation; the UI stays busy until native acknowledgment and cleanup. */
    fun stop() {
        if (!actionRunning) return
        val owned = action ?: return
        mutableState.update { it.copy(phase = VisionPhase.STOPPING, preview = "", notice = "Stopping and clearing the conversation…") }
        owned.cancel()
    }

    /** Clears native history while retaining the selected image and loaded engine. */
    fun reset(): Job? =
        launchAction(VisionPhase.RESETTING) {
            releaseConversation()
            mutableState.update { it.copy(turns = emptyList(), preview = "") }
            idle("Conversation cleared. Ask a new question about the image.")
        }

    /**
     * Cancels/drains active work and closes native resources. Repeated calls share the
     * close job. A failed cleanup can be retried; handles stay quarantined meanwhile.
     */
    fun close(): Job {
        closeAction?.let { if (!it.isCompleted) return it }
        closing = true
        val pending = action.takeIf { actionRunning }
        stop()
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                withContext(NonCancellable + worker) {
                    pending?.join()
                    try {
                        releaseAll()
                        mutableState.value = VisionState(phase = VisionPhase.CLOSED, notice = "Model closed.")
                    } catch (_: Throwable) {
                        quarantine()
                    }
                }
            }
        closeAction = job
        job.start()
        return job
    }

    private fun launchAction(
        phase: VisionPhase,
        block: suspend () -> Unit,
    ): Job? {
        if (closing || actionRunning || cleanupFailed) return null
        mutableState.update {
            it.copy(
                phase = phase,
                preview = "",
                notice =
                    if (phase ==
                        VisionPhase.LOADING
                    ) {
                        "Loading model…"
                    } else {
                        "Working…"
                    },
            )
        }
        actionRunning = true
        // Enter try/finally immediately. Cancelling a merely queued LAZY/DEFAULT
        // coroutine can otherwise skip its body and strand the controller busy.
        val job =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    withContext(worker) { block() }
                } catch (_: CancellationException) {
                    withContext(NonCancellable + worker) {
                        try {
                            check(!cleanupFailed)
                            releaseConversation()
                            mutableState.update { it.copy(turns = emptyList(), preview = "") }
                            idle("Stopped. Conversation cleared; ask a new question about the image.")
                        } catch (_: Throwable) {
                            quarantine()
                        }
                    }
                } catch (_: Throwable) {
                    withContext(NonCancellable + worker) {
                        try {
                            check(!cleanupFailed)
                            releaseConversation()
                            mutableState.update { it.copy(turns = emptyList(), preview = "", modelLoaded = engine != null) }
                            idle("The model request failed. Check model/image compatibility and start a new conversation.")
                        } catch (_: Throwable) {
                            quarantine()
                        }
                    }
                } finally {
                    actionRunning = false
                }
            }
        action = job
        return job
    }

    private suspend fun generate(
        question: String,
        imagePath: String,
    ): String {
        val requestContext = currentCoroutineContext()
        val native = conversation ?: checkNotNull(engine).conversation().also { conversation = it }
        val callbackLock = Any()
        val signal = CompletableDeferred<Boolean>()
        val terminal = CompletableDeferred<Boolean>()
        val text = StringBuilder()
        var accepting = true
        var invalid = false
        var started = false
        var succeeded = false
        val listener =
            object : VisionListener {
                override fun delta(value: String) =
                    synchronized(callbackLock) {
                        if (!accepting || !requestContext.isActive || terminal.isCompleted) return@synchronized
                        if (value.length > MAX_RESPONSE_CHARACTERS - text.length) {
                            invalid = true
                            accepting = false
                            signal.complete(false)
                        } else {
                            text.append(value)
                            mutableState.update {
                                if (it.phase == VisionPhase.GENERATING && requestContext.isActive) {
                                    it.copy(preview = text.toString())
                                } else {
                                    it
                                }
                            }
                        }
                        Unit
                    }

                override fun invalidContent() =
                    synchronized(callbackLock) {
                        if (terminal.isCompleted) return@synchronized
                        invalid = true
                        accepting = false
                        signal.complete(false)
                        Unit
                    }

                override fun done() = finish(true)

                override fun error() = finish(false)

                private fun finish(success: Boolean) =
                    synchronized(callbackLock) {
                        accepting = false
                        terminal.complete(success)
                        signal.complete(success && !invalid)
                        Unit
                    }
            }
        try {
            requestContext.ensureActive()
            native.send(question, if (state.value.turns.isEmpty()) imagePath else null, listener)
            started = true
            check(signal.await())
            check(terminal.await())
            synchronized(callbackLock) {
                check(!invalid && text.isNotBlank())
            }
            requestContext.ensureActive()
            succeeded = true
            return text.toString()
        } finally {
            withContext(NonCancellable) {
                synchronized(callbackLock) { accepting = false }
                if (started && !terminal.isCompleted) {
                    // Deletion and image replacement wait for the native terminal callback.
                    // Upstream exposes no hard cancellation deadline.
                    // A cancel exception cannot establish that native work exited.
                    // Continue retaining its handles/image until the terminal event.
                    runCatching { native.cancel() }
                    terminal.await()
                }
                synchronized(callbackLock) { Unit }
                if (!succeeded) releaseConversation()
            }
        }
    }

    private fun releaseConversation() {
        try {
            conversation?.close()
            conversation = null
        } catch (failure: Throwable) {
            cleanupFailed = true
            throw failure
        }
    }

    private fun releaseAll() {
        try {
            releaseConversation()
            engine?.close()
            engine = null
            cleanupFailed = false
            mutableState.update { it.copy(modelLoaded = false) }
        } catch (failure: Throwable) {
            cleanupFailed = true
            throw failure
        }
    }

    private fun idle(notice: String) {
        mutableState.update {
            it.copy(phase = if (engine != null) VisionPhase.READY else VisionPhase.EMPTY, modelLoaded = engine != null, notice = notice)
        }
    }

    private fun quarantine() {
        cleanupFailed = true
        mutableState.update {
            it.copy(
                phase = VisionPhase.CLEANUP_REQUIRED,
                preview = "",
                notice = "Native cleanup failed. Close this experiment and reopen it before retrying.",
            )
        }
    }

    companion object {
        const val MAX_TURNS = 3
        const val MAX_QUESTION_CHARACTERS = 1024
        const val MAX_RESPONSE_CHARACTERS = 16_384

        private fun validPath(path: String) = path.startsWith('/') && '\u0000' !in path
    }
}

internal fun interface VisionEngineFactory {
    fun create(
        modelPath: String,
        cacheDirectory: String?,
    ): VisionEngine
}

internal interface VisionEngine {
    fun initialize()

    fun conversation(): VisionNativeConversation

    fun close()
}

internal interface VisionNativeConversation {
    /** Synchronous rejection guarantees no asynchronous work/callbacks were scheduled. */
    fun send(
        question: String,
        imagePath: String?,
        listener: VisionListener,
    )

    fun cancel()

    fun close()
}

internal interface VisionListener {
    fun delta(value: String)

    fun invalidContent()

    fun done()

    fun error()
}

private object SdkVisionEngineFactory : VisionEngineFactory {
    override fun create(
        modelPath: String,
        cacheDirectory: String?,
    ): VisionEngine =
        SdkVisionEngine(
            Engine(
                EngineConfig(
                    modelPath = modelPath,
                    backend = Backend.CPU(),
                    visionBackend = Backend.GPU(),
                    maxNumTokens = 4096,
                    maxNumImages = 1,
                    cacheDir = cacheDirectory,
                ),
            ),
        )
}

private class SdkVisionEngine(
    private val engine: Engine,
) : VisionEngine {
    override fun initialize() = engine.initialize()

    override fun conversation(): VisionNativeConversation =
        SdkVisionConversation(
            engine.createConversation(
                ConversationConfig(
                    tools = emptyList(),
                    automaticToolCalling = false,
                    channels = emptyList(),
                    prefillPrefaceOnInit = false,
                    maxOutputToken = 256,
                    thinkingConfig = ThinkingConfig(enableThinking = false),
                ),
            ),
        )

    override fun close() {
        if (engine.isInitialized()) engine.close()
    }
}

private class SdkVisionConversation(
    private val conversation: Conversation,
) : VisionNativeConversation {
    override fun send(
        question: String,
        imagePath: String?,
        listener: VisionListener,
    ) {
        val parts =
            if (imagePath ==
                null
            ) {
                Contents.of(Content.Text(question))
            } else {
                Contents.of(Content.ImageFile(imagePath), Content.Text(question))
            }
        conversation.sendMessageAsync(
            contents = parts,
            maxOutputToken = 256,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            callback =
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        if (message.role != Role.MODEL ||
                            message.toolCalls.isNotEmpty() ||
                            message.channels.isNotEmpty() ||
                            message.contents.contents.any { it !is Content.Text }
                        ) {
                            listener.invalidContent()
                        } else {
                            message.contents.contents.forEach { listener.delta((it as Content.Text).text) }
                        }
                    }

                    override fun onDone() = listener.done()

                    override fun onError(throwable: Throwable) = listener.error()
                },
        )
    }

    override fun cancel() = conversation.cancelProcess()

    override fun close() = conversation.close()
}
