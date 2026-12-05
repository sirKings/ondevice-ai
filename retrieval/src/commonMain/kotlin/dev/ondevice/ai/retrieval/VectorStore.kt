package dev.ondevice.ai.retrieval

public enum class VectorStorageFailureReason { IO, CORRUPT, LIMIT_EXCEEDED, CLOSED }

public class VectorStorageException(
    public val reason: VectorStorageFailureReason,
) : Exception("Vector storage: $reason")

public sealed interface IndexWriteResult {
    public data class Applied(
        public val snapshot: IndexSnapshot,
    ) : IndexWriteResult

    public data class Conflict(
        public val currentVersion: IndexVersion?,
    ) : IndexWriteResult
}

public sealed interface IndexDeleteResult {
    public data object Deleted : IndexDeleteResult

    public data class Conflict(
        public val currentVersion: IndexVersion?,
    ) : IndexDeleteResult
}

public sealed interface DocumentReadResult {
    public data class Found(
        public val document: IndexedDocument?,
    ) : DocumentReadResult

    public data class Conflict(
        public val currentVersion: IndexVersion?,
    ) : DocumentReadResult
}

public sealed interface VectorSearchResult {
    public data class Found(
        public val result: RetrievalMatches,
    ) : VectorSearchResult

    public data class Conflict(
        public val currentVersion: IndexVersion?,
    ) : VectorSearchResult
}

/**
 * Atomic per-document replacement and coherent exact search. Every mutation compares generation and
 * revision and increments once. Fresh generations are mandatory on recreation. Model work never runs
 * in a storage transaction. Cancellation racing a completed commit cannot undo that commit.
 * Limits: 1024 documents, 10000 chunks, 16 Mi UTF-16 chunk characters, 64 MiB Float32 vector data.
 */
public interface VectorStore {
    public suspend fun create(initial: IndexSnapshot): IndexWriteResult

    public suspend fun load(id: IndexId): IndexSnapshot?

    public suspend fun loadDocument(
        id: IndexId,
        expected: IndexVersion,
        document: DocumentId,
    ): DocumentReadResult

    public suspend fun replace(
        id: IndexId,
        expected: IndexVersion,
        document: IndexedDocument,
    ): IndexWriteResult

    public suspend fun removeDocument(
        id: IndexId,
        expected: IndexVersion,
        document: DocumentId,
    ): IndexWriteResult

    public suspend fun delete(
        id: IndexId,
        expected: IndexVersion,
    ): IndexDeleteResult

    /** Results sort by descending Double cosine then ascending stable chunk ID, including negative scores. */
    public suspend fun search(
        id: IndexId,
        expected: IndexVersion,
        query: EmbeddingVector,
        limit: Int,
        minimumScore: Double = -1.0,
    ): VectorSearchResult
}
