package dev.ondevice.ai.sample

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.retrieval.RagEvent
import dev.ondevice.ai.sessions.ChatEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SampleControllerTest {
    @Test
    fun cumulativePreviewReplacesTextAndStopStaysBusyUntilNativeDrain() =
        runTest {
            val drain = CompletableDeferred<Unit>()
            var calls = 0
            val runtime =
                ControllerRuntime().apply {
                    chatBehavior = {
                        calls++
                        emit(ChatEvent.TextUpdated(ATTEMPT, "one"))
                        emit(ChatEvent.TextUpdated(ATTEMPT, "one two"))
                        try {
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) { drain.await() }
                        }
                    }
                }
            val controller = SampleController(runtime, this)
            controller.send("Question")
            runCurrent()
            assertEquals("one two", controller.state.value.preview)
            controller.stop()
            runCurrent()
            assertTrue(controller.state.value.busy)
            controller.send("Must not start while draining")
            assertEquals(1, calls)
            drain.complete(Unit)
            advanceUntilIdle()
            assertFalse(controller.state.value.busy)
            assertEquals("", controller.state.value.preview)
            assertTrue(
                controller.state.value.snapshot.messages
                    .isEmpty(),
            )
        }

    @Test
    fun foregroundLossWaitsForDrainBeforeModelRelease() =
        runTest {
            val drain = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val runtime =
                ControllerRuntime().apply {
                    chatBehavior = {
                        try {
                            emit(ChatEvent.TextUpdated(ATTEMPT, "partial"))
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable) { drain.await() }
                            events += "drained"
                        }
                    }
                    release = { events += "released" }
                }
            val controller = SampleController(runtime, this)
            controller.send("Question")
            runCurrent()
            controller.onForegroundLost()
            runCurrent()
            assertTrue(controller.state.value.busy)
            assertTrue(events.isEmpty())
            drain.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf("drained", "released"), events)
            assertFalse(controller.state.value.busy)
        }

    @Test
    fun cancellationCommitRaceReloadsActualStoredHistoryInsteadOfClaimingRollback() =
        runTest {
            val committed = listOf(ChatMessage("You", "Question"), ChatMessage("Scripted demo", "Completed reply"))
            val runtime =
                ControllerRuntime().apply {
                    chatBehavior = {
                        try {
                            emit(ChatEvent.TextUpdated(ATTEMPT, "Completed reply"))
                            awaitCancellation()
                        } finally {
                            snapshotValue = snapshotValue.copy(messages = committed)
                        }
                    }
                }
            val controller = SampleController(runtime, this)
            controller.send("Question")
            runCurrent()
            controller.stop()
            advanceUntilIdle()
            assertEquals(committed, controller.state.value.snapshot.messages)
            assertTrue(
                controller.state.value.notice
                    .orEmpty()
                    .contains("Saved history"),
            )
            assertFalse(controller.state.value.busy)
        }

    @Test
    fun failedOrMalformedStreamNeverLeavesProvisionalTextAsSavedSuccess() =
        runTest {
            val runtime =
                ControllerRuntime().apply {
                    chatBehavior = { emit(ChatEvent.TextUpdated(ATTEMPT, "uncommitted")) }
                }
            val controller = SampleController(runtime, this)
            controller.send("Question")
            advanceUntilIdle()
            assertTrue(
                controller.state.value.snapshot.messages
                    .isEmpty(),
            )
            assertEquals("", controller.state.value.preview)
            assertTrue(
                controller.state.value.notice
                    .orEmpty()
                    .contains("without a complete"),
            )
            assertFalse(controller.state.value.busy)
        }

    @Test
    fun expectedFailuresAreSafeAndUnexpectedDiagnosticsAreNotExposed() =
        runTest {
            val runtime = ControllerRuntime()
            val controller = SampleController(runtime, this)
            runtime.searchFailure = SampleFailure("Import the search model first.")
            controller.search("Question")
            advanceUntilIdle()
            assertEquals("Import the search model first.", controller.state.value.notice)
            runtime.searchFailure = IllegalStateException("private native path and prompt")
            controller.search("Question")
            advanceUntilIdle()
            assertEquals("The operation could not finish. Try again.", controller.state.value.notice)
            assertFalse(
                controller.state.value.notice
                    .orEmpty()
                    .contains("private"),
            )
        }

    @Test
    fun typedResultAndBackendChangeDoNotMisattributeAnOldCard() =
        runTest {
            val runtime = ControllerRuntime()
            val controller = SampleController(runtime, this)
            controller.studyCard("A topic")
            advanceUntilIdle()
            assertEquals(
                "Question?",
                controller.state.value.card
                    ?.question,
            )
            controller.selectBackend(TextBackend.SYSTEM)
            advanceUntilIdle()
            assertNull(controller.state.value.card)
            assertEquals(TextBackend.SYSTEM, controller.state.value.snapshot.backend)
        }

    @Test
    fun modelAndNoteActionsUseTheSameRuntimeAndRefreshItsSnapshot() =
        runTest {
            val runtime = ControllerRuntime()
            val controller = SampleController(runtime, this)
            controller.initialize()
            advanceUntilIdle()
            controller.importModels { ByteArrayInputStream(byteArrayOf(1)) }
            advanceUntilIdle()
            assertTrue(runtime.imported)
            controller.loadSearch()
            advanceUntilIdle()
            assertTrue(controller.state.value.snapshot.models.searchLoaded)
            controller.saveNote("Title", "Body")
            advanceUntilIdle()
            assertEquals(
                "Title",
                controller.state.value.snapshot.notes
                    .single()
                    .title,
            )
            controller.releaseModels()
            advanceUntilIdle()
            assertFalse(controller.state.value.snapshot.models.searchLoaded)
        }
}

