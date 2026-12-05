package dev.ondevice.ai.routing

import dev.ondevice.ai.core.ConstrainedInferenceProvider
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderRejection
import dev.ondevice.ai.core.RejectionReason
import dev.ondevice.ai.core.TokenBudget
import dev.ondevice.ai.core.TokenCount
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The next eligible provider, or content-free explanations for the rejected candidates. */
public sealed interface RoutingDecision {
    /** A provider whose current capabilities and context budget satisfy the request. */
    public data class Selected(
        public val provider: InferenceProvider,
        public val tokenCount: TokenCount,
    ) : RoutingDecision

    /** No registered, non-excluded provider satisfied every routing constraint. */
    public class Rejected(
        rejections: List<ProviderRejection>,
    ) : RoutingDecision {
        public val rejections: List<ProviderRejection> = rejections.toList()
    }

    /** A non-transient operational failure that must not trigger provider switching. */
    public data class Failed(
        public val failure: ProviderFailure,
    ) : RoutingDecision
}

/**
 * Evaluates provider permissions, availability, features, and the complete input budget.
 *
 * Each selection obtains fresh status and token counts. Remote authorization is checked
 * before invoking either operation. Transient adapter errors become routing rejections;
 * other operational errors stop selection. Cancellation and unexpected programming errors
 * propagate unchanged. An empty registry
 * is valid and produces [RoutingDecision.Rejected].
 */
public class InferenceRouter(
    providers: List<InferenceProvider>,
) {
    /** A snapshot of the registered providers in application-specified order. */
    public val providers: List<InferenceProvider> = providers.toList()

    init {
        require(
            this.providers
                .map { it.descriptor.id }
                .distinct()
                .size == this.providers.size,
        ) {
            "Provider identities must be unique"
        }
    }

    /**
     * Selects the first eligible local provider, then the first eligible permitted remote
     * provider. Excluded providers are never probed and do not appear in the rejections.
     * Selection does not start generation or reserve the provider's resources.
     */
    public suspend fun select(
        request: GenerationRequest,
        policy: RoutingPolicy,
        excludedProviderIds: Set<ProviderId> = emptySet(),
    ): RoutingDecision {
        currentCoroutineContext().ensureActive()
        val rejections = mutableListOf<ProviderRejection>()
        val candidates =
            providers.sortedBy {
                if (it.descriptor.location == ExecutionLocation.ON_DEVICE) 0 else 1
            }

        for (provider in candidates) {
            currentCoroutineContext().ensureActive()
            val descriptor = provider.descriptor
            if (descriptor.id in excludedProviderIds) continue

            if (descriptor.location == ExecutionLocation.REMOTE &&
                descriptor.id !in policy.allowedCloudProviders
            ) {
                rejections += ProviderRejection(descriptor.id, RejectionReason.REMOTE_NOT_ALLOWED)
                continue
            }

            val status =
                try {
                    provider.status()
                } catch (exception: ProviderException) {
                    currentCoroutineContext().ensureActive()
                    val failure = checkedFailure(exception.failure, descriptor.id)
                    if (!failure.permitsFallback) return RoutingDecision.Failed(failure)
                    rejections += ProviderRejection(descriptor.id, RejectionReason.UNAVAILABLE)
                    continue
                }
            currentCoroutineContext().ensureActive()

            if (status.availability !is ProviderAvailability.Available) {
                rejections += ProviderRejection(descriptor.id, RejectionReason.UNAVAILABLE)
                continue
            }

            if (!status.capabilities.features.containsAll(request.requiredCapabilities)) {
                rejections += ProviderRejection(descriptor.id, RejectionReason.MISSING_CAPABILITY)
                continue
            }

            if (request.maxOutputTokens > status.capabilities.maxOutputTokens) {
                rejections += ProviderRejection(descriptor.id, RejectionReason.OUTPUT_LIMIT_EXCEEDED)
                continue
            }

            val constraint = request.outputConstraint
            if (constraint != null) {
                val support =
                    try {
                        if (provider is ConstrainedInferenceProvider) provider.checkConstraint(constraint) else null
                    } catch (exception: ProviderException) {
                        currentCoroutineContext().ensureActive()
                        val failure = checkedFailure(exception.failure, descriptor.id)
                        if (!failure.permitsFallback) return RoutingDecision.Failed(failure)
                        rejections += ProviderRejection(descriptor.id, RejectionReason.CONSTRAINT_UNSUPPORTED)
                        continue
                    }
                currentCoroutineContext().ensureActive()
                if (support !is ConstraintSupport.Supported) {
                    rejections += ProviderRejection(descriptor.id, RejectionReason.CONSTRAINT_UNSUPPORTED)
                    continue
                }
            }

            val tokenCount =
                try {
                    provider.countTokens(request)
                } catch (exception: ProviderException) {
                    currentCoroutineContext().ensureActive()
                    val failure = checkedFailure(exception.failure, descriptor.id)
                    if (failure.reason == FailureReason.CONTEXT_EXCEEDED) {
                        rejections += ProviderRejection(descriptor.id, RejectionReason.CONTEXT_EXCEEDED)
                        continue
                    }
                    if (!failure.permitsFallback) return RoutingDecision.Failed(failure)
                    rejections += ProviderRejection(descriptor.id, RejectionReason.TOKEN_COUNT_FAILED)
                    continue
                }
            currentCoroutineContext().ensureActive()

            if (!TokenBudget.fits(
                    inputTokens = tokenCount.tokens,
                    outputTokens = request.maxOutputTokens,
                    contextWindowTokens = status.capabilities.contextWindowTokens,
                    safetyMarginTokens = policy.safetyMarginTokens,
                )
            ) {
                rejections += ProviderRejection(descriptor.id, RejectionReason.CONTEXT_EXCEEDED)
                continue
            }

            return RoutingDecision.Selected(provider, tokenCount)
        }

        return RoutingDecision.Rejected(rejections)
    }

    private fun checkedFailure(
        failure: ProviderFailure,
        providerId: ProviderId,
    ): ProviderFailure =
        if (failure.providerId == providerId) {
            failure
        } else {
            ProviderFailure(providerId, FailureReason.PROTOCOL_VIOLATION)
        }
}
