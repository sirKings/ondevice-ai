package dev.ondevice.ai.sample

import dev.ondevice.ai.core.ConstrainedInferenceProvider
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenBudget
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.retrieval.EmbeddingProfile
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.retrieval.EmbeddingStatus
import dev.ondevice.ai.retrieval.EmbeddingVector
import dev.ondevice.ai.retrieval.MemoryVectorStore
import dev.ondevice.ai.retrieval.RagEvent
import dev.ondevice.ai.sessions.ChatEvent
import dev.ondevice.ai.sessions.MemorySessionStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.InputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultSampleRuntimeTest {
    @Test
    fun completeSdkTurnsPersistAndEachBackendHasItsOwnConversation() =
        runTest {
            val platform = RuntimePlatform()
            val runtime = runtime(platform)
            val events = runtime.chat("A local question").toList()
            assertIs<ChatEvent.Completed>(events.last())
            assertEquals(2, runtime.snapshot().messages.size)
            runtime.selectBackend(TextBackend.SYSTEM)
            assertTrue(runtime.snapshot().messages.isEmpty())
            runtime.chat("Another question").collect()
            assertEquals(2, runtime.snapshot().messages.size)
            runtime.selectBackend(TextBackend.DEMO)
            assertEquals(
                "A local question",
                runtime
                    .snapshot()
                    .messages
                    .first()
                    .text,
            )
            runtime.clearHistory()
            assertTrue(runtime.snapshot().messages.isEmpty())
            runtime.selectBackend(TextBackend.SYSTEM)
            assertEquals(2, runtime.snapshot().messages.size)
        }

    @Test
    fun unavailableSelectedProviderNeverFallsBackToTheScriptedDemo() =
        runTest {
            val system = RecordingTextProvider(available = false)
            val demo = RecordingTextProvider()
            val runtime = runtime(RuntimePlatform(demo = demo, system = system))
            runtime.selectBackend(TextBackend.SYSTEM)
            val events = runtime.chat("Question").toList()
            assertIs<ChatEvent.Failed>(events.last())
            assertEquals(0, demo.streamCalls)
            assertEquals(0, system.streamCalls)
            assertTrue(runtime.snapshot().messages.isEmpty())
        }

    @Test
    fun stoppingTheSdkFlowBeforeCompletionDoesNotCommitAPartialTurn() =
        runTest {
            var drained = false
            val gate =
                RecordingTextProvider(behavior = {
                    try {
                        emit(ProviderEvent.TextDelta("partial"))
                        awaitCancellation()
                    } finally {
                        drained = true
                    }
                })
            val runtime = runtime(RuntimePlatform(demo = gate))
            val collection = async { runtime.chat("Pending").collect() }
            runCurrent()
            collection.cancelAndJoin()
            assertTrue(drained)
            assertTrue(runtime.snapshot().messages.isEmpty())
            runtime.selectBackend(TextBackend.SYSTEM)
            assertEquals(TextBackend.SYSTEM, runtime.snapshot().backend)
        }

    @Test
    fun typedValuesRequireValidCompletedJsonAndNativeModeIsExplicitForDownloadedProvider() =
        runTest {
            val native = NativeTextProvider()
            val runtime = runtime(RuntimePlatform(downloaded = native))
            runtime.selectBackend(TextBackend.DOWNLOADED)
            val card = runtime.studyCard("Kotlin")
            assertEquals("Question?", card.question)
            assertTrue(native.sawConstraint)
            val invalid = runtime(RuntimePlatform(demo = RecordingTextProvider(output = "{\"question\":true,\"answer\":\"text\"}")))
            assertFailsWith<SampleFailure> { invalid.studyCard("Kotlin") }
        }

    @Test
    fun nativeStudyCardFitsTheSampleByteBudgetAndLegacyContextRejectsBeforeGeneration() =
        runTest {
            val provider = ByteConservativeTextProvider(contextTokens = 2048)
            val runtime = runtime(RuntimePlatform(downloaded = provider))
            runtime.selectBackend(TextBackend.DOWNLOADED)
            val card = runtime.studyCard("Astronomy: Earth's Moon")
            assertEquals("Question?", card.question)
            val request = provider.generated.single()
            assertTrue(request.outputConstraint != null, "Downloaded study cards must reach native constrained generation.")
            assertEquals(128, request.maxOutputTokens)
            val count = provider.counted.single().second
            assertEquals(TokenAccuracy.ESTIMATED, count.accuracy)
            assertTrue(TokenBudget.fits(count.tokens, request.maxOutputTokens, 2048))
            assertFalse(TokenBudget.fits(count.tokens, request.maxOutputTokens, 1024))

            val legacy = ByteConservativeTextProvider(contextTokens = 1024)
            val legacyRuntime = runtime(RuntimePlatform(downloaded = legacy))
            legacyRuntime.selectBackend(TextBackend.DOWNLOADED)
            assertFailsWith<SampleFailure> { legacyRuntime.studyCard("Astronomy: Earth's Moon") }
            assertTrue(
                legacy.counted
                    .single()
                    .first.outputConstraint != null,
            )
            assertTrue(legacy.generated.isEmpty(), "An over-budget request must fail preflight before native generation.")
        }

    @Test
    fun sampleRagKeepsARealIndexedPassageUnderConservativeByteCounting() =
        runTest {
            val provider = ByteConservativeTextProvider(contextTokens = 2048)
            val runtime = runtime(RuntimePlatform(downloaded = provider))
            runtime.selectBackend(TextBackend.DOWNLOADED)
            runtime.addExampleNotes()
            runtime.indexNotes()
            val completed =
                assertIs<RagEvent.Completed>(
                    runtime.answerNotes("How can I repair a flat bicycle tire with a pump?").toList().last(),
                )
            val context = completed.response.context
            assertTrue(context.citations.isNotEmpty(), "Successful RAG must supply a passage, not silently answer without notes.")
            val first = context.citations.first()
            assertEquals("example-cycling", first.documentId.value)
            assertTrue("bicycle tire" in first.chunk.text)
            assertTrue(first.chunk.id in provider.generated.single().prompt)
            assertEquals(context.request.prompt, provider.generated.single().prompt)
            assertEquals(TokenAccuracy.ESTIMATED, context.inputTokens.accuracy)
            assertTrue(TokenBudget.fits(context.inputTokens.tokens, 128, 2048))

            val legacy = ByteConservativeTextProvider(contextTokens = 1024)
            val legacyRuntime = runtime(RuntimePlatform(downloaded = legacy))
            legacyRuntime.selectBackend(TextBackend.DOWNLOADED)
            legacyRuntime.addExampleNotes()
            legacyRuntime.indexNotes()
            val legacyCompleted =
                assertIs<RagEvent.Completed>(
                    legacyRuntime.answerNotes("How can I repair a flat bicycle tire with a pump?").toList().last(),
                )
            assertTrue(
                legacyCompleted.response.context.citations
                    .isEmpty(),
                "The old profile could complete text while dropping every source.",
            )
        }

    @Test
    fun explicitCompressionRetainsSourceTurnsAndSeparatesDerivedSummary() =
        runTest {
            val runtime = runtime(RuntimePlatform())
            repeat(3) { runtime.chat("Question $it").collect() }
            runtime.compressHistory()
            val snapshot = runtime.snapshot()
            assertEquals(6, snapshot.messages.size)
            assertTrue(snapshot.summaryPresent)
            runtime.clearHistory()
            assertFalse(runtime.snapshot().summaryPresent)
        }

    @Test
    fun localIndexActuallyRetrievesNotesAndReusesUnchangedEmbeddings() =
        runTest {
            val embedding = RuntimeEmbedding()
            val notes = RuntimeNotes()
            notes.save(SampleNote("user-note", "My note", "A short personal test note."))
            val runtime = runtime(RuntimePlatform(embedding = embedding), notes)
            runtime.addExampleNotes()
            runtime.addExampleNotes()
            assertEquals(5, runtime.snapshot().notes.size)
            assertEquals(
                "My note",
                runtime
                    .snapshot()
                    .notes
                    .first()
                    .title,
            )
            runtime.indexNotes()
            val initialCalls = embedding.calls
            runtime.indexNotes()
            assertEquals(initialCalls, embedding.calls)
            val matches = runtime.search("How to repair a bike tire?")
            assertEquals("Bicycle repair", matches.first().title)
            val rag = runtime.answerNotes("How to repair a bike tire?").toList()
            val completed = assertIs<RagEvent.Completed>(rag.last())
            assertTrue(
                completed.response.context.citations
                    .isNotEmpty(),
            )
        }

    @Test
    fun noteLimitsAndLocalOnlyDestinationsAreCheckedBeforeContentCalls() =
        runTest {
            val remote = RecordingTextProvider(location = ExecutionLocation.REMOTE)
            val runtime = runtime(RuntimePlatform(system = remote))
            assertFailsWith<SampleFailure> { runtime.saveNote("", "body") }
            assertFailsWith<SampleFailure> { runtime.saveNote("title", "x".repeat(4097)) }
            assertFailsWith<SampleFailure> { runtime.selectBackend(TextBackend.SYSTEM) }
            assertEquals(0, remote.statusCalls)
            assertEquals(0, remote.streamCalls)
            val remoteEmbedding = RuntimeEmbedding(ExecutionLocation.REMOTE)
            val retrieval = runtime(RuntimePlatform(embedding = remoteEmbedding))
            retrieval.addExampleNotes()
            assertFailsWith<SampleFailure> { retrieval.indexNotes() }
            assertEquals(0, remoteEmbedding.calls)
            assertEquals(0, remoteEmbedding.probes)
        }

    @Test
    fun closeIsIdempotentAndBlocksLaterOperations() =
        runTest {
            val platform = RuntimePlatform()
            var storeCloses = 0
            val dispatcher = StandardTestDispatcher(testScheduler)
            val runtime =
                DefaultSampleRuntime(
                    platform,
                    MemorySessionStore(dispatcher),
                    MemoryVectorStore(dispatcher),
                    RuntimeNotes(),
                    closeStores = { storeCloses++ },
                    processingDispatcher = dispatcher,
                )
            runtime.close()
            runtime.close()
            assertEquals(1, platform.releases)
            assertEquals(1, storeCloses)
            assertFailsWith<SampleFailure> { runtime.snapshot() }
        }

    private fun TestScope.runtime(
        platform: RuntimePlatform,
        notes: RuntimeNotes = RuntimeNotes(),
    ): DefaultSampleRuntime {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return DefaultSampleRuntime(
            platform,
            MemorySessionStore(dispatcher),
            MemoryVectorStore(dispatcher),
            notes,
            processingDispatcher = dispatcher,
        )
    }
}

private open class RecordingTextProvider(
    private val available: Boolean = true,
    private val output: String = "A complete scripted test reply.",
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
    private val behavior: (suspend kotlinx.coroutines.flow.FlowCollector<ProviderEvent>.() -> Unit)? = null,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId("recording-${nextProviderId++}"), location)
    var statusCalls = 0
    var streamCalls = 0

    override suspend fun status(): ProviderStatus {
        statusCalls++
        return ProviderStatus(
            if (available) ProviderAvailability.Available else ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY),
            ProviderCapabilities(8192, 512),
        )
    }

    override suspend fun countTokens(request: GenerationRequest) = TokenCount((request.prompt.length + 3) / 4)

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            streamCalls++
            if (behavior != null) {
                behavior.invoke(this)
            } else {
                emit(ProviderEvent.TextDelta(output))
                emit(ProviderEvent.Completed())
            }
        }
}

private var nextProviderId = 0

private class NativeTextProvider :
    RecordingTextProvider(),
    ConstrainedInferenceProvider {
    var sawConstraint = false

    override suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport = ConstraintSupport.Supported

    override suspend fun status(): ProviderStatus =
        ProviderStatus(
            ProviderAvailability.Available,
            ProviderCapabilities(
                8192,
                512,
                dev.ondevice.ai.core.Capability.entries
                    .toSet(),
            ),
        )

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            sawConstraint = request.outputConstraint != null
            emit(ProviderEvent.TextDelta("{\"question\":\"Question?\",\"answer\":\"Answer.\"}"))
            emit(ProviderEvent.Completed())
        }
}

