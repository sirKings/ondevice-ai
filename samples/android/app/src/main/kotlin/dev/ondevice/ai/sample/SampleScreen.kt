package dev.ondevice.ai.sample

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

private enum class LabTab(
    val title: String,
    val tag: String,
    val icon: ImageVector,
) {
    CHAT("Chat", "tab_chat", Icons.Default.Home),
    KNOWLEDGE("Knowledge", "tab_knowledge", Icons.Default.Search),
    MODELS("Models", "tab_models", Icons.Default.Settings),
}

@Composable
fun SampleScreen(
    state: SampleUiState,
    controller: SampleController,
    onImportPack: () -> Unit,
) {
    var selectedTab by rememberSaveable { mutableStateOf(LabTab.CHAT) }
    val tabState = rememberSaveableStateHolder()
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
                LabTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tab.title) },
                        modifier = Modifier.testTag(tab.tag),
                    )
                }
            }
        },
    ) { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Text("OnDevice AI Lab", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Explore the library, one local workflow at a time.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (BuildConfig.TEST_HOST) {
                    Spacer(Modifier.height(8.dp))
                    Information("Isolated test app · separate app data", accent = true)
                }
                if (state.busy) {
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            state.operation.ifBlank { "Working…" },
                            style = MaterialTheme.typography.labelLarge,
                            modifier =
                                Modifier.semantics {
                                    liveRegion =
                                        LiveRegionMode.Polite
                                },
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = controller::stop, modifier = Modifier.testTag("stop")) { Text("Stop") }
                    }
                }
                state.notice?.let { notice ->
                    Spacer(Modifier.height(8.dp))
                    Information(notice, modifier = Modifier.testTag("notice").semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f)) {
                tabState.SaveableStateProvider(selectedTab) {
                    when (selectedTab) {
                        LabTab.CHAT -> ChatContent(state, controller)
                        LabTab.KNOWLEDGE -> KnowledgeContent(state, controller)
                        LabTab.MODELS -> ModelsContent(state, controller, onImportPack)
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatContent(
    state: SampleUiState,
    controller: SampleController,
) {
    var prompt by rememberSaveable { mutableStateOf("") }
    var topic by rememberSaveable { mutableStateOf("") }
    val snapshot = state.snapshot
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("chat_history"),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SectionCard {
                SectionTitle("Choose a text model", "Use the same chat and structured output API with each backend.")
                TextBackend.entries.forEach { backend ->
                    FilterChip(
                        selected = snapshot.backend == backend,
                        onClick = { controller.selectBackend(backend) },
                        enabled = !state.busy,
                        label = { Text(backend.title) },
                        modifier = Modifier.fillMaxWidth().testTag(backend.testTag),
                    )
                }
                val explanation =
                    when (snapshot.backend) {
                        TextBackend.DEMO -> "Scripted demo uses fixed responses. No model runs and no network is used."
                        TextBackend.SYSTEM -> "Uses the Android system model. Check availability and download explicitly in Models."
                        TextBackend.DOWNLOADED -> "Uses an imported LiteRT model. Import a demo pack and load its text model in Models."
                    }
                Information(explanation, accent = snapshot.backend == TextBackend.DEMO)
            }
        }
        item {
            SectionTitle(
                "Conversation",
                if (snapshot.summaryPresent) {
                    "Earlier turns have been compressed into a saved summary."
                } else {
                    "Completed turns are saved on this device."
                },
            )
        }
        if (snapshot.messages.isEmpty() && state.pendingPrompt.isBlank()) {
            item {
                Information("Start with a short prompt. Try “Explain on-device AI in one sentence.”")
            }
        }
        items(snapshot.messages) { message -> MessageBubble(message.author, message.text) }
        if (state.pendingPrompt.isNotBlank()) {
            item { MessageBubble("You", state.pendingPrompt) }
        }
        if (state.preview.isNotBlank()) {
            item {
                MessageBubble("In progress · not saved yet", state.preview, Modifier.testTag("chat_preview"))
            }
        }
        item {
            SectionCard {
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Message") },
                    placeholder = { Text("Ask a short question…") },
                    enabled = !state.busy,
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().testTag("prompt_input"),
                )
                Button(
                    onClick = {
                        controller.send(prompt)
                        prompt = ""
                    },
                    enabled = !state.busy && prompt.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("send"),
                ) { Text("Send message") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = controller::compress,
                        enabled = !state.busy && snapshot.messages.isNotEmpty(),
                        modifier = Modifier.weight(1f).testTag("compress_chat"),
                    ) {
                        Text("Compress history")
                    }
                    TextButton(
                        onClick = controller::clearConversation,
                        enabled = !state.busy && snapshot.messages.isNotEmpty(),
                        modifier = Modifier.weight(1f).testTag("clear_chat"),
                    ) {
                        Text("Clear conversation")
                    }
                }
            }
        }
        item {
            SectionCard {
                SectionTitle("A typed study card", "Generate a Kotlin object with a question, answer, and tags.")
                OutlinedTextField(value = topic, onValueChange = {
                    topic = it
                }, label = {
                    Text("Topic")
                }, placeholder = {
                    Text("e.g. Kotlin coroutines")
                }, enabled = !state.busy, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("card_topic"))
                OutlinedButton(
                    onClick = {
                        controller.studyCard(topic)
                    },
                    enabled = !state.busy && topic.isNotBlank(),
                    modifier =
                        Modifier.fillMaxWidth().testTag(
                            "create_card",
                        ),
                ) { Text("Create study card") }
                state.card?.let { card ->
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape =
                            RoundedCornerShape(
                                16.dp,
                            ),
                        modifier =
                            Modifier.fillMaxWidth().testTag("study_card").semantics(mergeDescendants = true) {
                            },
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(card.question, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(card.answer, style = MaterialTheme.typography.bodyMedium)
                            if (card.tags.isNotEmpty()) {
                                Text(
                                    card.tags.joinToString("  ·  "),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KnowledgeContent(
    state: SampleUiState,
    controller: SampleController,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var showNoteDialog by rememberSaveable { mutableStateOf(false) }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SectionTitle("Your local knowledge", "Save a few notes, build an index, then retrieve small passages for the model.")
        }
        item {
            SectionCard {
                Text("${state.snapshot.notes.size} saved notes", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { showNoteDialog = true },
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f).testTag("add_note"),
                    ) { Text("Add note") }
                    OutlinedButton(
                        onClick = controller::addExampleNotes,
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f).testTag("add_examples"),
                    ) {
                        Text("Add example notes")
                    }
                }
                OutlinedButton(
                    onClick = controller::indexNotes,
                    enabled = !state.busy && state.snapshot.notes.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().testTag("index_notes"),
                ) {
                    Text("Index notes")
                }
                Information(
                    "Search uses an ASCII-only English tokenization profile. Import and load the search model in Models before indexing.",
                )
            }
        }
        if (state.snapshot.notes.isEmpty()) {
            item { Information("No notes yet. Add your own or use the small example set.") }
        } else {
            items(state.snapshot.notes, key = { it.id }) { note ->
                SectionCard {
                    Text(note.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(note.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        item {
            SectionCard {
                SectionTitle(
                    "Find and ask",
                    "Search shows ranked source passages. Answer from notes adds them to the selected text model’s context.",
                )
                OutlinedTextField(value = query, onValueChange = {
                    query = it
                }, label = {
                    Text("Question or search")
                }, placeholder = {
                    Text("What do my notes say about…?")
                }, enabled = !state.busy, minLines = 1, maxLines = 3, modifier = Modifier.fillMaxWidth().testTag("search_input"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            controller.search(query)
                        },
                        enabled = !state.busy && query.isNotBlank(),
                        modifier =
                            Modifier
                                .weight(
                                    1f,
                                ).testTag("search_notes"),
                    ) { Text("Search") }
                    Button(
                        onClick = {
                            controller.answerNotes(query)
                        },
                        enabled = !state.busy && query.isNotBlank(),
                        modifier =
                            Modifier
                                .weight(
                                    1f,
                                ).testTag("answer_notes"),
                    ) { Text("Answer from notes") }
                }
            }
        }
        item {
            Column(
                modifier =
                    Modifier.fillMaxWidth().testTag("search_results").semantics(mergeDescendants = true) {
                    },
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                state.matches.forEachIndexed { index, match ->
                    SectionCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "${index + 1}. ${match.title}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                String.format(Locale.ROOT, "%.3f", match.score),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(match.text, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        if (state.noteAnswer.isNotBlank()) {
            item {
                SectionCard(modifier = Modifier.testTag("note_answer").semantics(mergeDescendants = true) { }) {
                    SectionTitle("Answer from notes")
                    Text(state.noteAnswer, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
    if (showNoteDialog) {
        AddNoteDialog(
            enabled = !state.busy,
            onDismiss = { showNoteDialog = false },
            onSave = { title, text ->
                controller.saveNote(title, text)
                showNoteDialog = false
            },
        )
    }
}

@Composable
private fun ModelsContent(
    state: SampleUiState,
    controller: SampleController,
    onImportPack: () -> Unit,
) {
    val models = state.snapshot.models
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            SectionTitle(
                "Models stay in your control",
                "Check, download, import, and load models explicitly. This app does not start a model download on launch.",
            )
        }
        item {
            SectionCard {
                SectionTitle("Android system model")
                Text(models.systemStatus, style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = controller::checkSystem,
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f).testTag("check_system"),
                    ) {
                        Text("Check system")
                    }
                    Button(
                        onClick = controller::downloadSystem,
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f).testTag("download_system"),
                    ) {
                        Text("Download system")
                    }
                }
                Text(
                    "Availability depends on device support and system settings. Downloads use your network connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            SectionCard {
                SectionTitle(
                    "Imported demo pack",
                    "Import the verified ZIP pack described in the example README. Model weights are not bundled with the app.",
                )
                Button(onClick = onImportPack, enabled = !state.busy, modifier = Modifier.fillMaxWidth().testTag("import_pack")) {
                    Text("Import demo pack")
                }
                if (models.inboxAvailable) {
                    OutlinedButton(
                        onClick = controller::importInbox,
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth().testTag("import_inbox"),
                    ) {
                        Text("Import prepared inbox pack")
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ModelStatus("SmolLM2 135M · text", models.textImported, models.textLoaded)
                OutlinedButton(
                    onClick = controller::loadText,
                    enabled = !state.busy && models.textImported && !models.textLoaded,
                    modifier = Modifier.fillMaxWidth().testTag("load_text"),
                ) {
                    Text("Load text model")
                }
                ModelStatus("MiniLM · search", models.searchImported, models.searchLoaded)
                OutlinedButton(
                    onClick = controller::loadSearch,
                    enabled = !state.busy && models.searchImported && !models.searchLoaded,
                    modifier = Modifier.fillMaxWidth().testTag("load_search"),
                ) {
                    Text("Load search model")
                }
            }
        }
        item {
            SectionCard {
                SectionTitle("Runtime memory")
                Text(
                    formatBytes(models.reservedBytes),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Reserved for loaded models. This is a library reservation, not a measurement of the app’s total memory.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = controller::releaseModels,
                    enabled =
                        !state.busy && (models.textLoaded || models.searchLoaded || models.reservedBytes > 0),
                    modifier = Modifier.fillMaxWidth().testTag("unload_models"),
                ) { Text("Unload models") }
                Text(
                    "Leaving the foreground stops active work and releases loaded models. Imported files remain available to load again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            Information(
                "Local data is stored in this app’s private storage. The sample does not send prompts or notes to a cloud service.",
            )
        }
    }
}

@Composable
private fun AddNoteDialog(
    enabled: Boolean,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    var title by rememberSaveable { mutableStateOf("") }
    var text by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a local note") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(value = title, onValueChange = {
                    title = it
                }, label = {
                    Text(
                        "Title",
                    )
                }, singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("note_title"))
                OutlinedTextField(value = text, onValueChange = {
                    text = it
                }, label = {
                    Text(
                        "Note text",
                    )
                }, minLines = 3, maxLines = 8, enabled = enabled, modifier = Modifier.fillMaxWidth().testTag("note_body"))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(title, text)
            }, enabled = enabled && title.isNotBlank() && text.isNotBlank(), modifier = Modifier.testTag("save_note")) { Text("Save note") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
private fun SectionTitle(
    title: String,
    subtitle: String? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.semantics { heading() },
        )
        subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun Information(
    text: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
) {
    Surface(
        modifier =
            modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            },
        color = if (accent) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape =
            RoundedCornerShape(
                12.dp,
            ),
    ) {
        Text(
            text,
            modifier = Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = if (accent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MessageBubble(
    author: String,
    text: String,
    modifier: Modifier = Modifier,
) {
    val fromUser = author.equals("user", ignoreCase = true) || author.equals("You", ignoreCase = true)
    Column(
        modifier =
            modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            },
        horizontalAlignment = if (fromUser) Alignment.End else Alignment.Start,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.94f),
            color = if (fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(18.dp),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (fromUser) {
                        "You"
                    } else {
                        author.replaceFirstChar {
                            it.titlecase()
                        }
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(text, style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun ModelStatus(
    title: String,
    imported: Boolean,
    loaded: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(
            "Imported: ${if (imported) "yes" else "no"}  ·  Loaded: ${if (loaded) "yes" else "no"}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private val TextBackend.testTag: String
    get() =
        when (this) {
            TextBackend.DEMO -> "backend_demo"
            TextBackend.SYSTEM -> "backend_system"
            TextBackend.DOWNLOADED -> "backend_downloaded"
        }

private fun formatBytes(bytes: Long): String =
    if (bytes == 0L) "0 MiB reserved" else String.format(Locale.ROOT, "%.1f MiB reserved", bytes / (1024.0 * 1024.0))
