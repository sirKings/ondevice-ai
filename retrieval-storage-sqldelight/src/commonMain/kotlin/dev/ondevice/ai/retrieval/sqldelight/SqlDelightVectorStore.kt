package dev.ondevice.ai.retrieval.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import dev.ondevice.ai.retrieval.ChunkingProfile
import dev.ondevice.ai.retrieval.DocumentId
import dev.ondevice.ai.retrieval.DocumentReadResult
import dev.ondevice.ai.retrieval.EmbeddedChunk
import dev.ondevice.ai.retrieval.EmbeddingProfile
import dev.ondevice.ai.retrieval.EmbeddingVector
import dev.ondevice.ai.retrieval.ExactCosineRanking
import dev.ondevice.ai.retrieval.IndexDeleteResult
import dev.ondevice.ai.retrieval.IndexId
import dev.ondevice.ai.retrieval.IndexProfile
import dev.ondevice.ai.retrieval.IndexSnapshot
import dev.ondevice.ai.retrieval.IndexVersion
import dev.ondevice.ai.retrieval.IndexWriteResult
import dev.ondevice.ai.retrieval.IndexedDocument
import dev.ondevice.ai.retrieval.RetrievalMatches
import dev.ondevice.ai.retrieval.TextChunk
import dev.ondevice.ai.retrieval.VectorSearchResult
import dev.ondevice.ai.retrieval.VectorStorageException
import dev.ondevice.ai.retrieval.VectorStorageFailureReason
import dev.ondevice.ai.retrieval.VectorStore
import dev.ondevice.ai.retrieval.sqldelight.internal.RetrievalDatabase
import dev.ondevice.ai.retrieval.validateIndexedDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Persistent, exact cosine search over bounded, normalized SQLite rows.
 *
 * Open [driver] with [schema] in a separate database from session storage. Each
 * store exclusively uses its injected driver; separate drivers can share a file.
 * Statements and pure validation run on [processingDispatcher], which must be a
 * worker dispatcher. Synchronous transaction bodies never suspend or run models.
 * Search validates and retains at most one bounded document before scoring it.
 * Index recreation requires a fresh generation. [close] waits for active work.
 */
