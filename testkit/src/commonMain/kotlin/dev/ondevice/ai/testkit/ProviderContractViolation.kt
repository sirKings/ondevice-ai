package dev.ondevice.ai.testkit

import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId

/** Structural problems in a finite, normally collected provider event trace. */
public enum class ProviderContractViolation {
    MISSING_TERMINAL,
    MULTIPLE_TERMINALS,
    EVENT_AFTER_TERMINAL,
    FAILURE_PROVIDER_MISMATCH,
}

/**
 * Checks the finite event-ordering portion of [dev.ondevice.ai.core.InferenceProvider]'s
 * contract. Use only for normally completed traces: a cancelled or exceptionally failed
 * collection can legitimately have no terminal event. Separate tests must establish
 * cancellation, resource cleanup, cold collection, and token-counting correctness.
 *
 * The returned set contains no request or output content.
 */
public fun providerContractViolations(
    providerId: ProviderId,
    events: List<ProviderEvent>,
): Set<ProviderContractViolation> {
    val violations = mutableSetOf<ProviderContractViolation>()
    var terminalCount = 0
    for (event in events) {
        if (terminalCount > 0) violations += ProviderContractViolation.EVENT_AFTER_TERMINAL
        when (event) {
            is ProviderEvent.Completed -> terminalCount += 1
            is ProviderEvent.Failed -> {
                terminalCount += 1
                if (event.failure.providerId != providerId) {
                    violations += ProviderContractViolation.FAILURE_PROVIDER_MISMATCH
                }
            }
            is ProviderEvent.TextDelta, is ProviderEvent.TextSnapshot -> Unit
        }
    }
    if (terminalCount == 0) violations += ProviderContractViolation.MISSING_TERMINAL
    if (terminalCount > 1) violations += ProviderContractViolation.MULTIPLE_TERMINALS
    return violations.toSet()
}
