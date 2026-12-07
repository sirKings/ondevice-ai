package consumer.shared

import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.retrieval.ChunkingProfile
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.retrieval.IndexId
import dev.ondevice.ai.retrieval.MemoryVectorStore
import dev.ondevice.ai.retrieval.OfflineRetriever
import dev.ondevice.ai.retrieval.RagAi
import dev.ondevice.ai.retrieval.RagOptions
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.OnDeviceAi
import dev.ondevice.ai.sessions.ChatOptions
import dev.ondevice.ai.sessions.ChatSession
import dev.ondevice.ai.sessions.MemorySessionStore
import dev.ondevice.ai.sessions.SessionId
import dev.ondevice.ai.structured.StructuredAi
import dev.ondevice.ai.structured.structuredSchema
import kotlinx.serialization.Serializable

/** Compile-only public API graph; providers remain owned and supplied by a host. */
class ConsumerWorkflow(private val provider: InferenceProvider, embeddings: EmbeddingProvider) {
    val session =
        ChatSession(
            SessionId("artifact-consumer-session"),
            MemorySessionStore(),
            listOf(provider),
            options = ChatOptions(maxOutputTokens = 64),
        )
    val structured = StructuredAi(listOf(provider))
    val schema = structuredSchema<ConsumerPayload>()
    val retriever =
        OfflineRetriever(
            IndexId("artifact-consumer-index"),
            MemoryVectorStore(),
            embeddings,
            ChunkingProfile(maxCodePoints = 128, overlapCodePoints = 16),
        )
    val rag = RagAi(retriever, listOf(provider), options = RagOptions(maxOutputTokens = 64))

    fun initialize() {
        OnDeviceAi.initialize(provider, maxOutputTokens = 64, policy = localOnly(maxAttempts = 1))
    }
}

@Serializable
data class ConsumerPayload(val ready: Boolean)