public class SqlDelightVectorStore(
    private val driver: SqlDriver,
    private val ownsDriver: Boolean = false,
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : VectorStore {
    private val database: RetrievalDatabase = RetrievalDatabase(driver)
    private val mutex: Mutex = Mutex()
    private var closed: Boolean = false
    private var driverClosed: Boolean = !ownsDriver

    public override suspend fun create(initial: IndexSnapshot): IndexWriteResult {
        require(initial.version.revision == 0L && initial.documentCount == 0 && initial.chunkCount == 0) {
            "An initial index must be empty at revision zero"
        }
        return operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                val embedding = initial.profile.embedding
                database.retrievalQueries.insertIndex(
                    initial.id.value,
                    initial.version.generation,
                    0,
                    initial.profile.fingerprint,
                    embedding.modelId,
                    embedding.modelRevision,
                    embedding.dimensions.toLong(),
                    embedding.preprocessingVersion,
                    embedding.documentFormatVersion,
                    embedding.queryFormatVersion,
                    initial.profile.chunking.maxCodePoints
                        .toLong(),
                    initial.profile.chunking.overlapCodePoints
                        .toLong(),
                )
                if (changes() != 1L) {
                    IndexWriteResult.Conflict(readState(initial.id)?.snapshot?.version)
                } else {
                    val state = readState(initial.id) ?: corrupt()
                    if (state.snapshot.documentCount != 0 || state.snapshot.chunkCount != 0) corrupt()
                    context.ensureActive()
                    IndexWriteResult.Applied(state.snapshot)
                }
            }
        }
    }

    public override suspend fun load(id: IndexId): IndexSnapshot? =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                readState(id)?.snapshot.also { context.ensureActive() }
            }
        }

    public override suspend fun loadDocument(
        id: IndexId,
        expected: IndexVersion,
        document: DocumentId,
    ): DocumentReadResult =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                val state = readState(id)
                if (state == null || state.snapshot.version != expected) {
                    DocumentReadResult.Conflict(state?.snapshot?.version)
                } else {
                    DocumentReadResult.Found(readDocument(state.snapshot, document, context)).also { context.ensureActive() }
                }
            }
        }

    public override suspend fun replace(
        id: IndexId,
        expected: IndexVersion,
        document: IndexedDocument,
    ): IndexWriteResult =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                if (!claim(id, expected)) return@transactionWithResult IndexWriteResult.Conflict(readState(id)?.snapshot?.version)
                val state = readState(id) ?: corrupt()
                ensureRevision(state.snapshot.version)
                validateIndexedDocument(state.snapshot.profile, document)
                context.ensureActive()
                val old = database.retrievalQueries.documentFootprint(id.value, document.id.value).executeAsOne()
                val oldCount = old.chunk_count
                val oldCharacters = old.text_characters ?: corrupt()
                val oldBytes = old.vector_bytes ?: corrupt()
                val exists = database.retrievalQueries.selectDocument(id.value, document.id.value).executeAsOneOrNull() != null
                val characters =
                    document.chunks.sumOf {
                        it.source.text.length
                            .toLong()
                    }
                val bytes = document.chunks.size.toLong() * state.snapshot.profile.embedding.dimensions * 4
                if (state.snapshot.documentCount + (if (exists) 0 else 1) > 1_024 ||
                    state.snapshot.chunkCount.toLong() - oldCount + document.chunks.size > 10_000 ||
                    state.characters - oldCharacters + characters > 16_777_216 ||
                    state.vectorBytes - oldBytes + bytes > 67_108_864
                ) {
                    capacityExceeded()
                }
                database.retrievalQueries.deleteDocumentChunks(id.value, document.id.value)
                database.retrievalQueries.deleteDocument(id.value, document.id.value)
                database.retrievalQueries.insertDocument(
                    id.value,
                    document.id.value,
                    document.revision,
                    document.sourceDigest,
                    document.sourceCharacters.toLong(),
                )
                for (chunk in document.chunks) {
                    context.ensureActive()
                    database.retrievalQueries.insertChunk(
                        id.value,
                        document.id.value,
                        chunk.source.ordinal.toLong(),
                        chunk.source.id,
                        chunk.source.startOffset.toLong(),
                        chunk.source.endOffset.toLong(),
                        chunk.source.text,
                        chunk.source.text.length
                            .toLong(),
                        encodeVector(chunk.vector),
                    )
                }
                finishMutation(id, expected, context)
            }
        }

    public override suspend fun removeDocument(
        id: IndexId,
        expected: IndexVersion,
        document: DocumentId,
    ): IndexWriteResult =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                if (!claim(id, expected)) return@transactionWithResult IndexWriteResult.Conflict(readState(id)?.snapshot?.version)
                val state = readState(id) ?: corrupt()
                ensureRevision(state.snapshot.version)
                database.retrievalQueries.deleteDocumentChunks(id.value, document.value)
                database.retrievalQueries.deleteDocument(id.value, document.value)
                finishMutation(id, expected, context)
            }
        }

    public override suspend fun delete(
        id: IndexId,
        expected: IndexVersion,
    ): IndexDeleteResult =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                database.retrievalQueries.deleteIndex(id.value, expected.generation, expected.revision)
                if (changes() != 1L) {
                    IndexDeleteResult.Conflict(readState(id)?.snapshot?.version)
                } else {
                    database.retrievalQueries.deleteAllChunks(id.value)
                    database.retrievalQueries.deleteAllDocuments(id.value)
                    context.ensureActive()
                    IndexDeleteResult.Deleted
                }
            }
        }

    public override suspend fun search(
        id: IndexId,
        expected: IndexVersion,
        query: EmbeddingVector,
        limit: Int,
        minimumScore: Double,
    ): VectorSearchResult {
        val ranking = ExactCosineRanking(query, limit, minimumScore)
        return operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                val state = readState(id)
                if (state == null ||
                    state.snapshot.version != expected
                ) {
                    return@transactionWithResult VectorSearchResult.Conflict(state?.snapshot?.version)
                }
                require(query.size == state.snapshot.profile.embedding.dimensions) { "Query dimensions must match the index" }
                val documents = database.retrievalQueries.selectDocuments(id.value).executeAsList()
                var characters = 0L
                for (record in documents) {
                    context.ensureActive()
                    val document = readDocument(state.snapshot, stored { DocumentId(text(record.document_id)) }, context) ?: corrupt()
                    characters +=
                        document.chunks.sumOf {
                            it.source.text.length
                                .toLong()
                        }
                    if (characters > 16_777_216) capacityExceeded()
                    for (chunk in document.chunks) {
                        context.ensureActive()
                        ranking.offer(document.id, document.revision, document.sourceDigest, chunk.source, chunk.vector)
                    }
                }
                context.ensureActive()
                VectorSearchResult.Found(RetrievalMatches(id, state.snapshot.version, ranking.matches()))
            }
        }
    }

    /** Closes an owned driver once; a borrowed driver remains the caller's responsibility. */
    public suspend fun close(): Unit =
        withContext(processingDispatcher) {
            mutex.withLock {
                closed = true
                if (!driverClosed) {
                    databaseCall { driver.close() }
                    driverClosed = true
                }
            }
        }

    private suspend fun <T> operation(block: (CoroutineContext) -> T): T =
        withContext(processingDispatcher) {
            mutex.withLock {
                if (closed) failure(VectorStorageFailureReason.CLOSED)
                val context = currentCoroutineContext()
                context.ensureActive()
                databaseCall { block(context) }
            }
        }

    private fun claim(
        id: IndexId,
        expected: IndexVersion,
    ): Boolean {
        database.retrievalQueries.claimVersion(id.value, expected.generation, expected.revision)
        return changes() == 1L
    }

    private fun changes(): Long = database.retrievalQueries.changedRows().executeAsOne()

    private fun finishMutation(
        id: IndexId,
        expected: IndexVersion,
        context: CoroutineContext,
    ): IndexWriteResult.Applied {
        context.ensureActive()
        database.retrievalQueries.updateRevision(expected.revision + 1, id.value)
        if (changes() != 1L) corrupt()
        val snapshot = readState(id)?.snapshot ?: corrupt()
        context.ensureActive()
        return IndexWriteResult.Applied(snapshot)
    }

    private fun readState(id: IndexId): State? {
        val documents = database.retrievalQueries.boundedDocumentCount(id.value).executeAsOne()
        if (documents > 1_024) capacityExceeded()
        val chunks = database.retrievalQueries.boundedChunkCount(id.value).executeAsOne()
        if (chunks > 10_000) capacityExceeded()
        val footprint = database.retrievalQueries.storageFootprint(id.value).executeAsOne()
        if (footprint.text_characters > 16_777_216 ||
            footprint.vector_bytes > 67_108_864 ||
            footprint.text_bytes > 50_331_648 ||
            footprint.oversized_rows > 0
        ) {
            capacityExceeded()
        }
        if (footprint.malformed_rows > 0) corrupt()
        val row = database.retrievalQueries.selectIndex(id.value).executeAsOneOrNull()
        if (row == null) {
            if (documents != 0L || chunks != 0L) corrupt()
            return null
        }
        return stored {
            val profile =
                IndexProfile(
                    EmbeddingProfile(
                        text(row.model_id),
                        text(row.model_revision),
                        integer(row.dimensions),
                        text(row.preprocessing_version),
                        text(row.document_format_version),
                        text(row.query_format_version),
                    ),
                    ChunkingProfile(integer(row.chunk_max), integer(row.chunk_overlap)),
                )
            if (text(row.fingerprint) != profile.fingerprint) corrupt()
            State(
                IndexSnapshot(id, IndexVersion(text(row.generation), row.revision), profile, integer(documents), integer(chunks)),
                footprint.text_characters,
                footprint.vector_bytes,
            )
        }
    }

    private fun readDocument(
        snapshot: IndexSnapshot,
        id: DocumentId,
        context: CoroutineContext,
    ): IndexedDocument? {
        val row = database.retrievalQueries.selectDocument(snapshot.id.value, id.value).executeAsOneOrNull() ?: return null
        return stored {
            val chunks = mutableListOf<EmbeddedChunk>()
            var after = -1L
            var characters = 0L
            while (true) {
                context.ensureActive()
                val batch = database.retrievalQueries.selectChunkBatch(snapshot.id.value, id.value, after).executeAsList()
                if (batch.isEmpty()) break
                for (chunk in batch) {
                    context.ensureActive()
                    if (chunks.size >= 2_048) capacityExceeded()
                    val content = text(chunk.text)
                    if (content.length > 16_384) capacityExceeded()
                    if (content.length.toLong() != chunk.text_characters) corrupt()
                    characters += content.length
                    if (characters > 4_194_304) capacityExceeded()
                    chunks +=
                        EmbeddedChunk(
                            TextChunk(
                                text(chunk.chunk_id),
                                integer(chunk.ordinal),
                                integer(chunk.start_offset),
                                integer(chunk.end_offset),
                                content,
                            ),
                            decodeVector(chunk.vector, snapshot.profile.embedding.dimensions),
                        )
                    after = chunk.ordinal
                }
            }
            IndexedDocument(id, text(row.source_revision), text(row.source_digest), integer(row.source_characters), chunks)
                .also { validateIndexedDocument(snapshot.profile, it) }
        }
    }

    public companion object {
        /** Initialize the application's platform driver with this schema in a dedicated RAG database. */
        public val schema: SqlSchema<QueryResult.Value<Unit>> get() = RetrievalDatabase.Schema
    }
}

