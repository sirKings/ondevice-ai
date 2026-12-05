package dev.ondevice.ai.retrieval

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OfflineRetrieverTest {
    @Test
    fun indexesInBoundedDocumentBatchesAndQueriesWithDistinctPurpose() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val store = MemoryVectorStore(dispatcher)
            val retriever = OfflineRetriever(id, store, provider, ChunkingProfile(4, 1), dispatcher)
            assertIs<RetrievalResult.Success<IndexSnapshot>>(retriever.create())
            val indexed = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(source)).value
            assertEquals(3, indexed.chunkCount)
            assertEquals(3, indexed.embeddedChunkCount)
            assertEquals(listOf(2, 1), provider.requests.map { it.texts.size })
            assertTrue(provider.requests.all { it.purpose == EmbeddingPurpose.DOCUMENT })
            val result = assertIs<RetrievalResult.Success<RetrievalMatches>>(retriever.retrieve("query", limit = 2)).value
            assertEquals(2, result.matches.size)
            assertEquals(EmbeddingPurpose.QUERY, provider.requests.last().purpose)
            assertEquals(listOf("query"), provider.requests.last().texts)
            assertEquals(indexed.snapshot.version, result.version)
            assertTrue(result.matches.all { it.documentRevision == source.revision && it.sourceDigest == source.digest })
            for (match in result.matches) {
                assertEquals(
                    source.text.substring(match.chunk.startOffset, match.chunk.endOffset),
                    match.chunk.text,
                )
            }
        }

    @Test
    fun unchangedSourceAvoidsProbesAndRevisionOnlyChangeReusesVectors() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            retriever.create()
            retriever.index(source)
            val count = provider.requests.size
            val probes = provider.statusCalls
            val unchanged = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(source)).value
            assertTrue(unchanged.unchanged)
            val revised = SourceDocument(source.id, "new-revision", source.text)
            val changed = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(revised)).value
            assertFalse(changed.unchanged)
            assertEquals(0, changed.embeddedChunkCount)
            assertEquals(unchanged.snapshot.version.revision + 1, changed.snapshot.version.revision)
            assertEquals(count, provider.requests.size)
            assertEquals(probes, provider.statusCalls)
            val match = assertIs<RetrievalResult.Success<RetrievalMatches>>(retriever.retrieve("query")).value.matches.single()
            assertEquals("new-revision", match.documentRevision)
        }

    @Test
    fun contentHashDetectsChangesEvenWhenApplicationReusesARevision() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            retriever.create()
            retriever.index(source)
            val replacement = SourceDocument(source.id, source.revision, "entirely different source")
            val report = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(replacement)).value
            assertEquals(1, report.embeddedChunkCount)
            val match = assertIs<RetrievalResult.Success<RetrievalMatches>>(retriever.retrieve("query")).value.matches.single()
            assertEquals(replacement.digest, match.sourceDigest)
            assertEquals(replacement.text, match.chunk.text)
        }

    @Test
    fun failedLaterEmbeddingBatchRetainsTheEntireOldSearchableDocument() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val store = MemoryVectorStore(dispatcher)
            val retriever = OfflineRetriever(id, store, provider, ChunkingProfile(4, 1), dispatcher)
            retriever.create()
            retriever.index(SourceDocument(source.id, "old", "old"))
            val before = store.load(id)!!
            var batches = 0
            provider.generator = { request ->
                if (++batches == 2) throw ProviderException(ProviderFailure(provider.descriptor.id, FailureReason.UNAVAILABLE))
                request.texts.map { vector() }
            }
            val result = assertIs<RetrievalResult.Failure>(retriever.index(source))
            assertEquals(FailureReason.UNAVAILABLE, assertIs<RetrievalFailure.Embedding>(result.error).failure.reason)
            assertEquals(before, store.load(id))
            val document = assertIs<DocumentReadResult.Found>(store.loadDocument(id, before.version, source.id)).document!!
            assertEquals("old", document.revision)
            assertEquals(
                "old",
                document.chunks
                    .single()
                    .source.text,
            )
        }

    @Test
    fun cancellationBetweenBatchesCannotPartiallyPublishAReplacement() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemoryVectorStore(dispatcher)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, store, provider, ChunkingProfile(4, 1), dispatcher)
            retriever.create()
            provider.generator = { if (provider.requests.size == 2) awaitCancellation() else it.texts.map { vector() } }
            var result: RetrievalResult<IndexingReport>? = null
            val job = launch { result = retriever.index(source) }
            runCurrent()
            assertEquals(2, provider.requests.size)
            job.cancelAndJoin()
            assertNull(result)
            assertEquals(0, store.load(id)!!.chunkCount)
        }

    @Test
    fun remoteEmbeddingIsRejectedBeforeAllProbesAndContentCalls() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings().apply { descriptor = descriptor.copy(location = ExecutionLocation.REMOTE) }
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            retriever.create()
            assertEquals(RetrievalFailure.LocalEmbeddingRequired, assertIs<RetrievalResult.Failure>(retriever.index(source)).error)
            assertEquals(
                RetrievalFailure.LocalEmbeddingRequired,
                assertIs<RetrievalResult.Failure>(retriever.retrieve("secret query")).error,
            )
            assertEquals(0, provider.statusCalls)
            assertTrue(provider.requests.isEmpty())
        }

    @Test
    fun emptySearchDoesNotRequireAnAvailableModel() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            retriever.create()
            assertTrue(assertIs<RetrievalResult.Success<RetrievalMatches>>(retriever.retrieve("query")).value.matches.isEmpty())
            assertEquals(0, provider.statusCalls)
            assertTrue(provider.requests.isEmpty())
        }

    @Test
    fun availabilityAndInputCapacityFailuresDoNotCallEmbedding() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            retriever.create()
            provider.statusValue = EmbeddingStatus(ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY), 2, 8_192)
            assertEquals(
                RetrievalFailure.Unavailable(UnavailableReason.MODEL_NOT_READY),
                assertIs<RetrievalResult.Failure>(retriever.index(source)).error,
            )
            provider.statusValue = EmbeddingStatus(ProviderAvailability.Available, 2, 2)
            assertEquals(RetrievalFailure.InputLimit, assertIs<RetrievalResult.Failure>(retriever.index(source)).error)
            assertTrue(provider.requests.isEmpty())
        }

    @Test
    fun malformedBatchShapeWrongDimensionsAndMisattributedErrorsAreProtocolFailures() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            retriever.create()
            for (generator in listOf<suspend (EmbeddingRequest) -> List<EmbeddingVector>>(
                { emptyList() },
                { listOf(vector(), vector()) },
                { listOf(EmbeddingVector(floatArrayOf(1f))) },
                { throw ProviderException(ProviderFailure(ProviderId("unregistered"), FailureReason.UNAVAILABLE)) },
            )) {
                provider.generator = generator
                val failure = assertIs<RetrievalFailure.Embedding>(assertIs<RetrievalResult.Failure>(retriever.index(source)).error)
                assertEquals(FailureReason.PROTOCOL_VIOLATION, failure.failure.reason)
            }
            assertEquals(0, assertIs<RetrievalResult.Success<IndexSnapshot>>(retriever.snapshot()).value.chunkCount)
        }

    @Test
    fun changedProviderMetadataIsDetectedBeforeAnyNewContentCall() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            retriever.create()
            provider.profile = profile.copy(modelRevision = "other")
            val failure = assertIs<RetrievalFailure.Embedding>(assertIs<RetrievalResult.Failure>(retriever.index(source)).error)
            assertEquals(FailureReason.PROTOCOL_VIOLATION, failure.failure.reason)
            assertEquals(0, provider.statusCalls)
            assertTrue(provider.requests.isEmpty())
        }

    @Test
    fun incompatibleProfilesNeverMixOldVectorsAndNewQueries() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemoryVectorStore(dispatcher)
            val one = OfflineRetriever(id, store, TestEmbeddings(), processingDispatcher = dispatcher)
            one.create()
            one.index(source)
            val provider = TestEmbeddings().apply { profile = profile.copy(queryFormatVersion = "new-query") }
            val two = OfflineRetriever(id, store, provider, processingDispatcher = dispatcher)
            assertEquals(RetrievalFailure.IncompatibleProfile, assertIs<RetrievalResult.Failure>(two.resume()).error)
            assertEquals(RetrievalFailure.IncompatibleProfile, assertIs<RetrievalResult.Failure>(two.retrieve("query")).error)
            assertEquals(0, provider.statusCalls)
            assertTrue(provider.requests.isEmpty())
        }

    @Test
    fun concurrentHandlesReturnConflictInsteadOfOverwritingOrReembedding() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemoryVectorStore(dispatcher)
            val gate = CompletableDeferred<Unit>()
            val slow =
                TestEmbeddings().apply {
                    generator = {
                        gate.await()
                        it.texts.map { vector() }
                    }
                }
            val first = OfflineRetriever(id, store, slow, processingDispatcher = dispatcher)
            val second = OfflineRetriever(id, store, TestEmbeddings(), processingDispatcher = dispatcher)
            first.create()
            val pending = async { first.index(source) }
            runCurrent()
            val winner =
                assertIs<RetrievalResult.Success<IndexingReport>>(
                    second.index(SourceDocument(DocumentId("another"), "v1", "winner")),
                ).value
            gate.complete(Unit)
            assertEquals(RetrievalFailure.Conflict(winner.snapshot.version), assertIs<RetrievalResult.Failure>(pending.await()).error)
            assertEquals(1, slow.requests.size)
            assertEquals(1, store.load(id)!!.documentCount)
        }

    @Test
    fun deletionRecreationRequiresExplicitRebindingBeforeSearchingOrIndexing() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemoryVectorStore(dispatcher)
            var generation = 0
            val first =
                OfflineRetriever(
                    id,
                    store,
                    TestEmbeddings(),
                    processingDispatcher = dispatcher,
                    generationIdGenerator = { "generation-${++generation}" },
                )
            val second =
                OfflineRetriever(id, store, TestEmbeddings(), processingDispatcher = dispatcher, generationIdGenerator = { "second" })
            first.create()
            assertEquals(RetrievalFailure.AlreadyExists, assertIs<RetrievalResult.Failure>(second.create()).error)
            second.resume()
            first.delete()
            val recreated = assertIs<RetrievalResult.Success<IndexSnapshot>>(first.create()).value
            assertEquals(RetrievalFailure.Conflict(recreated.version), assertIs<RetrievalResult.Failure>(second.snapshot()).error)
            assertIs<RetrievalResult.Success<IndexSnapshot>>(second.resume())
            assertIs<RetrievalResult.Success<IndexSnapshot>>(second.snapshot())
        }

    @Test
    fun storageFailuresAreSafeAndUnexpectedProviderDefectsPropagateByIdentity() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backing = MemoryVectorStore(dispatcher)
            val failing =
                object : VectorStore by backing {
                    override suspend fun load(id: IndexId): IndexSnapshot? = throw VectorStorageException(VectorStorageFailureReason.IO)
                }
            val provider = TestEmbeddings()
            val broken = OfflineRetriever(id, failing, provider, processingDispatcher = dispatcher)
            assertEquals(
                RetrievalFailure.Storage(VectorStorageFailureReason.IO),
                assertIs<RetrievalResult.Failure>(broken.snapshot()).error,
            )
            val good = OfflineRetriever(id, backing, provider, processingDispatcher = dispatcher)
            good.create()
            val defect = RetrievalDefect(Any())
            provider.generator = { throw defect }
            assertSame(defect, assertFailsWith<RetrievalDefect> { good.index(source) })
            assertEquals(0, backing.load(id)!!.chunkCount)
        }

    @Test
    fun synchronousProviderCancellationCannotAdvanceToStoreReplacement() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemoryVectorStore(dispatcher)
            val provider =
                TestEmbeddings().apply {
                    generator = {
                        currentCoroutineContext().cancel()
                        it.texts.map { vector() }
                    }
                }
            val retriever = OfflineRetriever(id, store, provider, processingDispatcher = dispatcher)
            retriever.create()
            var result: RetrievalResult<IndexingReport>? = null
            val job = launch(dispatcher) { result = retriever.index(source) }
            runCurrent()
            job.join()
            assertTrue(job.isCancelled)
            assertNull(result)
            assertEquals(0, store.load(id)!!.chunkCount)
        }

    @Test
    fun cancellationRacingACommittedDocumentCanBeRetriedWithoutReembedding() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backing = MemoryVectorStore(dispatcher)
            val store =
                object : VectorStore by backing {
                    override suspend fun replace(
                        id: IndexId,
                        expected: IndexVersion,
                        document: IndexedDocument,
                    ): IndexWriteResult {
                        val result = backing.replace(id, expected, document)
                        currentCoroutineContext().cancel()
                        return result
                    }
                }
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, store, provider, processingDispatcher = dispatcher)
            retriever.create()
            var result: RetrievalResult<IndexingReport>? = null
            val job = launch(dispatcher) { result = retriever.index(source) }
            runCurrent()
            job.join()
            assertTrue(job.isCancelled)
            assertNull(result)
            assertEquals(1, backing.load(id)!!.documentCount)
            val retried = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(source)).value
            assertTrue(retried.unchanged)
            assertEquals(1, provider.requests.size)
        }

    @Test
    fun indexMutationDuringQueryEmbeddingReturnsConflictWithoutMixedResults() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemoryVectorStore(dispatcher)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, store, provider, processingDispatcher = dispatcher)
            val other = OfflineRetriever(id, store, TestEmbeddings(), processingDispatcher = dispatcher)
            retriever.create()
            retriever.index(source)
            val gate = CompletableDeferred<Unit>()
            provider.generator = {
                gate.await()
                it.texts.map { vector() }
            }
            val pending = async { retriever.retrieve("query") }
            runCurrent()
            val removed = assertIs<RetrievalResult.Success<IndexSnapshot>>(other.remove(source.id)).value
            gate.complete(Unit)
            assertEquals(RetrievalFailure.Conflict(removed.version), assertIs<RetrievalResult.Failure>(pending.await()).error)
        }

    @Test
    fun chunkCapacityFailureIsTypedBeforeAllModelProbes() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = TestEmbeddings()
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, ChunkingProfile(1, 0), dispatcher)
            retriever.create()
            val tooMany = SourceDocument(source.id, "large", "a".repeat(2_049))
            assertEquals(RetrievalFailure.InputLimit, assertIs<RetrievalResult.Failure>(retriever.index(tooMany)).error)
            assertEquals(0, provider.statusCalls)
            assertTrue(provider.requests.isEmpty())
        }

    @Test
    fun workerDispatcherOwnsPreflightAndEmbeddingAndExplicitDeletionRemovesDerivedChunks() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider =
                TestEmbeddings().apply {
                    generator = {
                        assertSame(dispatcher, currentCoroutineContext()[ContinuationInterceptor])
                        it.texts.map { vector() }
                    }
                }
            val retriever = OfflineRetriever(id, MemoryVectorStore(dispatcher), provider, processingDispatcher = dispatcher)
            assertEquals(RetrievalFailure.NotFound, assertIs<RetrievalResult.Failure>(retriever.snapshot()).error)
            retriever.create()
            retriever.index(source)
            val removed = assertIs<RetrievalResult.Success<IndexSnapshot>>(retriever.remove(source.id)).value
            assertEquals(0, removed.documentCount)
            assertEquals(0, removed.chunkCount)
            assertIs<RetrievalResult.Success<Unit>>(retriever.delete())
            assertEquals(RetrievalFailure.NotFound, assertIs<RetrievalResult.Failure>(retriever.snapshot()).error)
        }

    private val id = IndexId("notes")
    private val source = SourceDocument(DocumentId("document"), "revision", "abcdefghij")
}

private val profile = EmbeddingProfile("model", "sha256-artifact", 2, "tokens-pooling-v1", "document-prefix-v1", "query-prefix-v1")

private fun vector(): EmbeddingVector = EmbeddingVector(floatArrayOf(1f, 0f))

private class RetrievalDefect(
    val marker: Any,
) : RuntimeException("application defect")

private class TestEmbeddings : EmbeddingProvider {
    override var descriptor = ProviderDescriptor(ProviderId("test-local"), ExecutionLocation.ON_DEVICE)
    override var profile = dev.ondevice.ai.retrieval.profile
    var statusCalls = 0
    var statusValue = EmbeddingStatus(ProviderAvailability.Available, 2, 8_192)
    val requests = mutableListOf<EmbeddingRequest>()
    var generator: suspend (EmbeddingRequest) -> List<EmbeddingVector> = { it.texts.map { vector() } }

    override suspend fun status(): EmbeddingStatus {
        statusCalls++
        return statusValue
    }

    override suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector> {
        requests += request
        return generator(request)
    }
}
