package dev.ondevice.ai.sample.cmp

import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CmpChatState(
    val busy: Boolean = false,
    val preview: String = "",
    val reply: String = "",
    val notice: String? = null,
    val providerStatus: String? = null,
)

/**
 * Application-owned state survives screen recreation. Call send/stop from the UI thread.
 * A cancelled request remains busy until its provider's Flow has finished cleanup.
 */
class CmpChatController(
    private val scope: CoroutineScope,
    private val completionNotice: String = "Scripted response complete.",
) {
    private val mutableState = MutableStateFlow(CmpChatState())
    val state = mutableState.asStateFlow()
    private var active: Job? = null

    fun send(prompt: String) {
        if (mutableState.value.busy || prompt.isBlank()) return
        if (prompt.length > 2_000) {
            mutableState.update { it.copy(notice = "Enter a message of up to 2,000 characters.") }
            return
        }
        mutableState.value = CmpChatState(busy = true, providerStatus = mutableState.value.providerStatus)
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                var completed = false
                var failed = false
                try {
                    OnDeviceAi.stream(prompt).collect { event ->
                        when (event) {
                            is InferenceEvent.TextUpdated -> mutableState.update { it.copy(preview = event.text) }
                            is InferenceEvent.Completed -> {
                                completed = event.response.text.isNotBlank()
                                mutableState.update {
                                    it.copy(
                                        reply = event.response.text,
                                        notice = if (completed) completionNotice else "No complete response was returned.",
                                    )
                                }
                            }
                            is InferenceEvent.Failed -> {
                                failed = true
                                mutableState.update { it.copy(notice = "The example could not finish. Try again.") }
                            }
                            else -> Unit
                        }
                    }
                    if (!completed && !failed) {
                        mutableState.update { it.copy(notice = "No complete response was returned.") }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Native/provider diagnostics can contain private data; display a safe message.
                    mutableState.update { it.copy(notice = "The example could not finish. Try again.") }
                }
            }
        active = request
        request.invokeOnCompletion { cause ->
            mutableState.update {
                it.copy(
                    busy = false,
                    preview = "",
                    notice =
                        if (cause is CancellationException && it.reply.isEmpty()) {
                            "Stopped. Partial text was discarded."
                        } else {
                            it.notice
                        },
                )
            }
        }
        request.start()
    }

    fun stop() {
        active?.cancel()
    }

    fun showProviderStatus(message: String) {
        mutableState.update { it.copy(providerStatus = message) }
    }
}
