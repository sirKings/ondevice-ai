package dev.ondevice.ai.retrieval.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import dev.ondevice.ai.retrieval.CharacterTextChunker
import dev.ondevice.ai.retrieval.ChunkingProfile
import dev.ondevice.ai.retrieval.DocumentId
import dev.ondevice.ai.retrieval.DocumentReadResult
import dev.ondevice.ai.retrieval.EmbeddedChunk
import dev.ondevice.ai.retrieval.EmbeddingProfile
import dev.ondevice.ai.retrieval.EmbeddingVector
import dev.ondevice.ai.retrieval.IndexDeleteResult
import dev.ondevice.ai.retrieval.IndexId
import dev.ondevice.ai.retrieval.IndexProfile
import dev.ondevice.ai.retrieval.IndexSnapshot
import dev.ondevice.ai.retrieval.IndexVersion
import dev.ondevice.ai.retrieval.IndexWriteResult
import dev.ondevice.ai.retrieval.IndexedDocument
import dev.ondevice.ai.retrieval.SourceDocument
import dev.ondevice.ai.retrieval.VectorSearchResult
import dev.ondevice.ai.retrieval.VectorStorageException
import dev.ondevice.ai.retrieval.VectorStorageFailureReason
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class NativeVectorStoreTest {
    @Test
    fun nativeFileReopensWithProfileSourceAndExactFloat32Bits() =
        runTest {
            withFile { directory, stores ->
                val first = open(directory, stores)
                val initial = initial()
                first.create(initial)
                val doc = document("native 😀 café", vector = EmbeddingVector(floatArrayOf(-0.0f, Float.MIN_VALUE)))
                val saved = assertIs<IndexWriteResult.Applied>(first.replace(initial.id, initial.version, doc)).snapshot
                first.close()
                assertTrue(NSFileManager.defaultManager.fileExistsAtPath("$directory/retrieval.db"))
                val reopened = open(directory, stores)
                assertEquals(saved, reopened.load(initial.id))
                val loaded = assertIs<DocumentReadResult.Found>(reopened.loadDocument(initial.id, saved.version, doc.id)).document!!
                assertEquals(doc.sourceDigest, loaded.sourceDigest)
                assertEquals(
                    doc.chunks
                        .single()
                        .source.text,
                    loaded.chunks
                        .single()
                        .source.text,
                )
                assertEquals(
                    (-0.0f).toRawBits(),
                    loaded.chunks
                        .single()
                        .vector[0]
                        .toRawBits(),
                )
                assertEquals(
                    Float.MIN_VALUE.toRawBits(),
                    loaded.chunks
                        .single()
                        .vector[1]
                        .toRawBits(),
                )
                val matches =
                    assertIs<VectorSearchResult.Found>(
                        reopened.search(initial.id, saved.version, EmbeddingVector(floatArrayOf(0f, 1f)), 1),
                    ).result
                assertEquals(doc.revision, matches.matches.single().documentRevision)
                assertEquals(1.0, matches.matches.single().score)
            }
        }

    @Test
    fun nativeSearchHandlesMoreThanOneChunkBatch() =
        runTest {
            withFile { directory, stores ->
                val tiny = profile.copy(chunking = ChunkingProfile(1, 0))
                val store = open(directory, stores)
                val initial = initial(tiny)
                store.create(initial)
                val source = SourceDocument(DocumentId("paged"), "v1", "x".repeat(300))
                val chunks =
                    CharacterTextChunker(tiny.chunking).chunk(source).map {
                        EmbeddedChunk(it, EmbeddingVector(if (it.ordinal == 299) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)))
                    }
                val document = IndexedDocument(source.id, source.revision, source.digest, source.text.length, chunks)
                val saved = assertIs<IndexWriteResult.Applied>(store.replace(initial.id, initial.version, document)).snapshot
                val matches =
                    assertIs<VectorSearchResult.Found>(
                        store.search(initial.id, saved.version, EmbeddingVector(floatArrayOf(1f, 0f)), 2),
                    ).result.matches
                assertEquals(299, matches.first().chunk.ordinal)
            }
        }

    @Test
    fun nativeStoresRejectStaleIndexGenerationAndRevision() =
        runTest {
            withFile { directory, stores ->
                val one = open(directory, stores)
                val two = open(directory, stores)
                val initial = initial()
                one.create(initial)
                val saved = assertIs<IndexWriteResult.Applied>(one.replace(initial.id, initial.version, document())).snapshot
                assertEquals(IndexWriteResult.Conflict(saved.version), two.removeDocument(initial.id, initial.version, DocumentId("doc")))
                assertIs<IndexDeleteResult.Deleted>(two.delete(initial.id, saved.version))
                val recreated = IndexSnapshot(initial.id, IndexVersion("new-generation", 0), profile)
                one.create(recreated)
                assertEquals(IndexWriteResult.Conflict(recreated.version), two.replace(initial.id, initial.version, document()))
                assertEquals(IndexDeleteResult.Conflict(recreated.version), two.delete(initial.id, saved.version))
            }
        }

    @Test
    fun nativeReadRejectsMalformedUtf8FractionalMetadataAndNonFiniteVectors() =
        runTest {
            for (sql in listOf(
                "UPDATE rag_index SET revision = 0",
                "UPDATE rag_index SET model_revision = CAST(X'FF' AS TEXT)",
                "UPDATE rag_index SET dimensions = 1.5",
                "UPDATE rag_chunk SET text = CAST(X'EDA080' AS TEXT)",
                "UPDATE rag_chunk SET text_characters = 0.5",
                "UPDATE rag_chunk SET vector = X'0000C07F00000000'",
                "UPDATE rag_chunk SET vector = X'0000000000000000'",
            )) {
                withFile { directory, stores ->
                    val driver = driver(directory)
                    val store = SqlDelightVectorStore(driver, ownsDriver = true).also { stores += it }
                    val initial = initial()
                    store.create(initial)
                    val saved = assertIs<IndexWriteResult.Applied>(store.replace(initial.id, initial.version, document())).snapshot
                    driver.execute(null, sql, 0)
                    val failure =
                        assertFailsWith<VectorStorageException> {
                            store.search(
                                initial.id,
                                saved.version,
                                EmbeddingVector(floatArrayOf(1f, 0f)),
                                1,
                            )
                        }
                    assertEquals(VectorStorageFailureReason.CORRUPT, failure.reason)
                    assertNull(failure.cause)
                }
            }
        }

    @Test
    fun nativeSqlFailureRestoresOldDocumentAndClassifiesSafely() =
        runTest {
            withFile { directory, stores ->
                val driver = driver(directory)
                val store = SqlDelightVectorStore(driver, ownsDriver = true).also { stores += it }
                val initial = initial()
                store.create(initial)
                val old = document("old source")
                val saved = assertIs<IndexWriteResult.Applied>(store.replace(initial.id, initial.version, old)).snapshot
                val trigger =
                    "CREATE TRIGGER fail_chunk BEFORE INSERT ON rag_chunk " +
                        "BEGIN SELECT RAISE(ABORT, 'synthetic-vector-fault'); END"
                driver.execute(null, trigger, 0)
                val failure = assertFailsWith<VectorStorageException> { store.replace(initial.id, saved.version, document("replacement")) }
                assertEquals(VectorStorageFailureReason.IO, failure.reason)
                assertNull(failure.cause)
                assertEquals(saved, store.load(initial.id))
                assertEquals(
                    old.sourceDigest,
                    assertIs<DocumentReadResult.Found>(store.loadDocument(initial.id, saved.version, old.id)).document!!.sourceDigest,
                )
            }
        }

    @Test
    fun nativeCancellationRollsBackInsertedChunksBeforeCommit() =
        runTest {
            withFile { directory, stores ->
                val driver = driver(directory)
                val owner = SqlDelightVectorStore(driver, ownsDriver = true).also { stores += it }
                val initial = initial()
                owner.create(initial)
                val cancelled = Job()
                val intercepted =
                    object : SqlDriver by driver {
                        override fun execute(
                            identifier: Int?,
                            sql: String,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<Long> {
                            val result = driver.execute(identifier, sql, parameters, binders)
                            if (sql.contains("INSERT INTO rag_chunk")) cancelled.cancel()
                            return result
                        }
                    }
                val store = SqlDelightVectorStore(intercepted).also { stores += it }
                assertFailsWith<CancellationException> { withContext(cancelled) { store.replace(initial.id, initial.version, document()) } }
                assertEquals(initial, owner.load(initial.id))
            }
        }

    private fun initial(profile: IndexProfile = this.profile): IndexSnapshot =
        IndexSnapshot(IndexId("native"), IndexVersion("generation-😀", 0), profile)

    private fun document(
        text: String = "source",
        vector: EmbeddingVector = EmbeddingVector(floatArrayOf(1f, 0f)),
    ): IndexedDocument {
        val source = SourceDocument(DocumentId("doc"), "source-revision", text)
        return IndexedDocument(
            source.id,
            source.revision,
            source.digest,
            text.length,
            CharacterTextChunker(
                profile.chunking,
            ).chunk(source).map {
                EmbeddedChunk(it, vector)
            },
        )
    }

    private fun open(
        directory: String,
        stores: MutableList<SqlDelightVectorStore>,
    ): SqlDelightVectorStore = SqlDelightVectorStore(driver(directory), ownsDriver = true).also { stores += it }

    private fun driver(directory: String): NativeSqliteDriver =
        NativeSqliteDriver(SqlDelightVectorStore.schema, "retrieval.db", onConfiguration = {
            it.copy(extendedConfig = it.extendedConfig.copy(basePath = directory))
        })

    private suspend fun withFile(block: suspend (String, MutableList<SqlDelightVectorStore>) -> Unit) {
        val directory = NSTemporaryDirectory() + "ondevice-retrieval-" + NSUUID().UUIDString
        assertTrue(NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null))
        val stores = mutableListOf<SqlDelightVectorStore>()
        try {
            block(directory, stores)
        } finally {
            stores.forEach { it.close() }
            NSFileManager.defaultManager.removeItemAtPath(directory, null)
        }
    }

    private val profile =
        IndexProfile(EmbeddingProfile("native-model😀", "model-v1", 2, "pre-v1", "document-v1", "query-v1"), ChunkingProfile(16, 2))
}