/**
 * Mirrors Android's conservative counter: rendered UTF-8 bytes, native-schema
 * bytes, and 64 framing tokens. The fixture uses explicit chat markers rather
 * than claiming the exact production SDK template or an exact tokenizer count.
 */
private class ByteConservativeTextProvider(
    private val contextTokens: Int,
) : ConstrainedInferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId("byte-budget-${nextProviderId++}"), ExecutionLocation.ON_DEVICE)
    val counted = mutableListOf<Pair<GenerationRequest, TokenCount>>()
    val generated = mutableListOf<GenerationRequest>()

    override suspend fun status(): ProviderStatus =
        ProviderStatus(
            ProviderAvailability.Available,
            ProviderCapabilities(
                contextTokens,
                128,
                dev.ondevice.ai.core.Capability.entries
                    .toSet(),
            ),
        )

    override suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport = ConstraintSupport.Supported

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        val rendered = "<|im_start|>user\n${request.prompt}<|im_end|>\n<|im_start|>assistant\n"
        val schemaBytes =
            request.outputConstraint
                ?.schemaJson
                ?.encodeToByteArray()
                ?.size ?: 0
        val count = TokenCount(rendered.encodeToByteArray().size + schemaBytes + 64, TokenAccuracy.ESTIMATED)
        counted += request to count
        return count
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            generated += request
            emit(
                ProviderEvent.TextDelta(
                    if (request.outputConstraint == null) {
                        "Patch the bicycle inner tube, then inflate it with a pump."
                    } else {
                        "{\"question\":\"Question?\",\"answer\":\"Answer.\"}"
                    },
                ),
            )
            emit(ProviderEvent.Completed())
        }
}

