package dev.ondevice.ai.retrieval.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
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
import dev.ondevice.ai.retrieval.canonicalChunkId
import dev.ondevice.ai.retrieval.sourceTextDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDelightVectorStoreTest {
    @Test
    fun fileReopenPreservesProfileMetadataSourceAndFloat32Bits() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                val original = document("Unicode 😀 café", vectors = { EmbeddingVector(floatArrayOf(-0.0f, Float.MIN_VALUE)) })
                val saved = assertIs<IndexWriteResult.Applied>(opened.store.replace(initial.id, initial.version, original)).snapshot
                opened.close()
                val reopened = file.open().store
                assertEquals(saved, reopened.load(initial.id))
                val loaded = assertIs<DocumentReadResult.Found>(reopened.loadDocument(initial.id, saved.version, original.id)).document!!
                assertEquals(original.revision, loaded.revision)
                assertEquals(original.sourceDigest, loaded.sourceDigest)
                assertEquals(original.chunks.map { it.source.id }, loaded.chunks.map { it.source.id })
                assertEquals(original.chunks.map { it.source.text }, loaded.chunks.map { it.source.text })
                assertEquals(
                    (-0.0f).toRawBits(),
                    loaded.chunks
                        .first()
                        .vector[0]
                        .toRawBits(),
                )
                assertEquals(
                    Float.MIN_VALUE.toRawBits(),
                    loaded.chunks
                        .first()
                        .vector[1]
                        .toRawBits(),
                )
            }
        }

    @Test
    fun searchUsesSharedExactCosineIncludingNegativeScores() =
        runTest {
            withFile { file ->
                val store = file.open().store
                var snapshot = assertIs<IndexWriteResult.Applied>(store.create(initial())).snapshot
                snapshot =
                    assertIs<IndexWriteResult.Applied>(
                        store.replace(snapshot.id, snapshot.version, document("positive", "positive")),
                    ).snapshot
                snapshot =
                    assertIs<IndexWriteResult.Applied>(
                        store.replace(
                            snapshot.id,
                            snapshot.version,
                            document("negative", "negative", vectors = {
                                vector(-1f, 0f)
                            }),
                        ),
                    ).snapshot
                val results = assertIs<VectorSearchResult.Found>(store.search(snapshot.id, snapshot.version, vector(1f, 0f), 5)).result
                assertEquals(snapshot.version, results.version)
                assertEquals(listOf("positive", "negative"), results.matches.map { it.documentId.value })
                assertEquals(listOf(1.0, -1.0), results.matches.map { it.score })
                assertEquals(
                    1,
                    assertIs<VectorSearchResult.Found>(
                        store.search(snapshot.id, snapshot.version, vector(1f, 0f), 5, 0.0),
                    ).result.matches.size,
                )
            }
        }

    @Test
    fun searchReadsEveryKeysetPageBeforeSelectingTheBestChunk() =
        runTest {
            withFile { file ->
                val tiny = profile.copy(chunking = ChunkingProfile(1, 0))
                val store = file.open().store
                val initial = initial(profile = tiny)
                store.create(initial)
                val doc =
                    document("x".repeat(300), indexProfile = tiny, vectors = { ordinal ->
                        if (ordinal ==
                            299
                        ) {
                            vector(1f, 0f)
                        } else {
                            vector(0f, 1f)
                        }
                    })
                val snapshot = assertIs<IndexWriteResult.Applied>(store.replace(initial.id, initial.version, doc)).snapshot
                val matches =
                    assertIs<VectorSearchResult.Found>(
                        store.search(initial.id, snapshot.version, vector(1f, 0f), 3),
                    ).result.matches
                assertEquals(299, matches.first().chunk.ordinal)
                assertEquals(1.0, matches.first().score)
                assertEquals(matches.drop(1).map { it.chunk.id }.sorted(), matches.drop(1).map { it.chunk.id })
            }
        }

    @Test
    fun independentWritersCannotReplaceFromTheSameGlobalVersion() =
        runTest {
            withFile { file ->
                val one = file.open().store
                val two = file.open().store
                val initial = initial()
                one.create(initial)
                val results =
                    coroutineScope {
                        val first = async(Dispatchers.Default) { one.replace(initial.id, initial.version, document("first", "first")) }
                        val second = async(Dispatchers.Default) { two.replace(initial.id, initial.version, document("second", "second")) }
                        listOf(first.await(), second.await())
                    }
                val current = one.load(initial.id)!!
                assertEquals(1, results.filterIsInstance<IndexWriteResult.Applied>().size)
                assertEquals(IndexWriteResult.Conflict(current.version), results.filterIsInstance<IndexWriteResult.Conflict>().single())
                assertEquals(1, current.documentCount)
                assertEquals(1L, current.version.revision)
            }
        }

    @Test
    fun replacingDocumentIsAtomicAndRetainsOnlyItsLatestSourceRevision() =
        runTest {
            withFile { file ->
                val store = file.open().store
                val initial = initial()
                store.create(initial)
                val first =
                    assertIs<IndexWriteResult.Applied>(
                        store.replace(initial.id, initial.version, document("first source", revision = "one")),
                    ).snapshot
                val latest = document("replacement", revision = "two", vectors = { vector(0f, 1f) })
                val second = assertIs<IndexWriteResult.Applied>(store.replace(initial.id, first.version, latest)).snapshot
                assertEquals(1, second.documentCount)
                assertEquals(latest.chunks.size, second.chunkCount)
                assertEquals(DocumentReadResult.Conflict(second.version), store.loadDocument(initial.id, first.version, latest.id))
                assertEquals(
                    "two",
                    assertIs<DocumentReadResult.Found>(store.loadDocument(initial.id, second.version, latest.id)).document!!.revision,
                )
                assertEquals(VectorSearchResult.Conflict(second.version), store.search(initial.id, first.version, vector(1f, 0f), 2))
            }
        }

    @Test
    fun missingRemovalStillIncrementsAndDeleteRecreateRejectsStaleGeneration() =
        runTest {
            withFile { file ->
                val store = file.open().store
                val initial = initial()
                assertEquals(IndexWriteResult.Conflict(null), store.replace(initial.id, initial.version, document()))
                assertEquals(DocumentReadResult.Conflict(null), store.loadDocument(initial.id, initial.version, DocumentId("missing")))
                assertEquals(VectorSearchResult.Conflict(null), store.search(initial.id, initial.version, vector(1f, 0f), 2))
                assertFailsWith<IllegalArgumentException> { store.search(initial.id, initial.version, vector(1f, 0f), 0) }
                store.create(initial)
                val removed =
                    assertIs<IndexWriteResult.Applied>(
                        store.removeDocument(initial.id, initial.version, DocumentId("missing")),
                    ).snapshot
                assertEquals(1L, removed.version.revision)
                assertEquals(0, removed.documentCount)
                assertIs<IndexDeleteResult.Deleted>(store.delete(initial.id, removed.version))
                assertNull(store.load(initial.id))
                val recreated = initial(generation = "new-generation")
                store.create(recreated)
                assertEquals(IndexWriteResult.Conflict(recreated.version), store.replace(initial.id, initial.version, document()))
                assertEquals(IndexDeleteResult.Conflict(recreated.version), store.delete(initial.id, removed.version))
            }
        }

    @Test
    fun sqlFailureAfterOldChunkDeletionRestoresThePreviousDocumentAndVersion() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                val old = document("original", revision = "old")
                val saved = assertIs<IndexWriteResult.Applied>(opened.store.replace(initial.id, initial.version, old)).snapshot
                val trigger =
                    "CREATE TRIGGER fail_chunk BEFORE INSERT ON rag_chunk " +
                        "BEGIN SELECT RAISE(ABORT, 'synthetic-vector-fault'); END"
                opened.driver.execute(null, trigger, 0)
                val failure =
                    assertFailsWith<VectorStorageException> { opened.store.replace(initial.id, saved.version, document("replacement")) }
                assertEquals(VectorStorageFailureReason.IO, failure.reason)
                assertNull(failure.cause)
                assertFalse(failure.toString().contains("synthetic-vector-fault"))
                assertEquals(saved, opened.store.load(initial.id))
                assertEquals(
                    "old",
                    assertIs<DocumentReadResult.Found>(opened.store.loadDocument(initial.id, saved.version, old.id)).document!!.revision,
                )
                opened.driver.execute(null, "DROP TRIGGER fail_chunk", 0)
                assertIs<IndexWriteResult.Applied>(opened.store.replace(initial.id, saved.version, document("replacement")))
            }
        }

    @Test
    fun cancellationAfterChunkInsertRollsBackItsReplacement() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                val cancelled = Job()
                val driver =
                    object : SqlDriver by opened.driver {
                        override fun execute(
                            identifier: Int?,
                            sql: String,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<Long> {
                            val result = opened.driver.execute(identifier, sql, parameters, binders)
                            if (sql.contains("INSERT INTO rag_chunk")) cancelled.cancel()
                            return result
                        }
                    }
                val store = SqlDelightVectorStore(driver)
                try {
                    assertFailsWith<CancellationException> {
                        withContext(
                            cancelled,
                        ) { store.replace(initial.id, initial.version, document()) }
                    }
                    assertEquals(initial, opened.store.load(initial.id))
                    assertNull(
                        assertIs<DocumentReadResult.Found>(
                            opened.store.loadDocument(initial.id, initial.version, DocumentId("doc")),
                        ).document,
                    )
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun searchSnapshotCannotMixAConcurrentReplacement() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val writer = file.open().store
                val initial = initial()
                opened.store.create(initial)
                val old =
                    assertIs<IndexWriteResult.Applied>(
                        opened.store.replace(initial.id, initial.version, document("old source", revision = "old")),
                    ).snapshot
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val intercept = AtomicBoolean(true)
                val driver =
                    object : SqlDriver by opened.driver {
                        override fun <R> executeQuery(
                            identifier: Int?,
                            sql: String,
                            mapper: (SqlCursor) -> QueryResult<R>,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<R> {
                            if (sql.contains("ordinal >") && intercept.compareAndSet(true, false)) {
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                            }
                            return opened.driver.executeQuery(identifier, sql, mapper, parameters, binders)
                        }
                    }
                val reader = SqlDelightVectorStore(driver)
                try {
                    coroutineScope {
                        val reading = async(Dispatchers.Default) { reader.search(initial.id, old.version, vector(1f, 0f), 1) }
                        try {
                            assertTrue(withContext(Dispatchers.IO) { entered.await(10, TimeUnit.SECONDS) })
                            val updated =
                                assertIs<IndexWriteResult.Applied>(
                                    writer.replace(initial.id, old.version, document("new source", revision = "new")),
                                ).snapshot
                            release.countDown()
                            val result = assertIs<VectorSearchResult.Found>(reading.await()).result
                            assertEquals(old.version, result.version)
                            assertEquals("old", result.matches.single().documentRevision)
                            assertEquals(updated.version, writer.load(initial.id)!!.version)
                        } finally {
                            release.countDown()
                        }
                    }
                } finally {
                    reader.close()
                }
            }
        }

    @Test
    fun invalidSourceIdentityDimensionsAndArgumentsDoNotMutateTheIndex() =
        runTest {
            withFile { file ->
                val store = file.open().store
                val initial = initial()
                store.create(initial)
                val valid = document()
                val invalid = IndexedDocument(valid.id, valid.revision, "0".repeat(64), valid.sourceCharacters, valid.chunks)
                assertFailsWith<IllegalArgumentException> { store.replace(initial.id, initial.version, invalid) }
                assertFailsWith<IllegalArgumentException> {
                    store.search(
                        initial.id,
                        initial.version,
                        EmbeddingVector(floatArrayOf(1f)),
                        1,
                    )
                }
                assertFailsWith<IllegalArgumentException> { store.search(initial.id, initial.version, vector(1f, 0f), 0) }
                assertFailsWith<IllegalArgumentException> { store.search(initial.id, initial.version, vector(1f, 0f), 1, Double.NaN) }
                assertEquals(initial, store.load(initial.id))
            }
        }

    @Test
    fun corruptionOfTextProfileNumericMetadataAndVectorsFailsSafely() =
        runTest {
            for (sql in listOf(
                "UPDATE rag_index SET revision = 0",
                "UPDATE rag_index SET model_revision = CAST(X'FF' AS TEXT)",
                "UPDATE rag_index SET fingerprint = 'wrong'",
                "UPDATE rag_index SET dimensions = 1.5",
                "UPDATE rag_document SET source_revision = CAST(X'FF' AS TEXT)",
                "UPDATE rag_document SET source_digest = '0000000000000000000000000000000000000000000000000000000000000000'",
                "UPDATE rag_chunk SET text = CAST(X'EDA080' AS TEXT)",
                "UPDATE rag_chunk SET text_characters = 9223372036854775807",
                "UPDATE rag_chunk SET ordinal = 0.5",
                "UPDATE rag_chunk SET vector = X'0000000000000000'",
                "UPDATE rag_chunk SET vector = X'0000C07F00000000'",
                "UPDATE rag_chunk SET vector = X'0000807F00000000'",
                "UPDATE rag_chunk SET vector = X'0000'",
            )) {
                withFile { file ->
                    val opened = file.open()
                    val initial = initial()
                    opened.store.create(initial)
                    val saved = assertIs<IndexWriteResult.Applied>(opened.store.replace(initial.id, initial.version, document())).snapshot
                    opened.driver.execute(null, sql, 0)
                    val failure =
                        assertFailsWith<VectorStorageException> { opened.store.search(initial.id, saved.version, vector(1f, 0f), 2) }
                    assertEquals(VectorStorageFailureReason.CORRUPT, failure.reason)
                    assertNull(failure.cause)
                }
            }
        }

    @Test
    fun preflightRejectsHugeBlobBeforeMaterializingChunks() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.store.replace(initial.id, initial.version, document())
                opened.driver.execute(null, "UPDATE rag_chunk SET vector = zeroblob(67108865)", 0)
                assertEquals(
                    VectorStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<VectorStorageException> { opened.store.load(initial.id) }.reason,
                )
            }
        }

    @Test
    fun documentAndChunkCountLimitsRejectBeforeCorpusByteScans() =
        runTest {
            for ((documents, chunksPerDocument) in listOf(1_025 to 1, 5 to 2_001)) {
                withFile { file ->
                    val tiny = profile.copy(chunking = ChunkingProfile(1, 0))
                    val opened = file.open()
                    val initial = initial(profile = tiny)
                    opened.store.create(initial)
                    file.seedDocuments(documents, chunksPerDocument, tiny)
                    var byteScan = false
                    val monitored =
                        object : SqlDriver by opened.driver {
                            override fun <R> executeQuery(
                                identifier: Int?,
                                sql: String,
                                mapper: (SqlCursor) -> QueryResult<R>,
                                parameters: Int,
                                binders: (SqlPreparedStatement.() -> Unit)?,
                            ): QueryResult<R> {
                                if (sql.contains("sum(CASE")) byteScan = true
                                return opened.driver.executeQuery(identifier, sql, mapper, parameters, binders)
                            }
                        }
                    val store = SqlDelightVectorStore(monitored)
                    try {
                        assertEquals(
                            VectorStorageFailureReason.LIMIT_EXCEEDED,
                            assertFailsWith<VectorStorageException> { store.load(initial.id) }.reason,
                        )
                        assertFalse(byteScan)
                    } finally {
                        store.close()
                    }
                }
            }
        }

    @Test
    fun exactDocumentAndChunkCapacitiesRejectAdditionalReplacementAtomically() =
        runTest {
            for ((documents, chunksPerDocument) in listOf(1_024 to 1, 5 to 2_000)) {
                withFile { file ->
                    val tiny = profile.copy(chunking = ChunkingProfile(1, 0))
                    val opened = file.open()
                    val initial = initial(profile = tiny)
                    opened.store.create(initial)
                    file.seedDocuments(documents, chunksPerDocument, tiny)
                    val full = opened.store.load(initial.id)!!
                    assertEquals(documents, full.documentCount)
                    assertEquals(documents * chunksPerDocument, full.chunkCount)
                    assertEquals(
                        VectorStorageFailureReason.LIMIT_EXCEEDED,
                        assertFailsWith<VectorStorageException> {
                            opened.store.replace(initial.id, full.version, document("x", "extra", indexProfile = tiny))
                        }.reason,
                    )
                    assertEquals(full, opened.store.load(initial.id))
                }
            }
        }

    @Test
    fun duplicatedTextCapacityAcceptsSixteenMiCharactersAndRejectsMore() =
        runTest {
            withFile { file ->
                val overlap = profile.copy(chunking = ChunkingProfile(8_192, 8_191))
                val store = file.open().store
                var snapshot = assertIs<IndexWriteResult.Applied>(store.create(initial(profile = overlap))).snapshot
                for (number in 1..4) {
                    snapshot =
                        assertIs<IndexWriteResult.Applied>(
                            store.replace(
                                snapshot.id,
                                snapshot.version,
                                document("x".repeat(8_703), "doc-$number", indexProfile = overlap),
                            ),
                        ).snapshot
                }
                assertEquals(2_048, snapshot.chunkCount)
                assertEquals(
                    VectorStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<VectorStorageException> {
                        store.replace(snapshot.id, snapshot.version, document("x".repeat(8_703), "extra", indexProfile = overlap))
                    }.reason,
                )
                assertEquals(snapshot, store.load(snapshot.id))
            }
        }

    @Test
    fun vectorCapacityAcceptsSixtyFourMebibytesAndRejectsMore() =
        runTest {
            withFile { file ->
                val wide = IndexProfile(profile.embedding.copy(dimensions = 4_096), ChunkingProfile(1, 0))
                val store = file.open().store
                val unit = EmbeddingVector(FloatArray(4_096) { if (it == 0) 1f else 0f })
                var snapshot = assertIs<IndexWriteResult.Applied>(store.create(initial(profile = wide))).snapshot
                for (number in 1..2) {
                    snapshot =
                        assertIs<IndexWriteResult.Applied>(
                            store.replace(
                                snapshot.id,
                                snapshot.version,
                                document(
                                    "x".repeat(
                                        2_048,
                                    ),
                                    "doc-$number",
                                    indexProfile = wide,
                                    vectors = {
                                        unit
                                    },
                                ),
                            ),
                        ).snapshot
                }
                assertEquals(4_096, snapshot.chunkCount)
                assertEquals(
                    VectorStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<VectorStorageException> {
                        store.replace(snapshot.id, snapshot.version, document("x", "extra", indexProfile = wide, vectors = { unit }))
                    }.reason,
                )
                assertEquals(snapshot, store.load(snapshot.id))
            }
        }

    @Test
    fun revisionExhaustionLeavesDataAndVersionIntact() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.driver.execute(null, "UPDATE rag_index SET revision = 9223372036854775807", 0)
                val expected = initial.version.copy(revision = Long.MAX_VALUE)
                assertEquals(
                    VectorStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<VectorStorageException> {
                        opened.store.replace(initial.id, expected, document())
                    }.reason,
                )
                assertEquals(expected, opened.store.load(initial.id)!!.version)
            }
        }

    @Test
    fun ownedAndBorrowedDriverLifecycleIsExplicit() =
        runTest {
            withFile { file ->
                val opened = file.open()
                for (owns in listOf(false, true)) {
                    var closes = 0
                    val counted =
                        object : SqlDriver by opened.driver {
                            override fun close() {
                                closes++
                            }
                        }
                    val store = SqlDelightVectorStore(counted, owns)
                    store.close()
                    store.close()
                    assertEquals(if (owns) 1 else 0, closes)
                    assertEquals(VectorStorageFailureReason.CLOSED, assertFailsWith<VectorStorageException> { store.load(id) }.reason)
                }
            }
        }

    private fun initial(
        generation: String = "generation",
        profile: IndexProfile = this.profile,
    ): IndexSnapshot = IndexSnapshot(id, IndexVersion(generation, 0), profile)

    private fun document(
        text: String = "source",
        id: String = "doc",
        revision: String = "revision",
        indexProfile: IndexProfile = profile,
        vectors: (Int) -> EmbeddingVector = { vector(1f, 0f) },
    ): IndexedDocument {
        val source = SourceDocument(DocumentId(id), revision, text)
        val chunks = CharacterTextChunker(indexProfile.chunking).chunk(source).map { EmbeddedChunk(it, vectors(it.ordinal)) }
        return IndexedDocument(source.id, source.revision, source.digest, source.text.length, chunks)
    }

    private fun vector(
        x: Float,
        y: Float,
    ): EmbeddingVector = EmbeddingVector(floatArrayOf(x, y))

    private suspend fun withFile(block: suspend (DatabaseFile) -> Unit) {
        val directory = Files.createTempDirectory("ondevice-vector-store")
        val file = DatabaseFile(directory.resolve("retrieval.db"))
        try {
            block(file)
        } finally {
            file.opened.forEach { it.close() }
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private class Opened(
        val driver: SqlDriver,
        val store: SqlDelightVectorStore,
    ) {
        private var closed = false

        suspend fun close() {
            if (!closed) {
                store.close()
                driver.close()
                closed = true
            }
        }
    }

    private class DatabaseFile(
        path: Path,
    ) {
        val url = "jdbc:sqlite:$path"
        val opened = mutableListOf<Opened>()

        init {
            DriverManager
                .getConnection(
                    url,
                ).use { connection -> connection.createStatement().use { it.execute("PRAGMA journal_mode=WAL") } }
        }

        fun open(): Opened {
            val properties = Properties().apply { setProperty("busy_timeout", "5000") }
            val driver = JdbcSqliteDriver(url, properties, SqlDelightVectorStore.schema)
            return Opened(driver, SqlDelightVectorStore(driver)).also { opened += it }
        }

        fun seedDocuments(
            count: Int,
            chunksPerDocument: Int,
            profile: IndexProfile,
        ) {
            require(profile.chunking == ChunkingProfile(1, 0) && profile.embedding.dimensions == 2)
            val digest = sourceTextDigest("x".repeat(chunksPerDocument))
            val unit = byteArrayOf(0, 0, 128.toByte(), 63, 0, 0, 0, 0)
            DriverManager.getConnection(url).use { connection ->
                connection.autoCommit = false
                connection.prepareStatement("INSERT INTO rag_document VALUES ('index',?,'raw-revision',?,?)").use { document ->
                    connection.prepareStatement("INSERT INTO rag_chunk VALUES ('index',?,?,?,?,?, 'x',1,?)").use { chunk ->
                        repeat(count) { number ->
                            val id = DocumentId("seed-$number")
                            document.setString(1, id.value)
                            document.setString(2, digest)
                            document.setInt(3, chunksPerDocument)
                            document.addBatch()
                            repeat(chunksPerDocument) { ordinal ->
                                chunk.setString(1, id.value)
                                chunk.setInt(2, ordinal)
                                chunk.setString(3, canonicalChunkId(id, digest, profile.chunking, ordinal, ordinal, ordinal + 1))
                                chunk.setInt(4, ordinal)
                                chunk.setInt(5, ordinal + 1)
                                chunk.setBytes(6, unit)
                                chunk.addBatch()
                            }
                        }
                        document.executeBatch()
                        chunk.executeBatch()
                    }
                }
                connection.createStatement().use { it.executeUpdate("UPDATE rag_index SET revision = $count") }
                connection.commit()
            }
        }
    }

    private val id = IndexId("index")
    private val profile =
        IndexProfile(EmbeddingProfile("fixture", "model-v1", 2, "pre-v1", "document-v1", "query-v1"), ChunkingProfile(16, 2))
}
