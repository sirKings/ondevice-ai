package dev.ondevice.ai.retrieval

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.routing.RoutingPolicy
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.HybridAi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.takeWhile

public class RagOptions(
    public val maxOutputTokens: Int = 256,
    public val maxResponseCharacters: Int = 262_144,
    public val passages: Int = 8,
    public val minimumScore: Double = -1.0,
) {
    init {
        require(maxOutputTokens > 0 && maxResponseCharacters in 1..262_144) { "Generation limits are invalid" }
        require(passages in 1..50 && minimumScore.isFinite() && minimumScore in -1.0..1.0) { "Retrieval limits are invalid" }
    }
}

/** Citations identify source passages supplied to inference, not proof that model claims are supported. */
public class RagResponse(
    public val response: TextResponse,
    public val context: RagContext,
)

public sealed interface RagFailure {
    public data class Retrieval(
        public val error: RetrievalFailure,
    ) : RagFailure

    public data class Inference(
        public val error: InferenceFailure,
    ) : RagFailure

    public data object OutputLimit : RagFailure

    public data object InvalidOutput : RagFailure
}

public sealed interface RagResult<out T> {
    public data class Success<T>(
        public val value: T,
    ) : RagResult<T>

    public data class Failure(
        public val error: RagFailure,
    ) : RagResult<Nothing>
}

public sealed interface RagEvent {
    public data class AttemptStarted(
        public val attempt: InferenceAttempt,
    ) : RagEvent

    public data class TextUpdated(
        public val attempt: InferenceAttempt,
        public val text: String,
    ) : RagEvent

    public data class AttemptFailed(
        public val attempt: InferenceAttempt,
        public val failure: ProviderFailure,
        public val willFallback: Boolean,
    ) : RagEvent

    public data class Completed(
        public val response: RagResponse,
    ) : RagEvent

    public data class Failed(
        public val error: RagFailure,
    ) : RagEvent
}

/**
 * Retrieves locally, fits complete cited passages separately per authorized generation backend, and
 * executes the exact counted request. Remote generation requires an explicit routing allowlist;
 * authorization covers every passage and token-count call. Retrieval errors never silently drop RAG.
 * Each cold stream captures one coherent index version. Source data remains untrusted model input.
 */
public class RagAi(
    private val retriever: OfflineRetriever,
    providers: List<InferenceProvider>,
    private val contextBuilder: RetrievalContextBuilder = RetrievalContextBuilder(),
    private val options: RagOptions = RagOptions(),
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val registered = providers.toList()
    private val descriptors = registered.map { it.descriptor }

    init {
        HybridAi(registered)
        require(descriptors.map { it.id }.distinct().size == descriptors.size) { "Provider identities must be unique" }
        descriptors.forEach { requireRetrievalText(it.id.value, 256, allowEmpty = false) }
    }

    public suspend fun generate(
        userText: String,
        instructions: String = "",
        policy: RoutingPolicy = localOnly(),
    ): RagResult<RagResponse> {
        var result: RagResult<RagResponse>? = null
        stream(userText, instructions, policy).collect { event ->
            when (event) {
                is RagEvent.Completed -> result = RagResult.Success(event.response)
                is RagEvent.Failed -> result = RagResult.Failure(event.error)
                else -> Unit
            }
        }
        return checkNotNull(result) { "Retrieval generation ended without a terminal result" }
    }

    public fun stream(
        userText: String,
        instructions: String = "",
        policy: RoutingPolicy = localOnly(),
    ): Flow<RagEvent> =
        flow {
            requireRetrievalText(userText, 16_384, allowEmpty = false)
            require(userText.isNotBlank()) { "User text must not be blank" }
            requireRetrievalText(instructions, 32_768)
            val matches =
                when (val retrieved = retriever.retrieve(userText, options.passages, options.minimumScore)) {
                    is RetrievalResult.Failure -> {
                        emit(RagEvent.Failed(RagFailure.Retrieval(retrieved.error)))
                        return@flow
                    }
                    is RetrievalResult.Success -> retrieved.value
                }
            currentCoroutineContext().ensureActive()
            val wrappers =
                registered.zip(descriptors).map { (provider, descriptor) ->
                    RagProvider(provider, descriptor, matches, userText, instructions, contextBuilder, policy.safetyMarginTokens)
                }
            var failure: RagFailure? = null
            HybridAi(wrappers)
                .stream(GenerationRequest(userText, options.maxOutputTokens), policy)
                .takeWhile { event ->
                    if (event is InferenceEvent.TextUpdated && event.text.length > options.maxResponseCharacters) {
                        failure = RagFailure.OutputLimit
                        false
                    } else {
                        true
                    }
                }.collect { event ->
                    when (event) {
                        is InferenceEvent.AttemptStarted -> emit(RagEvent.AttemptStarted(event.attempt))
                        is InferenceEvent.TextUpdated -> emit(RagEvent.TextUpdated(event.attempt, event.text))
                        is InferenceEvent.AttemptFailed -> emit(RagEvent.AttemptFailed(event.attempt, event.failure, event.willFallback))
                        is InferenceEvent.Failed -> emit(RagEvent.Failed(RagFailure.Inference(event.error)))
                        is InferenceEvent.Completed -> {
                            currentCoroutineContext().ensureActive()
                            val valid =
                                try {
                                    requireRetrievalText(event.response.text, options.maxResponseCharacters)
                                    true
                                } catch (
                                    _: IllegalArgumentException,
                                ) {
                                    false
                                }
                            if (!valid) {
                                emit(RagEvent.Failed(RagFailure.InvalidOutput))
                            } else {
                                val context =
                                    checkNotNull(wrappers.single { it.descriptor.id == event.response.attempt.provider.id }.prepared)
                                emit(RagEvent.Completed(RagResponse(event.response, context)))
                            }
                        }
                    }
                }
            currentCoroutineContext().ensureActive()
            failure?.let { emit(RagEvent.Failed(it)) }
        }.buffer(0).flowOn(processingDispatcher)
}

