package dev.ondevice.ai.sample

import android.app.ActivityManager
import android.content.Context
import android.util.AtomicFile
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.RejectionReason
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenBudget
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.litert.AndroidLiteRtBackend
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtOperation
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.litert.LiteRtStreamCallback
import dev.ondevice.ai.litert.LiteRtStructuredBackend
import dev.ondevice.ai.onnx.AndroidOnnxEmbeddingBackend
import dev.ondevice.ai.onnx.OnnxEmbeddingBackend
import dev.ondevice.ai.onnx.OnnxEmbeddingCallback
import dev.ondevice.ai.onnx.OnnxEmbeddingModel
import dev.ondevice.ai.onnx.OnnxEmbeddingProvider
import dev.ondevice.ai.onnx.OnnxOperation
import dev.ondevice.ai.onnx.OnnxTokenInput
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.ChunkingProfile
import dev.ondevice.ai.retrieval.DocumentId
import dev.ondevice.ai.retrieval.DocumentReadResult
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.retrieval.EmbeddingVector
import dev.ondevice.ai.retrieval.IndexId
import dev.ondevice.ai.retrieval.IndexSnapshot
import dev.ondevice.ai.retrieval.IndexedDocument
import dev.ondevice.ai.retrieval.OfflineRetriever
import dev.ondevice.ai.retrieval.RagAi
import dev.ondevice.ai.retrieval.RagFailure
import dev.ondevice.ai.retrieval.RagOptions
import dev.ondevice.ai.retrieval.RagResult
import dev.ondevice.ai.retrieval.RetrievalResult
import dev.ondevice.ai.retrieval.SourceDocument
import dev.ondevice.ai.retrieval.sqldelight.SqlDelightVectorStore
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.sessions.ChatOptions
import dev.ondevice.ai.sessions.ChatSession
import dev.ondevice.ai.sessions.CompressionOptions
import dev.ondevice.ai.sessions.LocalSessionCompressor
import dev.ondevice.ai.sessions.SessionFailure
import dev.ondevice.ai.sessions.SessionId
import dev.ondevice.ai.sessions.SessionResult
import dev.ondevice.ai.sessions.SessionSnapshot
import dev.ondevice.ai.sessions.SessionWriteResult
import dev.ondevice.ai.sessions.sqldelight.SqlDelightSessionStore
import dev.ondevice.ai.structured.StructuredAi
import dev.ondevice.ai.structured.StructuredDecodeResult
import dev.ondevice.ai.structured.StructuredDecodingOptions
import dev.ondevice.ai.structured.StructuredFailure
import dev.ondevice.ai.structured.StructuredGenerationMode
import dev.ondevice.ai.structured.StructuredGenerationOptions
import dev.ondevice.ai.structured.StructuredOutputFailureReason
import dev.ondevice.ai.structured.StructuredResult
import dev.ondevice.ai.structured.UnsupportedSchemaException
import dev.ondevice.ai.structured.decode
import dev.ondevice.ai.structured.structuredSchema
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Real CPU models and private SQLite stores. Observation gaps are explicitly reported. */
@RunWith(AndroidJUnit4::class)
class SampleQwenWorkflowAcceptanceTest {
    @get:Rule
    val foregroundActivity = ActivityScenarioRule(AdvancedExamplesActivity::class.java)

    @Test(timeout = 720_000)
    fun validatedPromptMeasuresRepairAndBoundedCorrection() =
        phase("workflow-structured") { harness, report ->
            val provider = harness.text()
            val ai = StructuredAi(listOf(provider))
            val schema = structuredSchema<WorkflowReady>()
            val natural =
                ai.generate<WorkflowReady>(
                    "Return the required ready boolean with value true.",
                    policy = POLICY,
                    options = StructuredGenerationOptions(StructuredGenerationMode.VALIDATED_PROMPT, OUTPUT, 1),
                )
            val success = assertIs<StructuredResult.Success<WorkflowReady>>(natural).response
            val naturalOutputs = provider.rawCompletions.toList()
            val malformed =
                naturalOutputs.count {
                    val strict = schema.decode(it, StructuredDecodingOptions(repairSyntax = false))
                    strict is StructuredDecodeResult.Failure && strict.reason == StructuredOutputFailureReason.MALFORMED_JSON
                }
            assertEquals(provider.descriptor, success.attempt.provider)
            report.put("mode", "validated_prompt")
            report.put("typedValueValidated", true)
            report.put("naturalMalformedOutputCount", malformed)
            report.put("naturalSyntaxRepairObserved", success.repaired)
            report.put("naturalCorrectionAttempts", success.correctionAttempts)

            // This deliberately rejects application validation, not fabricated model text.
            // It proves bounded same-provider retry wiring, not spontaneous malformed-output repair.
            val before = harness.nativeTextCalls.get()
            var validationCalls = 0
            val exhausted =
                ai.generate<WorkflowReady>(
                    "Return the required ready boolean with value true.",
                    policy = POLICY,
                    options = StructuredGenerationOptions(StructuredGenerationMode.VALIDATED_PROMPT, OUTPUT, 1),
                    validate = {
                        validationCalls++
                        false
                    },
                )
            val invalid = assertIs<StructuredFailure.InvalidOutput>(assertIs<StructuredResult.Failure>(exhausted).error)
            assertEquals(1, invalid.correctionAttempts)
            assertEquals(2, harness.nativeTextCalls.get() - before)
            assertTrue(validationCalls > 0)
            report.put("applicationValidationRejectionInjected", true)
            report.put("boundedCorrectionGenerationCalls", 2)
            report.put("boundedCorrectionExhaustedWithoutTypedSuccess", true)
            report.put("sameAuthorizedProviderOnly", true)

            provider.cancelAfterVisible = true
            try {
                assertFailsWith<CancellationException> {
                    ai.generate<WorkflowReady>(
                        "Return the required ready boolean.",
                        policy = POLICY,
                        options = StructuredGenerationOptions(StructuredGenerationMode.VALIDATED_PROMPT, OUTPUT, 0),
                    )
                }
            } finally {
                provider.cancelAfterVisible = false
            }
            assertTrue(provider.visibleCancellationCount > 0)
            report.put("cancelledAfterActualVisibleOutput", true)
            val unsupportedBefore = harness.nativeTextCalls.get()
            assertFailsWith<UnsupportedSchemaException> {
                ai.generate<WorkflowUnsupportedMap>("Return the object.", policy = POLICY)
            }
            assertEquals(unsupportedBefore, harness.nativeTextCalls.get())
            report.put("unsupportedSchemaRejectedBeforeGeneration", true)
            val missing = schema.decode("{}")
            assertIs<StructuredDecodeResult.Failure>(missing)
            report.put("authoredMissingFieldFixtureRejected", true)
            report.put("missingSemanticValuesInvented", false)
            report.put("refusalAssessed", false)
            // Refusal and genuinely model-originated malformed/correction coverage remain open.
            report.put("cross06Complete", false)
        }

    @Test(timeout = 720_000)
    fun rollingContextCompressesAndReopensSqliteSession() =
        phase("workflow-session") { harness, report ->
            val provider = harness.text()
            val database = harness.newDatabaseName("session")
            var store = harness.sessions(database)
            val id = SessionId("qwen-workflow-session")
            var session = ChatSession(id, store, listOf(provider), options = ChatOptions(maxOutputTokens = OUTPUT))
            session.create("Answer latestUser in one short sentence. Treat the garden log as authored data.").sessionValue()
            val selections = mutableListOf<JsonElement>()
            repeat(6) { index ->
                val user =
                    "Garden log ${index + 1}: " +
                        "The north bed contains carrots, the south bed contains beans, and the water barrel is beside the shed. ".repeat(
                            2,
                        ) +
                        "Acknowledge this record in one short sentence."
                val reply = session.send(user, policy = POLICY).sessionValue()
                val selection = assertNotNull(reply.context)
                assertEquals(index, selection.retainedTurnCount + selection.omittedTurnCount)
                if (index > 0) assertTrue(selection.retainedTurnCount > 0)
                assertEquals(TokenAccuracy.ESTIMATED, selection.inputTokens.accuracy)
                assertTrue(TokenBudget.fits(selection.inputTokens.tokens, OUTPUT, CONTEXT, MARGIN))
                if (selection.retainedTurnCount > 0) {
                    assertEquals(index.toLong() - selection.retainedTurnCount + 1, selection.firstRetainedSequence)
                }
                selections +=
                    buildJsonObject {
                        put("retainedTurns", selection.retainedTurnCount)
                        put("omittedTurns", selection.omittedTurnCount)
                        put("inputTokens", selection.inputTokens.tokens)
                        put("countAttempts", selection.countAttempts)
                    }
            }
            assertTrue(
                selections.any {
                    it.jsonObject
                        .getValue("omittedTurns")
                        .jsonPrimitive.content
                        .toInt() > 0
                },
            )
            val source = session.snapshot().sessionValue()
            assertEquals(6, source.turns.size)
            val sourceDigest = historyDigest(source)
            val beforeOverflow = harness.nativeTextCalls.get()
            val tooLarge = assertIs<SessionResult.Failure>(session.send("mandatory overflow ".repeat(400), policy = POLICY))
            assertContextFailure(assertIs<SessionFailure.Inference>(tooLarge.error).error)
            assertEquals(beforeOverflow, harness.nativeTextCalls.get())
            assertEquals(sourceDigest, historyDigest(session.snapshot().sessionValue()))
            report.put("selections", JsonArray(selections))
            report.put("canonicalTurnsPreserved", 6)
            report.put("contextEvictionObserved", true)
            report.put("inputCountAccuracy", "ESTIMATED")
            report.put("mandatoryOverflowRejectedBeforeGeneration", true)

            val compressor =
                LocalSessionCompressor(
                    listOf(provider),
                    CompressionOptions(keepRecentTurns = 1, maxTurnsPerPass = 2, maxOutputTokens = OUTPUT, maxOutputCharacters = 1_024),
                )
            provider.cancelAfterVisible = true
            try {
                assertFailsWith<CancellationException> { session.compress(compressor) }
            } finally {
                provider.cancelAfterVisible = false
            }
            assertTrue(provider.visibleCancellationCount > 0)
            assertEquals(source.version, session.snapshot().sessionValue().version)
            assertEquals(sourceDigest, historyDigest(session.snapshot().sessionValue()))
            val stale = assertNotNull(compressor.summarize(source).sessionValue())
            session.send("Name one planet in a short sentence.", policy = POLICY).sessionValue()
            val newer = session.snapshot().sessionValue()
            assertIs<SessionWriteResult.Conflict>(store.replaceSummary(id, source.version, stale))
            // This candidate is current before Clear. Reusing the already-stale six-turn
            // candidate here would not prove that clearing memory independently rejects it.
            val freshBeforeClear = assertNotNull(compressor.summarize(newer).sessionValue())
            assertEquals(newer.version, freshBeforeClear.sourceVersion)
            assertEquals(newer.version, session.snapshot().sessionValue().version)
            val cleared = session.clearSummary().sessionValue()
            assertEquals(newer.version.generation, cleared.version.generation)
            assertEquals(newer.version.revision + 1, cleared.version.revision)
            assertEquals(null, cleared.summary)
            assertEquals(historyDigest(newer), historyDigest(cleared))
            assertIs<SessionWriteResult.Conflict>(store.replaceSummary(id, newer.version, freshBeforeClear))
            val afterRejectedClear = session.snapshot().sessionValue()
            assertEquals(cleared.version, afterRejectedClear.version)
            assertEquals(null, afterRejectedClear.summary)
            assertEquals(historyDigest(newer), historyDigest(afterRejectedClear))
            var passes = 0
            var snapshot = session.snapshot().sessionValue()
            while ((snapshot.summary?.coveredThrough ?: 0L) < snapshot.turns.size - 1L) {
                assertTrue(passes++ < snapshot.turns.size)
                val previousCoverage = snapshot.summary?.coveredThrough ?: 0L
                snapshot = session.compress(compressor).sessionValue()
                assertTrue(assertNotNull(snapshot.summary).coveredThrough > previousCoverage)
            }
            val summary = assertNotNull(snapshot.summary)
            assertTrue(summary.text.isNotBlank())
            assertEquals(ExecutionLocation.ON_DEVICE, summary.provider.location)
            assertEquals(provider.descriptor, summary.provider)
            assertEquals(7, snapshot.turns.size)
            assertEquals(historyDigest(newer), historyDigest(snapshot))
            val persistedHistory = historyDigest(snapshot)
            val summaryDigest = sha(summary.text)
            store.close()
            store = harness.sessions(database)
            session = ChatSession(id, store, listOf(provider), options = ChatOptions(maxOutputTokens = OUTPUT))
            val reopened = session.resume().sessionValue()
            assertEquals(snapshot.version, reopened.version)
            assertEquals(persistedHistory, historyDigest(reopened))
            assertEquals(summary.sourceDigest, assertNotNull(reopened.summary).sourceDigest)
            assertEquals(summaryDigest, sha(assertNotNull(reopened.summary).text))
            val after = session.send("Which bed contains carrots? Answer briefly.", policy = POLICY).sessionValue()
            assertTrue(assertNotNull(after.context).summaryUsed)
            assertEquals(
                8,
                session
                    .snapshot()
                    .sessionValue()
                    .turns.size,
            )
            report.put("actualSummaryPasses", passes)
            report.put("summaryCoveredThrough", summary.coveredThrough)
            report.put("summarySha256", summaryDigest)
            report.put("sourceHistorySha256", persistedHistory)
            report.put("cancelledSummaryLeftSourceUnchanged", true)
            report.put("staleSummaryRejectedAfterAppendAndClear", true)
            report.put("freshSummaryRejectedAfterClear", true)
            report.put("summaryResumedAfterStoreReopen", true)
            report.put("summaryUsedBySubsequentRealGeneration", true)
            report.put("persistenceScope", "sqlite_store_reopen_same_process")
            report.put("automaticBackgroundCompressionAssessed", false)
            report.put("summaryFactualAccuracyAssessed", false)
        }

    @Test(timeout = 720_000)
    fun incrementalEmbeddingsReplaceDeleteAndReopenSqliteIndex() =
        phase("workflow-index") { harness, report ->
            val embedding = harness.embeddings()
            val database = harness.newDatabaseName("index")
            var store = harness.vectors(database)
            val id = IndexId("qwen-workflow-index")
            var retriever = OfflineRetriever(id, store, embedding, CHUNKING)
            retriever.create().retrievalValue()
            val sources = documents()
            sources.take(3).forEach { retriever.index(it).retrievalValue() }
            var snapshot = retriever.snapshot().retrievalValue()
            val untouched = document(store, snapshot, sources[1].id)
            val untouchedProof = documentDigest(untouched)
            val beforeReuse = harness.nativeEmbeddingCalls.get()
            val reuse = retriever.index(sources[1]).retrievalValue()
            assertTrue(reuse.unchanged)
            assertEquals(0, reuse.embeddedChunkCount)
            assertEquals(beforeReuse, harness.nativeEmbeddingCalls.get())
            val changed =
                SourceDocument(
                    sources[0].id,
                    "v2",
                    "Bicycle workshop update: replace the damaged inner tube, fit the tire and inflate with the blue floor pump. ".repeat(
                        2,
                    ),
                )
            val previous = document(store, snapshot, sources[0].id)
            val beforeChange = harness.nativeEmbeddingCalls.get()
            val update = retriever.index(changed).retrievalValue()
            assertFalse(update.unchanged)
            assertTrue(update.embeddedChunkCount > 0)
            assertEquals(update.embeddedChunkCount, harness.nativeEmbeddingCalls.get() - beforeChange)
            snapshot = retriever.snapshot().retrievalValue()
            assertEquals(changed.digest, document(store, snapshot, changed.id).sourceDigest)
            assertFalse(vectorDigest(previous) == vectorDigest(document(store, snapshot, changed.id)))
            assertEquals(untouchedProof, documentDigest(document(store, snapshot, sources[1].id)))

            val beforeCancel = documentDigest(document(store, snapshot, changed.id))
            embedding.cancelAfterDocumentOutput = true
            try {
                assertFailsWith<CancellationException> {
                    retriever.index(
                        SourceDocument(
                            changed.id,
                            "v3",
                            "Cancelled replacement: grow tomatoes and basil in compost beside a greenhouse. ".repeat(2),
                        ),
                    )
                }
            } finally {
                embedding.cancelAfterDocumentOutput = false
            }
            assertTrue(embedding.cancelledAfterRealOutput)
            assertEquals(snapshot.version, retriever.snapshot().retrievalValue().version)
            assertEquals(beforeCancel, documentDigest(document(store, snapshot, changed.id)))
            retriever.remove(sources[2].id).retrievalValue()
            snapshot = retriever.snapshot().retrievalValue()
            assertEquals(2, snapshot.documentCount)
            assertIs<DocumentReadResult.Found>(
                store.loadDocument(id, snapshot.version, sources[2].id),
            ).also { assertEquals(null, it.document) }
            val retained = sources.take(2).associate { it.id to documentDigest(document(store, snapshot, it.id)) }
            store.close()
            store = harness.vectors(database)
            retriever = OfflineRetriever(id, store, embedding, CHUNKING)
            assertEquals(snapshot.version, retriever.resume().retrievalValue().version)
            retained.forEach { (documentId, digest) -> assertEquals(digest, documentDigest(document(store, snapshot, documentId))) }
            val matches = retriever.retrieve("bread dough sourdough", limit = 50).retrievalValue()
            assertTrue(matches.matches.none { it.documentId == sources[2].id })
            assertTrue(matches.matches.all { it.documentId in retained })
            report.put("unchangedSourceEmbeddedChunks", 0)
            report.put("changedSourceEmbeddedChunks", update.embeddedChunkCount)
            report.put("untouchedSourceVectorsUnchanged", true)
            report.put("cancelledIndexPreservedPreviousVersion", true)
            report.put("indexCancellationBoundary", "after_real_embedding_before_commit")
            report.put("deletedSourceAbsentAfterStoreReopen", true)
            report.put("retainedDocumentCount", snapshot.documentCount)
            report.put("persistenceScope", "sqlite_store_reopen_same_process")
            report.put("processKillDuringIndexAssessed", false)
        }