private val ATTEMPT =
    InferenceAttempt(
        "test-request",
        1,
        ProviderDescriptor(ProviderId("sample-scripted-demo"), ExecutionLocation.ON_DEVICE),
    )

private class ControllerRuntime : SampleRuntime {
    var snapshotValue = SampleSnapshot()
    var chatBehavior: suspend kotlinx.coroutines.flow.FlowCollector<ChatEvent>.() -> Unit = { }
    var release: suspend () -> Unit = { }
    var searchFailure: Exception? = null
    var imported = false

    override suspend fun snapshot() = snapshotValue

    override suspend fun selectBackend(backend: TextBackend) {
        snapshotValue = snapshotValue.copy(backend = backend)
    }

    override suspend fun checkSystem() = "Available"

    override suspend fun downloadSystem(onProgress: (String) -> Unit) {
        onProgress("Requested")
    }

    override suspend fun importModels(open: () -> InputStream) {
        open().use { it.read() }
        imported = true
    }

    override suspend fun importInboxModels() {
        imported = true
    }

    override suspend fun loadTextModel() {
        snapshotValue = snapshotValue.copy(models = snapshotValue.models.copy(textLoaded = true))
    }

    override suspend fun loadSearchModel() {
        snapshotValue = snapshotValue.copy(models = snapshotValue.models.copy(searchLoaded = true))
    }

    override suspend fun releaseModels() {
        release()
        snapshotValue = snapshotValue.copy(models = snapshotValue.models.copy(textLoaded = false, searchLoaded = false))
    }

    override fun chat(prompt: String): Flow<ChatEvent> = flow { chatBehavior.invoke(this) }

    override suspend fun studyCard(topic: String) = StudyCard("Question?", "Answer.")

    override suspend fun compressHistory() = Unit

    override suspend fun clearHistory() {
        snapshotValue = snapshotValue.copy(messages = emptyList())
    }

    override suspend fun saveNote(
        title: String,
        text: String,
    ) {
        snapshotValue = snapshotValue.copy(notes = snapshotValue.notes + SampleNote("note", title, text))
    }

    override suspend fun addExampleNotes() = Unit

    override suspend fun indexNotes() = Unit

    override suspend fun search(query: String): List<SearchMatch> {
        searchFailure?.let { throw it }
        return emptyList()
    }

    override fun answerNotes(query: String): Flow<RagEvent> = flowOf()

    override suspend fun close() = Unit
}
