package dev.ondevice.ai.sample.cmp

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
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** The same screen and controller run on Android and iOS. */
@Composable
fun CmpApp(
    controller: CmpChatController,
    sourceTitle: String = "Scripted offline demo",
    sourceDescription: String = "Fixed responses. No model runs and no network is used.",
) {
    val state by controller.state.collectAsState()
    var prompt by rememberSaveable { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(controller) {
        onDispose { controller.stop() }
    }
    MaterialTheme(
        colorScheme =
            lightColorScheme(
                primary = Color(0xFF295C49),
                background = Color(0xFFF6F8F4),
                surface = Color(0xFFFFFFFF),
            ),
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(
                Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    Text("OnDevice AI", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                    Text("Compose Multiplatform example", style = MaterialTheme.typography.titleMedium)
                    Card(Modifier.fillMaxWidth().testTag("cmp_demo_label")) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(sourceTitle, style = MaterialTheme.typography.titleSmall)
                            Text(sourceDescription)
                            state.providerStatus?.let { Text(it, Modifier.testTag("cmp_provider_status")) }
                        }
                    }
                    Text("One shared chat screen for Android and iOS.", style = MaterialTheme.typography.bodyLarge)
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        label = { Text("Message") },
                        placeholder = { Text("Try a short question…") },
                        enabled = !state.busy,
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth().testTag("cmp_prompt"),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = {
                                focusManager.clearFocus()
                                keyboard?.hide()
                                controller.send(prompt)
                                prompt = ""
                            },
                            enabled = !state.busy && prompt.isNotBlank(),
                            modifier = Modifier.weight(1f).testTag("cmp_send"),
                        ) { Text("Send") }
                        OutlinedButton(
                            onClick = controller::stop,
                            enabled = state.busy,
                            modifier = Modifier.weight(1f).testTag("cmp_stop"),
                        ) { Text("Stop") }
                    }
                    if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    val displayed = if (state.busy) state.preview else state.reply
                    if (displayed.isNotBlank()) {
                        Card(Modifier.fillMaxWidth().testTag(if (state.busy) "cmp_preview" else "cmp_reply")) {
                            Text(displayed, Modifier.padding(18.dp), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    state.notice?.let {
                        Text(it, Modifier.testTag("cmp_notice").semantics { liveRegion = LiveRegionMode.Polite })
                    }
                }
            }
        }
    }
}
