package dev.ondevice.ai.runtime

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.routing.InferenceRouter
import dev.ondevice.ai.routing.RoutingDecision
import dev.ondevice.ai.routing.RoutingPolicy
import dev.ondevice.ai.routing.localOnly
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlin.random.Random

/**
 * Executes text requests through explicitly authorized providers.
 *
 * Every collection of [stream] starts a fresh execution. Providers are attempted at most
 * once per execution, up to the policy's attempt limit. Fallback is permitted only for
 * transient operational failures before any nonempty output has been exposed. Cancellation
 * and unexpected exceptions propagate; the runtime never converts them into fallback.
 *
 * [requestIdGenerator] must produce nonblank unique correlation identities. A custom
 * generator must support concurrent calls if this client is used concurrently.
 */
public class HybridAi(
    providers: List<InferenceProvider>,
    private val requestIdGenerator: () -> String = ::randomRequestId,
) {
    private val router: InferenceRouter = InferenceRouter(providers)

    /** Generates a complete text response using the same contracts as [stream]. */
    public suspend fun generate(
        prompt: String,
        policy: RoutingPolicy = localOnly(),
        maxOutputTokens: Int = 256,
    ): InferenceResult<TextResponse> = generate(GenerationRequest(prompt, maxOutputTokens), policy)

    /** Generates a response, preserving expected failure values and coroutine cancellation. */
    public suspend fun generate(
        request: GenerationRequest,
        policy: RoutingPolicy = localOnly(),
    ): InferenceResult<TextResponse> {
        var result: InferenceResult<TextResponse>? = null
        stream(request, policy).collect { event ->
            when (event) {
                is InferenceEvent.Completed -> result = InferenceResult.Success(event.response)
                is InferenceEvent.Failed -> result = InferenceResult.Failure(event.error)
                else -> Unit
            }
        }
        return checkNotNull(result) { "Execution finished without a terminal result" }
    }

    /** Creates a cold event stream. Each collection performs a separate generation. */
    public fun stream(
        prompt: String,
        policy: RoutingPolicy = localOnly(),
        maxOutputTokens: Int = 256,
    ): Flow<InferenceEvent> = stream(GenerationRequest(prompt, maxOutputTokens), policy)

    /**
     * Streams cumulative text snapshots and explicit provider attempt boundaries.
     *
     * A provider's completion is forwarded only after its stream closes successfully.
     * A malformed provider stream becomes a non-retryable protocol failure. A transient
     * failure after visible output also terminates the request, leaving restart decisions
     * to the application.
     */
    public fun stream(
        request: GenerationRequest,
        policy: RoutingPolicy = localOnly(),
    ): Flow<InferenceEvent> =
        flow {
            currentCoroutineContext().ensureActive()
            val requestId = requestIdGenerator()
            require(requestId.isNotBlank()) { "Request identity must not be blank" }
            val attemptedProviders = mutableSetOf<ProviderId>()
            var decision = router.select(request, policy)
            var attemptNumber = 0

            while (true) {
                val selected =
                    when (val current = decision) {
                        is RoutingDecision.Selected -> current
                        is RoutingDecision.Failed -> {
                            emit(InferenceEvent.Failed(requestId, InferenceFailure.Provider(current.failure)))
                            return@flow
                        }
                        is RoutingDecision.Rejected -> {
                            emit(
                                InferenceEvent.Failed(
                                    requestId,
                                    InferenceFailure.NoEligibleProvider(current.rejections),
                                ),
                            )
                            return@flow
                        }
                    }

                val attempt = InferenceAttempt(requestId, ++attemptNumber, selected.provider.descriptor)
                attemptedProviders += attempt.provider.id
                emit(InferenceEvent.AttemptStarted(attempt))

                when (val outcome = executeAttempt(selected.provider, request, attempt)) {
                    is AttemptOutcome.Completed -> {
                        emit(InferenceEvent.Completed(outcome.response))
                        return@flow
                    }
                    is AttemptOutcome.Failed -> {
                        val mayFallback =
                            outcome.failure.permitsFallback &&
                                !outcome.outputWasExposed &&
                                attemptNumber < policy.maxAttempts
                        val next =
                            if (mayFallback) {
                                router.select(request, policy, attemptedProviders)
                            } else {
                                null
                            }
                        val willFallback = next is RoutingDecision.Selected
                        emit(InferenceEvent.AttemptFailed(attempt, outcome.failure, willFallback))
                        if (!willFallback) {
                            val failure = if (next is RoutingDecision.Failed) next.failure else outcome.failure
                            emit(InferenceEvent.Failed(requestId, InferenceFailure.Provider(failure)))
                            return@flow
                        }
                        decision = checkNotNull(next)
                    }
                }
            }
        }
}

private sealed interface AttemptOutcome {
    data class Completed(
        val response: TextResponse,
    ) : AttemptOutcome

    data class Failed(
        val failure: ProviderFailure,
        val outputWasExposed: Boolean,
    ) : AttemptOutcome
}

private suspend fun FlowCollector<InferenceEvent>.executeAttempt(
    provider: InferenceProvider,
    request: GenerationRequest,
    attempt: InferenceAttempt,
): AttemptOutcome {
    var text = ""
    var outputWasExposed = false
    var terminal: ProviderEvent? = null
    var protocolViolation = false

    // The catch belongs to the upstream flow. Wrapping collect/emit in a try/catch would
    // incorrectly intercept exceptions from the application's collector and cause retries.
    flow {
        emitAll(provider.stream(request))
    }.catch { error ->
        if (error is ProviderException) {
            emit(ProviderEvent.Failed(error.failure))
        } else {
            throw error
        }
    }.takeWhile { event ->
        val valid =
            terminal == null &&
                (event !is ProviderEvent.Failed || event.failure.providerId == attempt.provider.id)
        if (!valid) protocolViolation = true
        valid
    }.collect { event ->
        when (event) {
            is ProviderEvent.TextDelta -> {
                if (event.text.isNotEmpty()) {
                    text += event.text
                    outputWasExposed = true
                    emit(InferenceEvent.TextUpdated(attempt, text))
                }
            }
            is ProviderEvent.TextSnapshot -> {
                if (event.text != text) {
                    text = event.text
                    if (text.isNotEmpty()) outputWasExposed = true
                    emit(InferenceEvent.TextUpdated(attempt, text))
                }
            }
            is ProviderEvent.Completed -> terminal = event
            is ProviderEvent.Failed -> terminal = event
        }
    }

    currentCoroutineContext().ensureActive()

    if (protocolViolation || terminal == null) {
        return AttemptOutcome.Failed(
            ProviderFailure(attempt.provider.id, FailureReason.PROTOCOL_VIOLATION),
            outputWasExposed,
        )
    }

    return when (val result = terminal) {
        is ProviderEvent.Completed -> AttemptOutcome.Completed(TextResponse(text, attempt, result.usage))
        is ProviderEvent.Failed -> AttemptOutcome.Failed(result.failure, outputWasExposed)
        else -> error("Unexpected terminal event")
    }
}

private fun randomRequestId(): String =
    Random.nextBytes(16).joinToString("") { byte ->
        (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }
