package dev.ondevice.ai.sample

import dev.ondevice.ai.retrieval.RagEvent
import dev.ondevice.ai.sessions.ChatEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * Small application controller. UI intents are invoked on the supplied scope's UI dispatcher.
 * There is one active operation, and Stop remains busy until cancellation has drained.
 */
class SampleController(
    private val runtime: SampleRuntime,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(SampleUiState())
    val state: StateFlow<SampleUiState> = mutableState.asStateFlow()
    private var active: Job? = null
    private var stopping = false
    private var releaseAfterStop = false

    fun initialize() = action("Opening local data") { }

    fun selectBackend(backend: TextBackend) =
        action("Selecting ${backend.title}") {
            runtime.selectBackend(backend)
            mutableState.update { it.copy(card = null, preview = "", pendingPrompt = "", noteAnswer = "") }
        }

    fun checkSystem() =
        action("Checking system-model availability") {
            val status = runtime.checkSystem()
            mutableState.update { it.copy(notice = status) }
        }

    fun downloadSystem() =
        action("Requesting the system model", "System model request completed.") {
            runtime.downloadSystem { message -> mutableState.update { it.copy(operation = message) } }
        }

    fun importModels(open: () -> InputStream) =
        action("Verifying and importing models", "Demo models imported.") {
            runtime.importModels(open)
        }

    fun importInbox() = action("Verifying and importing models", "Demo models imported.") { runtime.importInboxModels() }

    fun loadText() = action("Loading the local text model", "Local text model loaded.") { runtime.loadTextModel() }

    fun loadSearch() = action("Loading the local search model", "Local search model loaded.") { runtime.loadSearchModel() }

    fun releaseModels() = action("Releasing local models", "Local model resources released.") { runtime.releaseModels() }

    fun send(prompt: String) {
        action("Generating a reply") {
            mutableState.update { it.copy(pendingPrompt = prompt, preview = "") }
            var completed = false
            runtime.chat(prompt).collect { event ->
                when (event) {
                    is ChatEvent.TextUpdated -> mutableState.update { it.copy(preview = event.text) }
                    is ChatEvent.Completed -> completed = true
                    is ChatEvent.Failed -> throw SampleFailure("No complete answer was saved. Check the selected provider and try again.")
                    else -> Unit
                }
            }
            if (!completed) throw SampleFailure("Generation ended without a complete saved turn.")
            mutableState.update { it.copy(notice = "Complete turn saved on this device.") }
        }
    }

    fun studyCard(topic: String) =
        action("Creating a typed study card") {
            mutableState.update { it.copy(card = null) }
            val card = runtime.studyCard(topic)
            mutableState.update { it.copy(card = card, notice = "Complete response validated before decoding.") }
        }

    fun compress() =
        action("Compressing older local turns", "Local memory updated; source turns are retained.") {
            runtime.compressHistory()
        }

    fun clearConversation() =
        action("Clearing this conversation", "This provider's conversation was cleared.") {
            runtime.clearHistory()
        }

    fun addExampleNotes() =
        action("Adding example notes", "Example notes added; existing notes were preserved.") {
            runtime.addExampleNotes()
        }

    fun saveNote(
        title: String,
        text: String,
    ) = action("Saving a note", "Note saved locally. Index it before searching.") {
        runtime.saveNote(title, text)
    }

    fun indexNotes() = action("Indexing notes on this device", "Local note index is up to date.") { runtime.indexNotes() }

    fun search(query: String) =
        action("Searching local notes") {
            val matches = runtime.search(query)
            mutableState.update { it.copy(matches = matches, noteAnswer = "", notice = "Found ${matches.size} local passages.") }
        }

    fun answerNotes(query: String) =
        action("Answering from local notes") {
            mutableState.update { it.copy(noteAnswer = "", matches = emptyList()) }
            var completed = false
            runtime.answerNotes(query).collect { event ->
                when (event) {
                    is RagEvent.TextUpdated -> mutableState.update { it.copy(noteAnswer = event.text) }
                    is RagEvent.Completed -> {
                        completed = true
                        mutableState.update { current ->
                            val titles = current.snapshot.notes.associateBy { it.id }
                            current.copy(
                                noteAnswer = event.response.response.text,
                                matches =
                                    event.response.context.citations.map {
                                        SearchMatch(titles[it.documentId.value]?.title ?: "Saved note", it.chunk.text, it.score)
                                    },
                            )
                        }
                    }
                    is RagEvent.Failed -> throw SampleFailure("Could not finish the local answer. Check the models and note index.")
                    else -> Unit
                }
            }
            if (!completed) throw SampleFailure("Generation ended without a complete local answer.")
            mutableState.update { it.copy(notice = "Answer complete. Listed passages identify supplied context, not verified claims.") }
        }

    fun stop() = requestStop(releaseModels = false)

    fun onForegroundLost() = requestStop(releaseModels = true)

    private fun action(
        label: String,
        success: String? = null,
        block: suspend () -> Unit,
    ) {
        if (mutableState.value.busy) return
        mutableState.update { it.copy(busy = true, operation = label, notice = null) }
        active =
            scope.launch {
                try {
                    block()
                    if (success != null) mutableState.update { it.copy(notice = success) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: SampleFailure) {
                    mutableState.update { it.copy(notice = failure.message, noteAnswer = "") }
                } catch (_: Exception) {
                    mutableState.update { it.copy(notice = "The operation could not finish. Try again.", noteAnswer = "") }
                } finally {
                    withContext(NonCancellable) { refreshSnapshot() }
                    mutableState.update {
                        it.copy(
                            busy = stopping,
                            operation = if (stopping) "Stopping and releasing resources" else "",
                            pendingPrompt = "",
                            preview = "",
                        )
                    }
                }
            }
    }

    private fun requestStop(releaseModels: Boolean) {
        releaseAfterStop = releaseAfterStop || releaseModels
        if (stopping) return
        val previous = active
        if (!releaseModels && previous?.isActive != true) return
        stopping = true
        mutableState.update { it.copy(busy = true, operation = "Stopping and releasing resources", notice = null) }
        previous?.cancel()
        active =
            scope.launch {
                try {
                    previous?.join()
                    // A foreground-loss event may arrive while an explicit Stop is refreshing data.
                    do {
                        if (releaseAfterStop) {
                            releaseAfterStop = false
                            runtime.releaseModels()
                        }
                        refreshSnapshot()
                    } while (releaseAfterStop)
                    mutableState.update { it.copy(notice = "Stopped. Saved history reflects any turn that completed before cancellation.") }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: SampleFailure) {
                    mutableState.update { it.copy(notice = failure.message) }
                } catch (_: Exception) {
                    mutableState.update { it.copy(notice = "Could not release every resource. Retry Unload models.") }
                } finally {
                    stopping = false
                    releaseAfterStop = false
                    mutableState.update { it.copy(busy = false, operation = "", pendingPrompt = "", preview = "", noteAnswer = "") }
                }
            }
    }

    private suspend fun refreshSnapshot() {
        try {
            val snapshot = runtime.snapshot()
            mutableState.update { it.copy(snapshot = snapshot) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SampleFailure) {
            mutableState.update { it.copy(notice = it.notice ?: failure.message) }
        } catch (_: Exception) {
            mutableState.update { it.copy(notice = it.notice ?: "Could not refresh the saved local data.") }
        }
    }
}