private data class State(
    val snapshot: IndexSnapshot,
    val characters: Long,
    val vectorBytes: Long,
)

private fun ensureRevision(version: IndexVersion) {
    if (version.revision == Long.MAX_VALUE) capacityExceeded()
}

private fun integer(value: Long): Int {
    if (value !in 0..Int.MAX_VALUE.toLong()) corrupt()
    return value.toInt()
}

private fun text(bytes: ByteArray): String =
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        corrupt()
    }

private fun encodeVector(vector: EmbeddingVector): ByteArray =
    ByteArray(vector.size * 4).also { bytes ->
        for (index in 0 until vector.size) {
            val bits = vector[index].toRawBits()
            for (byte in 0..3) bytes[index * 4 + byte] = (bits ushr (byte * 8)).toByte()
        }
    }

private fun decodeVector(
    bytes: ByteArray,
    dimensions: Int,
): EmbeddingVector {
    if (bytes.size != dimensions * 4) corrupt()
    return stored {
        EmbeddingVector(
            FloatArray(dimensions) { index ->
                var bits = 0
                for (byte in 0..3) bits = bits or ((bytes[index * 4 + byte].toInt() and 255) shl (byte * 8))
                Float.fromBits(bits)
            },
        )
    }
}

private inline fun <T> stored(block: () -> T): T =
    try {
        block()
    } catch (_: IllegalArgumentException) {
        corrupt()
    }

private inline fun <T> databaseCall(block: () -> T): T =
    try {
        block()
    } catch (error: Exception) {
        when {
            error is CancellationException || error is VectorStorageException -> throw error
            isSqlFailure(error) -> failure(VectorStorageFailureReason.IO)
            else -> throw error
        }
    }

private fun corrupt(): Nothing = failure(VectorStorageFailureReason.CORRUPT)

private fun capacityExceeded(): Nothing = failure(VectorStorageFailureReason.LIMIT_EXCEEDED)

private fun failure(reason: VectorStorageFailureReason): Nothing = throw VectorStorageException(reason)

internal expect fun isSqlFailure(failure: Exception): Boolean