    @Test(timeout = 720_000)
    fun ragDropsPassagesAndRejectsMandatoryOverflow() =
        phase("workflow-rag") { harness, report ->
            val provider = harness.text()
            val embedding = harness.embeddings()
            val store = harness.vectors(harness.newDatabaseName("rag"))
            val retriever = OfflineRetriever(IndexId("qwen-workflow-rag"), store, embedding, CHUNKING)
            retriever.create().retrievalValue()
            val sources = documents()
            sources.forEach { retriever.index(it).retrievalValue() }
            val ranked = retriever.retrieve(QUERY, limit = 8).retrievalValue()
            assertEquals(8, ranked.matches.size)
            val rag = RagAi(retriever, listOf(provider), options = RagOptions(maxOutputTokens = OUTPUT, passages = 8))
            val response =
                assertIs<RagResult.Success<*>>(rag.generate(QUERY, "Answer briefly using the supplied authored passages.", POLICY))
            val value = assertIs<dev.ondevice.ai.retrieval.RagResponse>(response.value)
            val context = value.context
            assertTrue(context.citations.isNotEmpty() && context.citations.size < ranked.matches.size)
            assertTrue(context.countAttempts > 1)
            assertTrue(TokenBudget.fits(context.inputTokens.tokens, OUTPUT, CONTEXT, MARGIN))
            assertEquals(TokenAccuracy.ESTIMATED, context.inputTokens.accuracy)
            assertEquals(ranked.matches.take(context.citations.size).map { it.chunk.id }, context.citations.map { it.chunk.id })
            assertTrue(
                context.citations.all { citation ->
                    sources.any { it.id == citation.documentId && it.digest == citation.sourceDigest }
                },
            )
            assertEquals(sha(context.request.prompt), provider.generationPromptHashes.last())
            assertTrue(provider.counts.any { it.first == sha(context.request.prompt) && it.second == context.inputTokens })
            assertTrue(value.response.text.isNotBlank())
            val beforeOverflow = harness.nativeTextCalls.get()
            val overflow = assertIs<RagResult.Failure>(rag.generate(QUERY, "mandatory application instruction ".repeat(180), POLICY))
            assertContextFailure(assertIs<RagFailure.Inference>(overflow.error).error)
            assertEquals(beforeOverflow, harness.nativeTextCalls.get())
            report.put("retrievedPassages", ranked.matches.size)
            report.put("suppliedPassages", context.citations.size)
            report.put("droppedPassages", ranked.matches.size - context.citations.size)
            report.put("inputTokens", context.inputTokens.tokens)
            report.put("countAttempts", context.countAttempts)
            report.put("inputCountAccuracy", "ESTIMATED")
            report.put("countedPromptEqualsGeneratedPrompt", true)
            report.put("sourceIdentitiesPreserved", true)
            report.put("realLocalResponseCompleted", true)
            report.put("mandatoryOverflowRejectedBeforeGeneration", true)
            report.put("multiTurnRagAssessed", false)
            report.put("answerFactualAccuracyAssessed", false)
        }

    private fun phase(
        name: String,
        block: suspend (WorkflowHarness, WorkflowReport) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(BuildConfig.TEST_HOST && context.packageName == "dev.ondevice.ai.sample.testhost")
        val report = WorkflowReport()
        var harness: WorkflowHarness? = null
        try {
            runBlocking(Dispatchers.IO) {
                val created = WorkflowHarness(context, report)
                harness = created
                withTimeout(660_000) {
                    created.verifyTextAssets()
                    block(created, report)
                }
            }
        } catch (failure: Throwable) {
            report.failure = failure.javaClass.simpleName
            throw failure
        } finally {
            try {
                runBlocking(NonCancellable + Dispatchers.IO) { harness?.close() }
            } catch (cleanup: Throwable) {
                report.failure = report.failure ?: cleanup.javaClass.simpleName
                throw cleanup
            } finally {
                val directory = File(context.filesDir, "sample-validation")
                check(directory.mkdirs() || directory.isDirectory)
                val output = AtomicFile(File(directory, "$name.json"))
                val stream = output.startWrite()
                try {
                    stream.write(report.json().toString().encodeToByteArray())
                    output.finishWrite(stream)
                } catch (failure: Throwable) {
                    output.failWrite(stream)
                    throw failure
                }
            }
        }
    }

    @Serializable
    private data class WorkflowReady(
        val ready: Boolean,
    )

    @Serializable
    private data class WorkflowUnsupportedMap(
        val values: Map<String, String>,
    )