private class RagProvider(
    private val delegate: InferenceProvider,
    override val descriptor: ProviderDescriptor,
    private val matches: RetrievalMatches,
    private val user: String,
    private val instructions: String,
    private val builder: RetrievalContextBuilder,
    private val margin: Int,
) : InferenceProvider {
    private var capabilities: ProviderCapabilities? = null
    var prepared: RagContext? = null
        private set

    override suspend fun status(): ProviderStatus {
        checkDescriptor()
        val result =
            try {
                delegate.status()
            } catch (failure: ProviderException) {
                checkDescriptor()
                if (failure.failure.providerId != descriptor.id) protocolFailure()
                throw failure
            }
        currentCoroutineContext().ensureActive()
        checkDescriptor()
        capabilities = result.capabilities
        return result
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        checkDescriptor()
        return when (
            val result =
                builder.build(user, instructions, matches, request.maxOutputTokens, checkNotNull(capabilities), margin) { candidate ->
                    checkDescriptor()
                    val count =
                        try {
                            delegate.countTokens(candidate)
                        } catch (failure: ProviderException) {
                            checkDescriptor()
                            if (failure.failure.providerId != descriptor.id) protocolFailure()
                            throw failure
                        }
                    currentCoroutineContext().ensureActive()
                    checkDescriptor()
                    count
                }
        ) {
            is RagContextResult.Fitted -> {
                prepared = result.context
                result.context.inputTokens
            }
            RagContextResult.TooLarge -> throw ProviderException(ProviderFailure(descriptor.id, FailureReason.CONTEXT_EXCEEDED))
        }
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            checkDescriptor()
            val source =
                try {
                    delegate.stream(checkNotNull(prepared).request)
                } catch (failure: ProviderException) {
                    checkDescriptor()
                    if (failure.failure.providerId != descriptor.id) protocolFailure()
                    throw failure
                }
            checkDescriptor()
            emitAll(
                source
                    .onEach { checkDescriptor() }
                    .catch { failure ->
                        if (failure is ProviderException) {
                            checkDescriptor()
                            if (failure.failure.providerId != descriptor.id) protocolFailure()
                        }
                        throw failure
                    },
            )
            currentCoroutineContext().ensureActive()
            checkDescriptor()
        }

    private fun checkDescriptor() {
        if (delegate.descriptor != descriptor) protocolFailure()
    }

    private fun protocolFailure(): Nothing = throw ProviderException(ProviderFailure(descriptor.id, FailureReason.PROTOCOL_VIOLATION))
}
