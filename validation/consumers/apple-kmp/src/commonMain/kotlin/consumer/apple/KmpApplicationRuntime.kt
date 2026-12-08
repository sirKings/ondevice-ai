package consumer.apple

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.retrieval.ChunkingProfile
import dev.ondevice.ai.retrieval.EmbeddingProfile
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.retrieval.EmbeddingStatus
import dev.ondevice.ai.retrieval.EmbeddingVector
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

/**
 * The application's Kotlin code consumes staged SDK KLIBs in its own framework.
 * Swift passes the same public core provider object that the Kotlin workflows borrow.
 * Construction and initialization never probe a backend or start model inference.
 */
class KmpApplicationRuntime(val provider: InferenceProvider) {
    private val providers = listOf(provider)

    val session =
        ChatSession(
            SessionId("apple-kmp-consumer-session"),
            MemorySessionStore(),
            providers,
            options = ChatOptions(maxOutputTokens = 64),
        )
    val structured = StructuredAi(providers)
    val schema = structuredSchema<KmpConsumerPayload>()
    val retriever =
        OfflineRetriever(
            IndexId("apple-kmp-consumer-index"),
            MemoryVectorStore(),
            UnusedEmbeddingProvider,
            ChunkingProfile(maxCodePoints = 128, overlapCodePoints = 16),
        )
    val rag = RagAi(retriever, providers, options = RagOptions(maxOutputTokens = 64))

    /** Reference identity, across Swift's provider and this app-owned Kotlin framework. */
    fun hasSameProvider(candidate: InferenceProvider): Boolean = provider === candidate

    val isGlobalInitialized: Boolean get() = OnDeviceAi.isInitialized

    fun initializeGlobal() {
        OnDeviceAi.initialize(provider, maxOutputTokens = 64, policy = localOnly(maxAttempts = 1))
    }

    fun shutdownIdleGlobal() {
        OnDeviceAi.shutdown()
    }

    // These public operations compile the idiomatic common API. The Swift host never invokes them.
    fun globalStream(prompt: String) = OnDeviceAi.stream(GenerationRequest(prompt, maxOutputTokens = 64))

    suspend fun generateStructured(prompt: String) = structured.generate(prompt, schema)

    suspend fun createSession() = session.create()

    suspend fun sendSession(prompt: String) = session.send(prompt)

    suspend fun createIndex() = retriever.create()

    suspend fun retrieve(query: String) = retriever.retrieve(query)

    suspend fun generateWithRetrieval(prompt: String) = rag.generate(prompt)
}

@Serializable
data class KmpConsumerPayload(val ready: Boolean)

/** A construction-only fixture: accidental embedding use fails before doing any work. */
private object UnusedEmbeddingProvider : EmbeddingProvider {
    override val descriptor = ProviderDescriptor(ProviderId("compile-only-embedding"), ExecutionLocation.ON_DEVICE)
    override val profile =
        EmbeddingProfile(
            modelId = "compile-only",
            modelRevision = "fixture-v1",
            dimensions = 1,
            preprocessingVersion = "fixture-v1",
            documentFormatVersion = "fixture-v1",
            queryFormatVersion = "fixture-v1",
        )

    override suspend fun status(): EmbeddingStatus = EmbeddingStatus(ProviderAvailability.Available, 1, 128)

    override suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector> =
        error("The compile-only consumer must not perform embedding inference")
}