private class RuntimePlatform(
    val demo: InferenceProvider = DemoInferenceProvider(0),
    val system: InferenceProvider = RecordingTextProvider(),
    val downloaded: InferenceProvider = RecordingTextProvider(),
    val embedding: RuntimeEmbedding = RuntimeEmbedding(),
) : SamplePlatform {
    var releases = 0

    override suspend fun modelSummary() = ModelSummary()

    override fun provider(backend: TextBackend): InferenceProvider =
        when (backend) {
            TextBackend.DEMO -> demo
            TextBackend.SYSTEM -> system
            TextBackend.DOWNLOADED -> downloaded
        }

    override fun embeddings(): EmbeddingProvider = embedding

    override suspend fun checkSystem() = "Available"

    override suspend fun downloadSystem(onProgress: (String) -> Unit) {
        onProgress("Requested")
    }

    override suspend fun importModels(open: () -> InputStream) {
        open().close()
    }

    override suspend fun importInboxModels() = Unit

    override suspend fun loadTextModel() = Unit

    override suspend fun loadSearchModel() = Unit

    override suspend fun releaseModels() {
        releases++
    }
}

private class RuntimeNotes : SampleNoteStore {
    private val notes = linkedMapOf<String, SampleNote>()

    override suspend fun load() = notes.values.toList()

    override suspend fun save(note: SampleNote) {
        notes[note.id] = note
    }
}

private class RuntimeEmbedding(
    private val location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
) : EmbeddingProvider {
    override val descriptor = ProviderDescriptor(ProviderId("test-local-embedding"), location)
    override val profile = EmbeddingProfile("test", "v1", 4, "test-v1", "document-v1", "query-v1")
    var calls = 0
    var probes = 0

    override suspend fun status(): EmbeddingStatus {
        probes++
        return EmbeddingStatus(ProviderAvailability.Available, 1, 8192)
    }

    override suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector> {
        calls += request.texts.size
        return request.texts.map { text ->
            val lower = text.lowercase()
            val index =
                when {
                    "bicycle" in lower || "bike" in lower || "tire" in lower -> 0
                    "bread" in lower || "starter" in lower -> 1
                    "telescope" in lower || "stars" in lower -> 2
                    else -> 3
                }
            EmbeddingVector(FloatArray(4) { if (it == index) 1f else 0f })
        }
    }
}