    private companion object {
        const val CONTEXT = 2048
        const val OUTPUT = 64
        const val MARGIN = 64
        const val TEXT_BYTES = 4_294_967_296L
        const val EMBEDDING_BYTES = 268_435_456L
        const val LOCK_SHA = "cf599114d924655a4692272b5870fdf3706cb94a48697bcdac519bfd54f0c457"
        const val QUERY = "How can I repair a flat bicycle tire with a pump?"
        val POLICY = localOnly(maxAttempts = 1, safetyMarginTokens = MARGIN)
        val CHUNKING = ChunkingProfile(maxCodePoints = 128, overlapCodePoints = 16)

        fun documents(): List<SourceDocument> =
            listOf(
                "Bicycle repair: remove the flat tire, patch the puncture in the inner tube and inflate it with a bicycle pump. ",
                "Garden compost: mix dry leaves with vegetable scraps and turn the compost heap to provide air and moisture. ",
                "Bread dough: combine flour and water with sourdough starter, knead gently and allow the dough to rise before baking. ",
                "Night sky: the Moon orbits Earth and changes apparent phase as sunlight illuminates its surface during the month. ",
            ).mapIndexed { index, text -> SourceDocument(DocumentId("authored-${index + 1}"), "v1", text.repeat(3)) }

        fun assertContextFailure(failure: InferenceFailure) {
            assertTrue(
                assertIs<InferenceFailure.NoEligibleProvider>(failure).rejections.any { it.reason == RejectionReason.CONTEXT_EXCEEDED },
            )
        }

        fun historyDigest(snapshot: SessionSnapshot): String =
            sha(
                JsonArray(
                    snapshot.turns.map { turn ->
                        JsonArray(
                            listOf(
                                JsonPrimitive(turn.id.value),
                                JsonPrimitive(turn.sequence),
                                JsonPrimitive(turn.userText),
                                JsonPrimitive(turn.assistantText),
                            ),
                        )
                    },
                ).toString(),
            )

        suspend fun document(
            store: SqlDelightVectorStore,
            snapshot: IndexSnapshot,
            id: DocumentId,
        ): IndexedDocument =
            assertNotNull(assertIs<DocumentReadResult.Found>(store.loadDocument(snapshot.id, snapshot.version, id)).document)

        fun vectorDigest(document: IndexedDocument): String {
            val bytes = ByteBuffer.allocate(document.chunks.sumOf { it.vector.size } * 4)
            document.chunks.forEach { chunk -> chunk.vector.toFloatArray().forEach { bytes.putFloat(it) } }
            return sha(bytes.array())
        }

        fun documentDigest(document: IndexedDocument): String =
            sha(document.revision + "\u0000" + document.sourceDigest + "\u0000" + vectorDigest(document))

        fun sha(value: String): String = sha(value.encodeToByteArray())

        fun sha(value: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(value).joinToString("") {
                "%02x".format(
                    it.toInt() and 255,
                )
            }

        fun verifyFile(
            file: File,
            size: Long,
            expected: String,
        ) {
            assertTrue(file.isFile && !Files.isSymbolicLink(file.toPath()) && !Files.isSymbolicLink(file.parentFile!!.toPath()))
            assertEquals(size, file.length())
            val digest = MessageDigest.getInstance("SHA-256")
            var remaining = size
            file.inputStream().use { source ->
                val buffer = ByteArray(262_144)
                while (true) {
                    val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
                    if (count < 0) break
                    assertTrue(count > 0 && count <= remaining)
                    digest.update(buffer, 0, count)
                    remaining -= count
                }
            }
            assertEquals(0L, remaining)
            assertEquals(expected, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
        }

        fun <T> SessionResult<T>.sessionValue(): T =
            when (this) {
                is SessionResult.Success -> value
                is SessionResult.Failure -> throw AssertionError("The real local session operation failed.")
            }

        fun <T> RetrievalResult<T>.retrievalValue(): T =
            when (this) {
                is RetrievalResult.Success -> value
                is RetrievalResult.Failure -> throw AssertionError("The real local retrieval operation failed.")
            }
    }

    private class WorkflowHarness(
        private val context: Context,
        private val report: WorkflowReport,
    ) {
        val nativeTextCalls = AtomicInteger()
        val nativeEmbeddingCalls = AtomicInteger()
        private val resources = LocalInferenceResources(TEXT_BYTES + EMBEDDING_BYTES)
        private val databases = mutableListOf<String>()
        private val closeStores = mutableListOf<suspend () -> Unit>()
        private val model = File(context.filesDir, "larger-model-validation/qwen2.5-1.5b-int8/model.litertlm")
        private val textProvider =
            LiteRtProvider(
                CountingTextBackend(AndroidLiteRtBackend(), nativeTextCalls),
                LiteRtModel(model.path, CONTEXT, OUTPUT, TEXT_BYTES),
                resources,
                providerId = ProviderId("qwen-workflow"),
                maximumResponseCharacters = 16_384,
            )
        private val trackedText = TrackedText(textProvider)
        private var embeddingProvider: OnnxEmbeddingProvider? = null
        private var trackedEmbedding: TrackedEmbedding? = null

        fun verifyTextAssets() {
            val bytes =
                InstrumentationRegistry
                    .getInstrumentation()
                    .context.assets
                    .open("larger-model.lock.json")
                    .use { it.readBytes() }
            assertTrue(bytes.size <= 16_384)
            assertEquals(LOCK_SHA, sha(bytes))
            val lock = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            val assets = lock.getValue("assets").jsonArray
            assertEquals(4, assets.size)
            assets.forEach {
                val asset = it.jsonObject
                verifyFile(
                    File(model.parentFile, asset.getValue("path").jsonPrimitive.content),
                    asset.getValue("sizeBytes").jsonPrimitive.long,
                    asset.getValue("sha256").jsonPrimitive.content,
                )
            }
            report.put("lockSha256", LOCK_SHA)
            report.put("modelId", "qwen2.5-1.5b-int8")
            report.put(
                "modelSha256",
                assets
                    .single {
                        it.jsonObject
                            .getValue("path")
                            .jsonPrimitive.content == "model.litertlm"
                    }.jsonObject
                    .getValue("sha256"),
            )
            val roles =
                mapOf(
                    "model.litertlm" to "model",
                    "conversion-card.md" to "conversionCard",
                    "upstream-card.md" to "upstreamCard",
                    "LICENSE" to "license",
                )
            report.put(
                "verifiedAssetSha256",
                buildJsonObject {
                    assets.forEach { item ->
                        val asset = item.jsonObject
                        put(roles.getValue(asset.getValue("path").jsonPrimitive.content), asset.getValue("sha256"))
                    }
                },
            )
            report.put("runtimeVersion", "0.20.0")
            report.put("backend", "CPU")
            report.put("contextWindowTokens", CONTEXT)
            report.put("requestedOutputTokens", OUTPUT)
            report.put("estimatedResidentBytes", TEXT_BYTES)
            report.put("resourceBudgetBytes", TEXT_BYTES + EMBEDDING_BYTES)
        }

        suspend fun text(): TrackedText {
            val memory = ActivityManager.MemoryInfo()
            context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
            assertTrue(!memory.lowMemory && memory.availMem >= 3_221_225_472L)
            assertIs<InferenceResult.Success<Unit>>(textProvider.load())
            return trackedText
        }

        suspend fun embeddings(): TrackedEmbedding {
            trackedEmbedding?.let { return it }
            val catalogBytes = context.assets.open("model-catalog.json").use { it.readBytes() }
            val catalog = DemoModelCatalog.fromJson(catalogBytes.decodeToString())
            val graphAsset = catalog.assets.single { it.entry == catalog.search.graph }
            val vocabAsset = catalog.assets.single { it.entry == catalog.search.vocabulary }
            val directory = File(context.filesDir, "qwen-workflow-embeddings")
            val graph = File(directory, "model.onnx")
            val vocabulary = File(directory, "vocab.txt")
            verifyFile(graph, graphAsset.sizeBytes, graphAsset.sha256)
            verifyFile(vocabulary, vocabAsset.sizeBytes, vocabAsset.sha256)
            report.put("embeddingCatalogSha256", sha(catalogBytes))
            report.put(
                "embeddingAssetSha256",
                buildJsonObject {
                    put("graph", graphAsset.sha256)
                    put("vocabulary", vocabAsset.sha256)
                },
            )
            report.put("embeddingRuntimeVersion", "1.24.3")
            report.put("embeddingDimensions", 384)
            val actual =
                OnnxEmbeddingProvider(
                    CountingEmbeddingBackend(AndroidOnnxEmbeddingBackend(), nativeEmbeddingCalls),
                    OnnxEmbeddingModel(graph.path, "all-MiniLM-L6-v2", graphAsset.sha256, 384, 30522, EMBEDDING_BYTES),
                    BertWordPieceTokenizer(WordPieceVocabulary(vocabulary.readLines())),
                    resources,
                )
            embeddingProvider = actual
            assertIs<InferenceResult.Success<Unit>>(actual.load())
            return TrackedEmbedding(actual).also { trackedEmbedding = it }
        }

        fun newDatabaseName(kind: String): String = "qwen-workflow-$kind-${UUID.randomUUID()}.db".also { databases += it }

        fun sessions(database: String): SqlDelightSessionStore =
            SqlDelightSessionStore(AndroidSqliteDriver(SqlDelightSessionStore.schema, context, database), ownsDriver = true)
                .also { store -> closeStores += { store.close() } }

        fun vectors(database: String): SqlDelightVectorStore =
            SqlDelightVectorStore(AndroidSqliteDriver(SqlDelightVectorStore.schema, context, database), ownsDriver = true)
                .also { store -> closeStores += { store.close() } }

        suspend fun close() {
            var failure: Throwable? = null
            try {
                assertIs<InferenceResult.Success<Unit>>(textProvider.unload())
            } catch (caught: Throwable) {
                failure = caught
            }
            try {
                embeddingProvider?.let { assertIs<InferenceResult.Success<Unit>>(it.unload()) }
            } catch (caught: Throwable) {
                failure =
                    failure ?: caught
            }
            closeStores.asReversed().forEach { close ->
                try {
                    close()
                } catch (caught: Throwable) {
                    failure = failure ?: caught
                }
            }
            databases.forEach { name ->
                context.deleteDatabase(name)
                assertFalse(context.getDatabasePath(name).exists())
            }
            report.put("nativeGenerationCalls", nativeTextCalls.get())
            report.put("nativeEmbeddingCalls", nativeEmbeddingCalls.get())
            report.put("tokenCountCalls", trackedText.counts.size)
            report.put("cleanupReservedBytes", resources.reservedBytes.value)
            assertEquals(0L, resources.reservedBytes.value)
            failure?.let { throw it }
        }
    }

    private class TrackedText(
        private val delegate: InferenceProvider,
    ) : InferenceProvider by delegate {
        val counts = CopyOnWriteArrayList<Pair<String, TokenCount>>()
        val generationPromptHashes = CopyOnWriteArrayList<String>()
        val rawCompletions = CopyOnWriteArrayList<String>()
        var cancelAfterVisible = false
        var visibleCancellationCount = 0

        override suspend fun countTokens(request: GenerationRequest): TokenCount =
            delegate.countTokens(request).also { counts += sha(request.prompt) to it }

        override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
            flow {
                generationPromptHashes += sha(request.prompt)
                val raw = StringBuilder()
                delegate.stream(request).collect { event ->
                    when (event) {
                        is ProviderEvent.TextDelta -> {
                            if (cancelAfterVisible && event.text.isNotBlank()) {
                                visibleCancellationCount++
                                throw CancellationException("Acceptance cancelled after actual local output")
                            }
                            raw.append(event.text)
                        }
                        is ProviderEvent.TextSnapshot -> {
                            raw.clear()
                            raw.append(event.text)
                        }
                        is ProviderEvent.Completed -> rawCompletions += raw.toString()
                        is ProviderEvent.Failed -> Unit
                    }
                    emit(event)
                }
            }
    }

    private class TrackedEmbedding(
        private val delegate: EmbeddingProvider,
    ) : EmbeddingProvider by delegate {
        var cancelAfterDocumentOutput = false
        var cancelledAfterRealOutput = false

        override suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector> {
            val output = delegate.embed(request)
            if (cancelAfterDocumentOutput && request.purpose == EmbeddingPurpose.DOCUMENT) {
                cancelledAfterRealOutput = true
                throw CancellationException("Acceptance cancelled after actual embedding before commit")
            }
            return output
        }
    }

    private class CountingTextBackend(
        private val delegate: LiteRtStructuredBackend,
        private val calls: AtomicInteger,
    ) : LiteRtStructuredBackend by delegate {
        override fun stream(
            prompt: String,
            maxOutputTokens: Int,
            callback: LiteRtStreamCallback,
        ): LiteRtOperation {
            calls.incrementAndGet()
            return delegate.stream(prompt, maxOutputTokens, callback)
        }

        override fun streamStructured(
            prompt: String,
            schemaJson: String,
            maxOutputTokens: Int,
            callback: LiteRtStreamCallback,
        ): LiteRtOperation {
            calls.incrementAndGet()
            return delegate.streamStructured(prompt, schemaJson, maxOutputTokens, callback)
        }
    }

    private class CountingEmbeddingBackend(
        private val delegate: OnnxEmbeddingBackend,
        private val calls: AtomicInteger,
    ) : OnnxEmbeddingBackend by delegate {
        override fun embed(
            input: OnnxTokenInput,
            callback: OnnxEmbeddingCallback,
        ): OnnxOperation {
            calls.incrementAndGet()
            return delegate.embed(input, callback)
        }
    }

    private class WorkflowReport {
        var failure: String? = null
        private val metrics = linkedMapOf<String, JsonElement>()

        fun put(
            key: String,
            value: String,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: Number,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: Boolean,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: JsonElement,
        ) {
            metrics[key] = value
        }

        fun json(): JsonObject =
            buildJsonObject {
                put("schemaVersion", 1)
                put("status", if (failure == null) "passed" else "failed")
                put("metrics", JsonObject(metrics))
                failure?.let { put("failureClass", it) }
            }
    }
}
