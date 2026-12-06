package dev.ondevice.ai.sample

import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.retrieval.RagEvent
import dev.ondevice.ai.sessions.ChatEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import java.io.InputStream

enum class TextBackend(
    val title: String,
) {
    DEMO("Scripted demo"),
    SYSTEM("Android system model"),
    DOWNLOADED("Imported LiteRT model"),
}

data class ChatMessage(
    val author: String,
    val text: String,
)

@Serializable
data class StudyCard(
    val question: String,
    val answer: String,
    val tags: List<String> = emptyList(),
)

@Serializable
data class SampleNote(
    val id: String,
    val title: String,
    val text: String,
)

data class SearchMatch(
    val title: String,
    val text: String,
    val score: Double,
)

data class ModelSummary(
    val textImported: Boolean = false,
    val searchImported: Boolean = false,
    val textLoaded: Boolean = false,
    val searchLoaded: Boolean = false,
    val inboxAvailable: Boolean = false,
    val reservedBytes: Long = 0,
    val systemStatus: String = "Check availability while this app is in the foreground.",
)

data class SampleSnapshot(
    val backend: TextBackend = TextBackend.DEMO,
    val messages: List<ChatMessage> = emptyList(),
    val summaryPresent: Boolean = false,
    val notes: List<SampleNote> = emptyList(),
    val models: ModelSummary = ModelSummary(),
)

data class SampleUiState(
    val snapshot: SampleSnapshot = SampleSnapshot(),
    val busy: Boolean = false,
    val operation: String = "",
    val notice: String? = null,
    val pendingPrompt: String = "",
    val preview: String = "",
    val card: StudyCard? = null,
    val matches: List<SearchMatch> = emptyList(),
    val noteAnswer: String = "",
)

/** App-owned presentation error. It carries no raw SDK diagnostics or user content. */
class SampleFailure(
    message: String,
) : Exception(message)

/** The visible UI and device tests use this same application service. */
interface SampleRuntime {
    suspend fun snapshot(): SampleSnapshot

    suspend fun selectBackend(backend: TextBackend)

    suspend fun checkSystem(): String

    suspend fun downloadSystem(onProgress: (String) -> Unit)

    suspend fun importModels(open: () -> InputStream)

    suspend fun importInboxModels()

    suspend fun loadTextModel()

    suspend fun loadSearchModel()

    suspend fun releaseModels()

    fun chat(prompt: String): Flow<ChatEvent>

    suspend fun studyCard(topic: String): StudyCard

    suspend fun compressHistory()

    suspend fun clearHistory()

    suspend fun saveNote(
        title: String,
        text: String,
    )

    suspend fun addExampleNotes()

    suspend fun indexNotes()

    suspend fun search(query: String): List<SearchMatch>

    fun answerNotes(query: String): Flow<RagEvent>

    suspend fun close()
}

/** Platform ownership stays outside the SDK workflow examples. */
interface SamplePlatform {
    suspend fun modelSummary(): ModelSummary

    fun provider(backend: TextBackend): InferenceProvider

    fun embeddings(): EmbeddingProvider

    suspend fun checkSystem(): String

    suspend fun downloadSystem(onProgress: (String) -> Unit)

    suspend fun importModels(open: () -> InputStream)

    suspend fun importInboxModels()

    suspend fun loadTextModel()

    suspend fun loadSearchModel()

    suspend fun releaseModels()
}

interface SampleNoteStore {
    suspend fun load(): List<SampleNote>

    suspend fun save(note: SampleNote)
}
