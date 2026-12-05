package dev.ondevice.ai.retrieval

import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderDescriptor

public enum class EmbeddingPurpose { DOCUMENT, QUERY }

public class EmbeddingRequest(
    public val purpose: EmbeddingPurpose,
    texts: List<String>,
) {
    init {
        require(texts.size in 1..64) { "Embedding batch must contain one to 64 inputs" }
    }

    public val texts: List<String> = texts.toList()

    init {
        require(this.texts.size in 1..64) { "Embedding batch must contain one to 64 inputs" }
        this.texts.forEach { requireRetrievalText(it, 16_384, allowEmpty = false) }
    }

    override fun toString(): String = "EmbeddingRequest(purpose=$purpose, inputs=${texts.size})"
}

public data class EmbeddingStatus(
    public val availability: ProviderAvailability,
    public val maxBatchSize: Int,
    public val maxInputCodePoints: Int,
) {
    init {
        require(maxBatchSize in 1..64 && maxInputCodePoints in 1..8_192) { "Embedding capacity is outside its supported range" }
    }
}

/**
 * Trusted executable adapter. Metadata remains stable; status is content-free. embed returns one vector
 * per input, in order, or throws core ProviderException for expected failures. Cancellation and defects
 * propagate; native owners must drain before cancellation returns. Task formatting belongs to the profile,
 * including tokenizer, pooling/head, truncation policy, and normalization. Code-point capacity is not an
 * exact token count: adapters must enforce their actual model input contract and version any truncation.
 */
public interface EmbeddingProvider {
    public val descriptor: ProviderDescriptor
    public val profile: EmbeddingProfile

    public suspend fun status(): EmbeddingStatus

    public suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector>
}
