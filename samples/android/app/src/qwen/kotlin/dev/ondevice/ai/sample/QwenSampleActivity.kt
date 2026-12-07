package dev.ondevice.ai.sample

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** A small manual example using the same public global API as an ordinary app. */
class QwenSampleActivity : ComponentActivity() {
    private val chat: QwenChatController
        get() = (application as QwenSampleApplication).chat

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val state by chat.state.collectAsStateWithLifecycle()
            SampleTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .semantics { testTagsAsResourceId = true }
                                .verticalScroll(rememberScrollState())
                                .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Text("Qwen2.5-1.5B", style = MaterialTheme.typography.headlineMedium)
                        Text("Local, on-device AI", style = MaterialTheme.typography.titleMedium)
                        Text("Responses are generated on this phone.")
                        Text(state.status, Modifier.testTag("qwen_model_status"), style = MaterialTheme.typography.titleMedium)
                        if (state.busy) CircularProgressIndicator()
                        state.notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        OutlinedButton(
                            onClick = chat::load,
                            enabled = !state.busy,
                            modifier = Modifier.testTag("qwen_load"),
                        ) { Text(if (state.modelReady) "Model ready" else "Load model") }
                        OutlinedTextField(
                            value = state.prompt,
                            onValueChange = chat::updatePrompt,
                            label = { Text("Message") },
                            placeholder = { Text("Ask a short question") },
                            enabled = !state.busy,
                            minLines = 2,
                            maxLines = 5,
                            modifier = Modifier.fillMaxWidth().testTag("qwen_prompt"),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Button(
                                onClick = chat::send,
                                enabled = !state.busy && state.prompt.isNotBlank(),
                                modifier = Modifier.testTag("qwen_send"),
                            ) { Text("Send") }
                            OutlinedButton(
                                onClick = chat::stop,
                                enabled = state.busy,
                                modifier = Modifier.testTag("qwen_stop"),
                            ) { Text("Stop") }
                        }
                        if (state.response.isNotBlank()) {
                            Card(Modifier.fillMaxWidth()) {
                                Text(state.response, Modifier.padding(16.dp).testTag("qwen_response"))
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        chat.onForeground()
    }

    override fun onPause() {
        chat.onBackground()
        super.onPause()
    }
}
