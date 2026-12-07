package dev.ondevice.ai.sample

import dev.ondevice.ai.core.InferenceEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class QwenChatState(
    val prompt: String = "",
    val response: String = "",
    val status: String = "Model not loaded",
    val notice: String? = null,
    val busy: Boolean = false,
    val modelReady: Boolean = false,
    val maxOutputTokens: Int = 256,
)

/** All entry points and state publication use the application scope's Main dispatcher. */
class QwenChatController(
    private val scope: CoroutineScope,
    private val loadModel: suspend () -> Unit,
    private val unloadModel: suspend () -> Unit,
    private val stream: (String, Int) -> Flow<InferenceEvent>,
) {
    private val mutableState = MutableStateFlow(QwenChatState())
    val state: StateFlow<QwenChatState> = mutableState.asStateFlow()
    private val operations = Mutex()
    private var foreground = false
    private var loaded = false
    private var cleanupRequired = false
    private var generating = false
    private var operation: Job? = null
    private var release: Job? = null

    fun updatePrompt(prompt: String) {
        if (!state.value.busy && prompt.length <= 2_000) mutableState.value = state.value.copy(prompt = prompt)
    }

    fun selectOutputLimit(maxOutputTokens: Int) {
        if (!foreground || state.value.busy || release?.isActive == true || maxOutputTokens !in OUTPUT_LIMITS) return
        mutableState.value = state.value.copy(maxOutputTokens = maxOutputTokens)
    }

    fun onForeground() {
        foreground = true
        val previous = operation
        val previousRelease = release
        scope.launch {
            previous?.join()
            previousRelease?.join()
            if (foreground && !loaded && !state.value.busy) load()
        }
    }

    fun onBackground() {
        foreground = false
        val active = operation
        active?.cancel()
        mutableState.value =
            state.value.copy(
                busy = true,
                response = if (generating) "" else state.value.response,
                status = "Releasing model…",
            )
        release =
            scope.launch {
                // Cancellation of the provider collection drains native ownership before join returns.
                active?.join()
                operations.withLock {
                    if (foreground) {
                        mutableState.value =
                            state.value.copy(
                                busy = false,
                                modelReady = loaded && !cleanupRequired,
                                status = if (loaded && !cleanupRequired) "Ready" else "Model not loaded",
                            )
                        return@withLock
                    }
                    try {
                        unloadModel()
                        loaded = false
                        cleanupRequired = false
                        mutableState.value = state.value.copy(busy = false, modelReady = false, status = "Model paused")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        cleanupRequired = true
                        loaded = false
                        mutableState.value =
                            state.value.copy(
                                busy = false,
                                modelReady = false,
                                status = "Cleanup needs attention",
                                notice = "Model cleanup could not finish. Tap Load model to retry.",
                            )
                    }
                }
            }
    }

    fun load() {
        if (!foreground || state.value.busy || release?.isActive == true) return
        start { ensureLoaded() }
    }

    fun send() {
        val prompt = state.value.prompt.trim()
        if (!foreground || state.value.busy || release?.isActive == true || prompt.isEmpty() || prompt.length > 2_000) return
        val maxOutputTokens = state.value.maxOutputTokens
        start {
            ensureLoaded()
            mutableState.value = state.value.copy(response = "", status = "Generating…", notice = null)
            generating = true
            var completed = false
            stream(prompt, maxOutputTokens).collect { event ->
                currentCoroutineContext().ensureActive()
                if (!foreground) throw CancellationException()
                when (event) {
                    is InferenceEvent.TextUpdated -> mutableState.value = state.value.copy(response = event.text)
                    is InferenceEvent.Completed -> {
                        completed = true
                        mutableState.value =
                            state.value.copy(
                                response = event.response.text,
                                status = "Complete",
                                // Native usage/finish reason cannot establish whether the cap stopped
                                // generation. Keep this notice uncertain for every completed response.
                                notice = "Reply limit: $maxOutputTokens tokens. The reply may end at this limit.",
                            )
                    }
                    is InferenceEvent.Failed -> throw QwenUiFailure("Could not finish the response. Try a shorter message.")
                    is InferenceEvent.AttemptStarted, is InferenceEvent.AttemptFailed -> Unit
                }
            }
            if (!completed) throw QwenUiFailure("The response did not complete. Please try again.")
        }
    }

    fun stop() {
        val active = operation ?: return
        if (active.isCompleted) return
        mutableState.value = state.value.copy(status = "Stopping…")
        active.cancel()
        // start() keeps busy true until the cancelled collection and its native cleanup finish.
    }

    private fun start(block: suspend () -> Unit) {
        if (operation?.isCompleted == false || release?.isActive == true) return
        mutableState.value = state.value.copy(busy = true, notice = null)
        val next =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    operations.withLock { block() }
                } catch (cancelled: CancellationException) {
                    mutableState.value =
                        state.value.copy(
                            response = if (generating) "" else state.value.response,
                            status = if (foreground && loaded) "Stopped" else "Model paused",
                        )
                    throw cancelled
                } catch (failure: Exception) {
                    // A failed native operation may retain quarantined ownership. Retry cleanup
                    // before another load, even when the original failure happened during verification.
                    cleanupRequired = true
                    loaded = false
                    mutableState.value =
                        state.value.copy(
                            response = if (generating) "" else state.value.response,
                            status = "Could not complete",
                            notice = (failure as? QwenUiFailure)?.userMessage ?: "The model is unavailable. Tap Load model to retry.",
                        )
                } finally {
                    generating = false
                    operation = null
                    mutableState.value =
                        state.value.copy(
                            busy = release?.isActive == true,
                            modelReady = loaded && !cleanupRequired,
                        )
                }
            }
        operation = next
        next.start()
    }

    private suspend fun ensureLoaded() {
        currentCoroutineContext().ensureActive()
        if (!foreground) throw CancellationException()
        if (cleanupRequired) {
            unloadModel()
            cleanupRequired = false
            loaded = false
        }
        if (loaded) return
        mutableState.value = state.value.copy(status = "Loading model…", modelReady = false)
        loadModel()
        loaded = true
        mutableState.value = state.value.copy(status = "Ready", modelReady = true)
    }

    companion object {
        val OUTPUT_LIMITS: List<Int> = listOf(64, 128, 256, 512)
    }
}

internal class QwenUiFailure(
    val userMessage: String,
) : Exception(userMessage)
