package dev.ondevice.ai.retrieval

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MemoryVectorStoreTest {
    @Test
    fun createRequiresEmptyRevisionZeroAndNeverOverwritesAnExistingProfile() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            assertNull(store.load(id))
            val initial = initial()
            assertSame(initial, applied(store.create(initial)))
            assertSame(initial, store.load(id))
            val different = initial(profile = profile(dimensions = 1), generation = "different")
            assertEquals(initial.version, assertIs<IndexWriteResult.Conflict>(store.create(different)).currentVersion)
            assertSame(initial.profile, store.load(id)!!.profile)
            assertFailsWith<IllegalArgumentException> { store.create(initial.copy(version = version.copy(revision = 1))) }
            assertFailsWith<IllegalArgumentException> { store.create(initial.copy(documentCount = 1, chunkCount = 1)) }
        }

    @Test
    fun atomicReplacementUpdatesCountsAndEveryCitationWithoutKeepingOldChunks() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val initial = applied(store.create(initial()))
            val first = indexed("document", "abcdefghij", initial.profile)
            val inserted = applied(store.replace(id, initial.version, first))
            assertEquals(1L, inserted.version.revision)
            assertEquals(1, inserted.documentCount)
            assertEquals(first.chunks.size, inserted.chunkCount)
            assertSame(first, assertIs<DocumentReadResult.Found>(store.loadDocument(id, inserted.version, first.id)).document)
            val replacement = indexed("document", "z", initial.profile, revision = "revision-2")
            val replaced = applied(store.replace(id, inserted.version, replacement))
            assertEquals(1, replaced.documentCount)
            assertEquals(1, replaced.chunkCount)
            assertEquals(2L, replaced.version.revision)
            assertEquals(first.chunks.size, inserted.chunkCount)
            val matches = found(store.search(id, replaced.version, vector(), 10)).matches
            assertEquals(
                listOf(
                    replacement.chunks
                        .single()
                        .source.id,
                ),
                matches.map { it.chunk.id },
            )
            assertEquals("revision-2", matches.single().documentRevision)
            assertEquals(replacement.sourceDigest, matches.single().sourceDigest)
            assertEquals("z", matches.single().chunk.text)
        }

    @Test
    fun staleVersionsConflictForAllReadsMutationsAndSearchWithoutChangingWinner() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val initial = applied(store.create(initial()))
            val document = indexed("document", "abcdefgh", initial.profile)
            val current = applied(store.replace(id, initial.version, document))
            assertEquals(
                current.version,
                assertIs<IndexWriteResult.Conflict>(
                    store.replace(id, initial.version, indexed("other", "x", initial.profile)),
                ).currentVersion,
            )
            assertEquals(
                current.version,
                assertIs<IndexWriteResult.Conflict>(store.removeDocument(id, initial.version, document.id)).currentVersion,
            )
            assertEquals(current.version, assertIs<IndexDeleteResult.Conflict>(store.delete(id, initial.version)).currentVersion)
            assertEquals(
                current.version,
                assertIs<DocumentReadResult.Conflict>(store.loadDocument(id, initial.version, document.id)).currentVersion,
            )
            assertEquals(
                current.version,
                assertIs<VectorSearchResult.Conflict>(store.search(id, initial.version, vector(), 1)).currentVersion,
            )
            assertSame(current, store.load(id))
            assertSame(document, assertIs<DocumentReadResult.Found>(store.loadDocument(id, current.version, document.id)).document)
        }

    @Test
    fun absentDocumentRemovalStillIncrementsOnceAndExistingRemovalUpdatesCounts() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val initial = applied(store.create(initial()))
            assertNull(assertIs<DocumentReadResult.Found>(store.loadDocument(id, initial.version, DocumentId("missing"))).document)
            val absent = applied(store.removeDocument(id, initial.version, DocumentId("missing")))
            assertEquals(1L, absent.version.revision)
            assertEquals(0, absent.documentCount)
            assertEquals(0, absent.chunkCount)
            val document = indexed("document", "abcdef", initial.profile)
            val added = applied(store.replace(id, absent.version, document))
            val removed = applied(store.removeDocument(id, added.version, document.id))
            assertEquals(added.version.revision + 1, removed.version.revision)
            assertEquals(0, removed.documentCount)
            assertEquals(0, removed.chunkCount)
            assertNull(assertIs<DocumentReadResult.Found>(store.loadDocument(id, removed.version, document.id)).document)
            assertTrue(found(store.search(id, removed.version, vector(), 10)).matches.isEmpty())
        }

    @Test
    fun deletionAndFreshGenerationCannotResurrectOldVectorsThroughStaleWrites() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            assertEquals(IndexDeleteResult.Conflict(null), store.delete(id, version))
            assertEquals(IndexWriteResult.Conflict(null), store.removeDocument(id, version, DocumentId("missing")))
            val created = applied(store.create(initial()))
            val document = indexed("document", "source", created.profile)
            val old = applied(store.replace(id, created.version, document))
            assertEquals(IndexDeleteResult.Deleted, store.delete(id, old.version))
            assertNull(store.load(id))
            val fresh = applied(store.create(initial(generation = "fresh")))
            assertEquals(fresh.version, assertIs<IndexWriteResult.Conflict>(store.replace(id, old.version, document)).currentVersion)
            assertEquals(fresh.version, assertIs<IndexDeleteResult.Conflict>(store.delete(id, old.version)).currentVersion)
            assertNull(assertIs<DocumentReadResult.Found>(store.loadDocument(id, fresh.version, document.id)).document)
            assertTrue(found(store.search(id, fresh.version, vector(), 10)).matches.isEmpty())
        }

    @Test
    fun missingIndexesReturnExplicitConflictsRatherThanEmptySuccess() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val document = indexed("document", "source", profile())
            assertEquals(IndexWriteResult.Conflict(null), store.replace(id, version, document))
            assertEquals(DocumentReadResult.Conflict(null), store.loadDocument(id, version, document.id))
            assertEquals(VectorSearchResult.Conflict(null), store.search(id, version, vector(), 1))
        }

    @Test
    fun invalidCanonicalReplacementLeavesThePriorRecordIntact() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val initial = applied(store.create(initial()))
            val original = indexed("document", "private source", initial.profile)
            val current = applied(store.replace(id, initial.version, original))
            val wrongDigest = IndexedDocument(original.id, "next", "0".repeat(64), original.sourceCharacters, original.chunks)
            val wrongDimension =
                IndexedDocument(
                    original.id,
                    "next",
                    original.sourceDigest,
                    original.sourceCharacters,
                    original.chunks.map { EmbeddedChunk(it.source, EmbeddingVector(floatArrayOf(1f))) },
                )
            for (invalid in listOf(wrongDigest, wrongDimension)) {
                val failure = assertFailsWith<IllegalArgumentException> { store.replace(id, current.version, invalid) }
                assertFalse(failure.message.orEmpty().contains("private source"))
                assertSame(current, store.load(id))
                assertSame(original, assertIs<DocumentReadResult.Found>(store.loadDocument(id, current.version, original.id)).document)
            }
        }

    @Test
    fun exactSearchRanksGloballyAndReturnsCoherentSourceCitations() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val profile = profile(chunking = ChunkingProfile(1, 0))
            var current = applied(store.create(initial(profile)))
            val first = indexed("first", "abc", profile) { index -> listOf(vector(1f, 0f), vector(0f, 1f), vector(-1f, 0f))[index] }
            current = applied(store.replace(id, current.version, first))
            val second = indexed("second", "d", profile, revision = "specific-revision") { vector(1f, 1f) }
            current = applied(store.replace(id, current.version, second))
            val result = found(store.search(id, current.version, vector(1f, 0f), 2))
            assertEquals(current.version, result.version)
            assertEquals(id, result.index)
            assertEquals(listOf(first.id, second.id), result.matches.map { it.documentId })
            assertEquals(listOf(first.chunks[0].source.id, second.chunks[0].source.id), result.matches.map { it.chunk.id })
            assertEquals("specific-revision", result.matches[1].documentRevision)
            assertEquals(second.sourceDigest, result.matches[1].sourceDigest)
            val all = found(store.search(id, current.version, vector(1f, 0f), 10)).matches
            assertEquals(-1.0, all.last().score)
            assertEquals(3, found(store.search(id, current.version, vector(1f, 0f), 10, 0.0)).matches.size)
        }

    @Test
    fun tiedSearchResultsUseStableChunkIdentityAcrossDocuments() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            var current = applied(store.create(initial()))
            val documents = listOf("z", "a", "m").map { indexed(it, "same", current.profile) }
            for (document in documents) current = applied(store.replace(id, current.version, document))
            val expected =
                documents
                    .flatMap { it.chunks }
                    .map { it.source.id }
                    .sorted()
                    .take(2)
            assertEquals(expected, found(store.search(id, current.version, vector(), 2)).matches.map { it.chunk.id })
        }

    @Test
    fun searchValidatesDimensionsAndConfigurationEvenForEmptyIndexes() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val current = applied(store.create(initial()))
            assertFailsWith<IllegalArgumentException> { store.search(id, current.version, EmbeddingVector(floatArrayOf(1f)), 1) }
            for (limit in listOf(0, 51)) assertFailsWith<IllegalArgumentException> { store.search(id, current.version, vector(), limit) }
            for (minimum in listOf(Double.NaN, Double.POSITIVE_INFINITY, -2.0, 2.0)) {
                assertFailsWith<IllegalArgumentException> { store.search(id, current.version, vector(), 1, minimum) }
            }
            assertTrue(found(store.search(id, current.version, vector(), 1)).matches.isEmpty())
        }

    @Test
    fun cancelledOperationsDoNotMutateOrReturnSearchResults() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemoryVectorStore(dispatcher)
            val current = applied(store.create(initial()))
            val document = indexed("document", "source", current.profile)
            var write: IndexWriteResult? = null
            val cancelledWrite =
                launch(dispatcher) {
                    currentCoroutineContext().cancel()
                    write = store.replace(id, current.version, document)
                }
            runCurrent()
            cancelledWrite.join()
            assertTrue(cancelledWrite.isCancelled)
            assertNull(write)
            assertSame(current, store.load(id))
            var search: VectorSearchResult? = null
            val cancelledSearch =
                launch(dispatcher) {
                    currentCoroutineContext().cancel()
                    search = store.search(id, current.version, vector(), 1)
                }
            runCurrent()
            cancelledSearch.join()
            assertTrue(cancelledSearch.isCancelled)
            assertNull(search)
        }

    @Test
    fun concurrentSearchAndReplacementNeverMixSnapshotRevisions() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val initial = applied(store.create(initial()))
            val original = indexed("document", "abcdefgh", initial.profile)
            val before = applied(store.replace(id, initial.version, original))
            val replacement = indexed("document", "z", initial.profile, revision = "next")
            val searching = async { store.search(id, before.version, vector(), 10) }
            val replacing = async { store.replace(id, before.version, replacement) }
            val search = searching.await()
            val after = applied(replacing.await())
            when (search) {
                is VectorSearchResult.Found -> {
                    assertEquals(before.version, search.result.version)
                    assertEquals(
                        original.chunks.map { it.source.id }.sorted(),
                        search.result.matches
                            .map { it.chunk.id }
                            .sorted(),
                    )
                    assertTrue(search.result.matches.all { it.documentRevision == original.revision })
                }
                is VectorSearchResult.Conflict -> assertEquals(after.version, search.currentVersion)
            }
            val latest = found(store.search(id, after.version, vector(), 10))
            assertEquals(
                listOf(
                    replacement.chunks
                        .single()
                        .source.id,
                ),
                latest.matches.map { it.chunk.id },
            )
            assertEquals(after.version, latest.version)
        }

    @Test
    fun documentCapacityIsAtomicAndRemovalReleasesAdmission() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val profile = profile(dimensions = 1, chunking = ChunkingProfile(1, 0))
            var current = applied(store.create(initial(profile)))
            for (index in 0 until 1_024) current = applied(store.replace(id, current.version, indexed("doc-$index", "x", profile)))
            assertEquals(1_024, current.documentCount)
            val extra = indexed("extra", "private source", profile)
            val error = assertFailsWith<VectorStorageException> { store.replace(id, current.version, extra) }
            assertSafeLimit(error)
            assertSame(current, store.load(id))
            current = applied(store.removeDocument(id, current.version, DocumentId("doc-0")))
            current = applied(store.replace(id, current.version, extra))
            assertEquals(1_024, current.documentCount)
        }

    @Test
    fun chunkCapacityRejectsTheFirstExtraChunkWithoutChangingVersion() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val profile = profile(dimensions = 1, chunking = ChunkingProfile(1, 0))
            var current = applied(store.create(initial(profile)))
            for (index in 0 until 4) {
                current =
                    applied(store.replace(id, current.version, indexed("full-$index", "x".repeat(2_048), profile)))
            }
            current = applied(store.replace(id, current.version, indexed("tail", "x".repeat(1_808), profile)))
            assertEquals(10_000, current.chunkCount)
            assertSafeLimit(assertFailsWith { store.replace(id, current.version, indexed("extra", "x", profile)) })
            assertSame(current, store.load(id))
        }

    @Test
    fun logicalFloatPayloadLimitIsExactAndReplacementReleasesOldBytes() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val profile = profile(dimensions = 4_096, chunking = ChunkingProfile(1, 0))
            val shared = EmbeddingVector(FloatArray(4_096) { if (it == 0) 1f else 0f })
            var current = applied(store.create(initial(profile)))
            for (name in listOf("first", "second")) {
                current = applied(store.replace(id, current.version, indexed(name, "x".repeat(2_048), profile) { shared }))
            }
            assertEquals(4_096, current.chunkCount)
            val extra = indexed("extra", "x", profile) { shared }
            assertSafeLimit(assertFailsWith { store.replace(id, current.version, extra) })
            assertSame(current, store.load(id))
            current = applied(store.replace(id, current.version, indexed("first", "x", profile, revision = "smaller") { shared }))
            current = applied(store.replace(id, current.version, extra))
            assertEquals(3, current.documentCount)
            assertEquals(2_050, current.chunkCount)
        }

    @Test
    fun duplicatedCharacterCapacityIsExactAndIndependentOfSourceOrVectorCount() =
        runTest {
            val store = MemoryVectorStore(StandardTestDispatcher(testScheduler))
            val profile = profile(dimensions = 1, chunking = ChunkingProfile(8_192, 6_160))
            val text = "x".repeat(8_192 + 511 * 2_032)
            var current = applied(store.create(initial(profile)))
            for (index in 0 until 4) current = applied(store.replace(id, current.version, indexed("full-$index", text, profile)))
            assertEquals(2_048, current.chunkCount)
            assertEquals(4, current.documentCount)
            assertSafeLimit(assertFailsWith { store.replace(id, current.version, indexed("extra", "x", profile)) })
            assertSame(current, store.load(id))
        }

    private fun indexed(
        name: String,
        text: String,
        profile: IndexProfile,
        revision: String = "revision",
        vector: (Int) -> EmbeddingVector = { EmbeddingVector(FloatArray(profile.embedding.dimensions) { if (it == 0) 1f else 0f }) },
    ): IndexedDocument {
        val source = SourceDocument(DocumentId(name), revision, text)
        val chunks = CharacterTextChunker(profile.chunking).chunk(source).mapIndexed { index, chunk -> EmbeddedChunk(chunk, vector(index)) }
        return IndexedDocument(source.id, source.revision, source.digest, text.length, chunks)
    }

    private fun initial(
        profile: IndexProfile = profile(),
        generation: String = "generation",
    ): IndexSnapshot = IndexSnapshot(id, IndexVersion(generation, 0), profile)

    private fun profile(
        dimensions: Int = 2,
        chunking: ChunkingProfile = ChunkingProfile(4, 1),
    ): IndexProfile =
        IndexProfile(
            EmbeddingProfile("model", "model-revision", dimensions, "preprocess-v1", "document-v1", "query-v1"),
            chunking,
        )

    private fun vector(vararg components: Float = floatArrayOf(1f, 0f)): EmbeddingVector = EmbeddingVector(components)

    private fun applied(result: IndexWriteResult): IndexSnapshot = assertIs<IndexWriteResult.Applied>(result).snapshot

    private fun found(result: VectorSearchResult): RetrievalMatches = assertIs<VectorSearchResult.Found>(result).result

    private fun assertSafeLimit(error: VectorStorageException) {
        assertEquals(VectorStorageFailureReason.LIMIT_EXCEEDED, error.reason)
        assertEquals("Vector storage: LIMIT_EXCEEDED", error.message)
        assertNull(error.cause)
        assertFalse(error.toString().contains("private source"))
    }

    private val id = IndexId("index")
    private val version = IndexVersion("generation", 0)
}
