package dev.ondevice.ai.retrieval

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Ephemeral reference store with atomic versioned mutations and coherent exact search. */
public class MemoryVectorStore(
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : VectorStore {
    private val mutex: Mutex = Mutex()
    private val indexes: MutableMap<IndexId, MemoryIndex> = mutableMapOf()

    public override suspend fun create(initial: IndexSnapshot): IndexWriteResult =
        withContext(processingDispatcher) {
            require(initial.version.revision == 0L && initial.documentCount == 0 && initial.chunkCount == 0) {
                "New indexes must start empty at revision zero"
            }
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val existing = indexes[initial.id]
                if (existing != null) {
                    IndexWriteResult.Conflict(existing.snapshot.version)
                } else {
                    indexes[initial.id] = MemoryIndex(initial, emptyMap(), 0, 0)
                    IndexWriteResult.Applied(initial)
                }
            }
        }

    public override suspend fun load(id: IndexId): IndexSnapshot? =
        withContext(processingDispatcher) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                indexes[id]?.snapshot
            }
        }

    public override suspend fun loadDocument(
        id: IndexId,
        expected: IndexVersion,
        document: DocumentId,
    ): DocumentReadResult =
        withContext(processingDispatcher) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val current = indexes[id]
                if (current?.snapshot?.version != expected) {
                    DocumentReadResult.Conflict(current?.snapshot?.version)
                } else {
                    DocumentReadResult.Found(current.documents[document])
                }
            }
        }

    public override suspend fun replace(
        id: IndexId,
        expected: IndexVersion,
        document: IndexedDocument,
    ): IndexWriteResult =
        withContext(processingDispatcher) {
            mutex.withLock {
                val context = currentCoroutineContext()
                context.ensureActive()
                val current = indexes[id]
                if (current?.snapshot?.version != expected) return@withLock IndexWriteResult.Conflict(current?.snapshot?.version)
                ensureRevision(current.snapshot.version)
                validateIndexedDocument(current.snapshot.profile, document)
                context.ensureActive()
                val previous = current.documents[document.id]
                val removed = previous?.let(::payloadSize) ?: PayloadSize(0, 0)
                val inserted = payloadSize(document)
                val documentCount = current.documents.size + if (previous == null) 1 else 0
                val chunkCount = current.snapshot.chunkCount - (previous?.chunks?.size ?: 0) + document.chunks.size
                val characters = current.characters - removed.characters + inserted.characters
                val vectorBytes = current.vectorBytes - removed.vectorBytes + inserted.vectorBytes
                if (documentCount > 1_024 ||
                    chunkCount > 10_000 ||
                    characters > MAXIMUM_CHUNK_CHARACTERS ||
                    vectorBytes > MAXIMUM_VECTOR_BYTES
                ) {
                    capacityExceeded()
                }
                val documents = current.documents.toMutableMap().apply { put(document.id, document) }
                val snapshot =
                    current.snapshot.copy(
                        version = expected.copy(revision = expected.revision + 1),
                        documentCount = documentCount,
                        chunkCount = chunkCount,
                    )
                val updated = MemoryIndex(snapshot, documents, characters, vectorBytes)
                context.ensureActive()
                indexes[id] = updated
                IndexWriteResult.Applied(snapshot)
            }
        }

    /** A matching removal increments the index revision once, including when the document is absent. */
    public override suspend fun removeDocument(
        id: IndexId,
        expected: IndexVersion,
        document: DocumentId,
    ): IndexWriteResult =
        withContext(processingDispatcher) {
            mutex.withLock {
                val context = currentCoroutineContext()
                context.ensureActive()
                val current = indexes[id]
                if (current?.snapshot?.version != expected) return@withLock IndexWriteResult.Conflict(current?.snapshot?.version)
                ensureRevision(current.snapshot.version)
                val removed = current.documents[document]
                val size = removed?.let(::payloadSize) ?: PayloadSize(0, 0)
                val documents = current.documents.toMutableMap().apply { remove(document) }
                val snapshot =
                    current.snapshot.copy(
                        version = expected.copy(revision = expected.revision + 1),
                        documentCount = documents.size,
                        chunkCount = current.snapshot.chunkCount - (removed?.chunks?.size ?: 0),
                    )
                val updated = MemoryIndex(snapshot, documents, current.characters - size.characters, current.vectorBytes - size.vectorBytes)
                context.ensureActive()
                indexes[id] = updated
                IndexWriteResult.Applied(snapshot)
            }
        }

    public override suspend fun delete(
        id: IndexId,
        expected: IndexVersion,
    ): IndexDeleteResult =
        withContext(processingDispatcher) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val current = indexes[id]
                if (current?.snapshot?.version != expected) {
                    IndexDeleteResult.Conflict(current?.snapshot?.version)
                } else {
                    indexes.remove(id)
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
    ): VectorSearchResult =
        withContext(processingDispatcher) {
            val ranking = ExactCosineRanking(query, limit, minimumScore)
            mutex.withLock {
                val context = currentCoroutineContext()
                context.ensureActive()
                val current = indexes[id]
                if (current?.snapshot?.version != expected) return@withLock VectorSearchResult.Conflict(current?.snapshot?.version)
                require(query.size == current.snapshot.profile.embedding.dimensions) { "Embedding dimensions must match the index" }
                for (document in current.documents.values) {
                    for (chunk in document.chunks) {
                        context.ensureActive()
                        ranking.offer(document.id, document.revision, document.sourceDigest, chunk.source, chunk.vector)
                    }
                }
                context.ensureActive()
                VectorSearchResult.Found(RetrievalMatches(id, current.snapshot.version, ranking.matches()))
            }
        }
}

private class MemoryIndex(
    val snapshot: IndexSnapshot,
    val documents: Map<DocumentId, IndexedDocument>,
    val characters: Long,
    val vectorBytes: Long,
)

private class PayloadSize(
    val characters: Long,
    val vectorBytes: Long,
)

private fun payloadSize(document: IndexedDocument): PayloadSize =
    PayloadSize(
        document.chunks.sumOf {
            it.source.text.length
                .toLong()
        },
        document.chunks.sumOf { it.vector.size.toLong() * 4 },
    )

private fun ensureRevision(version: IndexVersion) {
    if (version.revision == Long.MAX_VALUE) capacityExceeded()
}

private fun capacityExceeded(): Nothing = throw VectorStorageException(VectorStorageFailureReason.LIMIT_EXCEEDED)

private const val MAXIMUM_CHUNK_CHARACTERS: Long = 16L * 1_024 * 1_024
private const val MAXIMUM_VECTOR_BYTES: Long = 64L * 1_024 * 1_024
