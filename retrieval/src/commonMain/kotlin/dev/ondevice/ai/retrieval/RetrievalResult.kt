package dev.ondevice.ai.retrieval

import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.UnavailableReason

public sealed interface RetrievalFailure {
    public data object NotFound : RetrievalFailure

    public data object AlreadyExists : RetrievalFailure

    public data object IncompatibleProfile : RetrievalFailure

    public data object LocalEmbeddingRequired : RetrievalFailure

    public data object InputLimit : RetrievalFailure

    public data class Conflict(
        public val currentVersion: IndexVersion?,
    ) : RetrievalFailure

    public data class Unavailable(
        public val reason: UnavailableReason,
    ) : RetrievalFailure

    public data class Embedding(
        public val failure: ProviderFailure,
    ) : RetrievalFailure

    public data class Storage(
        public val reason: VectorStorageFailureReason,
    ) : RetrievalFailure
}

public sealed interface RetrievalResult<out T> {
    public data class Success<T>(
        public val value: T,
    ) : RetrievalResult<T>

    public data class Failure(
        public val error: RetrievalFailure,
    ) : RetrievalResult<Nothing>
}

public data class IndexingReport(
    public val snapshot: IndexSnapshot,
    public val document: DocumentId,
    public val chunkCount: Int,
    public val embeddedChunkCount: Int,
    public val unchanged: Boolean,
)
