package dev.ondevice.ai.sample

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal const val BASIC_SETUP_NOTICE =
    "Gemini is not configured. Add src/demo/google-services.json and follow the Firebase setup in the sample README."

data class BasicChatState(
    val busy: Boolean = false,
    val preview: String = "",
    val reply: String = "",
    val notice: String? = null,
)

/** Application-owned so recreation cannot start a new request before cancelled native work drains. */
class BasicChatController(
    private val scope: CoroutineScope,
    val isScripted: Boolean = BuildConfig.TEST_HOST,
    val isConfigured: Boolean = true,
) {
    private val mutableState = MutableStateFlow(BasicChatState())
    val state = mutableState.asStateFlow()
    private var active: Job? = null

    fun send(prompt: String) {
        if (mutableState.value.busy || prompt.isBlank()) return
        if (!isConfigured) {
            mutableState.update { it.copy(notice = BASIC_SETUP_NOTICE) }
            return
        }
        if (prompt.length > 2_000) {
            mutableState.update { it.copy(notice = "Enter a message of up to 2,000 characters.") }
            return
        }
        mutableState.value = BasicChatState(busy = true)
        active =
            scope.launch {
                var completed = false
                try {
                    OnDeviceAi.stream(prompt).collect { event ->
                        when (event) {
                            is InferenceEvent.TextUpdated -> mutableState.update { it.copy(preview = event.text) }
                            is InferenceEvent.Completed -> {
                                if (event.response.text.isBlank()) throw SampleFailure("No complete reply was returned.")
                                completed = true
                                mutableState.update {
                                    it.copy(
                                        reply = event.response.text,
                                        notice = if (isScripted) "Complete scripted response." else "Gemini response complete.",
                                    )
                                }
                            }
                            is InferenceEvent.Failed -> throw SampleFailure(failureNotice(event.error))
                            else -> Unit
                        }
                    }
                    if (!completed) throw SampleFailure("No complete reply was returned.")
                } catch (cancelled: CancellationException) {
                    if (!completed) mutableState.update { it.copy(notice = "Stopped. Partial text was discarded.") }
                    throw cancelled
                } catch (failure: SampleFailure) {
                    mutableState.update { it.copy(notice = failure.message) }
                } catch (_: Exception) {
                    mutableState.update { it.copy(notice = "The example could not finish. Try again.") }
                } finally {
                    // Flow cancellation returns only after the provider has released its active work.
                    mutableState.update { it.copy(busy = false, preview = "") }
                }
            }
    }

    fun stop() {
        if (active?.isActive == true) active?.cancel()
    }

    private fun failureNotice(error: InferenceFailure): String {
        if (isScripted) return "The scripted example could not finish. Try again."
        return when ((error as? InferenceFailure.Provider)?.failure?.reason) {
            FailureReason.NETWORK -> "Gemini could not be reached. Check your connection and try again."
            FailureReason.AUTHENTICATION_FAILED -> "Gemini authentication failed. Check Firebase configuration and App Check setup."
            FailureReason.RATE_LIMITED, FailureReason.QUOTA_EXHAUSTED -> "Gemini request limit reached. Try again later."
            FailureReason.BLOCKED -> "Gemini declined this request. Try a different message."
            FailureReason.CONTEXT_EXCEEDED -> "This message exceeds the model context. Try a shorter message."
            else -> "Gemini could not finish. Check your connection and the Firebase setup in the sample README."
        }
    }
}

@Composable
fun BasicChatScreen(
    state: BasicChatState,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onAdvanced: () -> Unit,
    isScripted: Boolean = BuildConfig.TEST_HOST,
    isConfigured: Boolean = true,
) {
    var prompt by rememberSaveable { mutableStateOf("") }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("OnDevice AI", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("Basic chat", style = MaterialTheme.typography.titleMedium)
                Card(Modifier.fillMaxWidth().testTag("basic_demo_label")) {
                    Text(
                        if (isScripted) {
                            "Scripted demo · fixed responses. No model runs and no network is used."
                        } else {
                            "Gemini cloud · your prompts are sent to Google through Firebase AI Logic. An internet connection is required."
                        },
                        Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(
                    "Initialize once in SampleApplication. Call OnDeviceAi.stream(prompt) here.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (BuildConfig.TEST_HOST) Text("Isolated test app · separate app data", style = MaterialTheme.typography.labelMedium)
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    enabled = !state.busy,
                    label = { Text("Message") },
                    placeholder = { Text("Try a short question…") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("basic_prompt"),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            onSend(prompt)
                            prompt = ""
                        },
                        enabled = isConfigured && !state.busy && prompt.isNotBlank(),
                        modifier = Modifier.weight(1f).testTag("basic_send"),
                    ) { Text("Send") }
                    OutlinedButton(
                        onClick = onStop,
                        enabled = state.busy,
                        modifier = Modifier.weight(1f).testTag("basic_stop"),
                    ) { Text("Stop") }
                }
                if (state.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                val text = if (state.busy) state.preview else state.reply
                if (text.isNotBlank()) {
                    Card(Modifier.fillMaxWidth().testTag(if (state.busy) "basic_preview" else "basic_reply")) {
                        Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                }
                (if (isConfigured) state.notice else BASIC_SETUP_NOTICE)?.let {
                    Text(it, Modifier.testTag("basic_notice").semantics { liveRegion = LiveRegionMode.Polite })
                }
                OutlinedButton(onClick = onAdvanced, enabled = !state.busy, modifier = Modifier.fillMaxWidth().testTag("basic_advanced")) {
                    Text("Advanced examples")
                }
                Text(
                    "Explore real local models, saved sessions, typed output, and offline retrieval in the advanced examples.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
