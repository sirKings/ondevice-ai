package dev.ondevice.ai.routing

import dev.ondevice.ai.core.ProviderId

/**
 * Local-first routing permissions and limits.
 *
 * Remote execution is denied unless its exact provider identity is in
 * [allowedCloudProviders]. This includes remote token counting and Apple PCC.
 * The allowlist is copied on construction. Providers are attempted at most once
 * per execution; [maxAttempts] bounds the total number of inference attempts.
 */
public class RoutingPolicy(
    allowedCloudProviders: Set<ProviderId> = emptySet(),
    public val maxAttempts: Int = 2,
    public val safetyMarginTokens: Int = 64,
) {
    public val allowedCloudProviders: Set<ProviderId> = allowedCloudProviders.toSet()

    init {
        require(maxAttempts > 0) { "Maximum attempts must be positive" }
        require(safetyMarginTokens >= 0) { "Token safety margin must be non-negative" }
    }
}

/** Permits only on-device inference and on-device token counting. */
public fun localOnly(
    maxAttempts: Int = 2,
    safetyMarginTokens: Int = 64,
): RoutingPolicy =
    RoutingPolicy(
        maxAttempts = maxAttempts,
        safetyMarginTokens = safetyMarginTokens,
    )

/**
 * Prefers registered local providers, then the explicitly permitted cloud providers.
 * Registration order breaks ties within each execution location.
 */
public fun preferLocal(
    allowedCloudProviders: Set<ProviderId> = emptySet(),
    maxAttempts: Int = 2,
    safetyMarginTokens: Int = 64,
): RoutingPolicy =
    RoutingPolicy(
        allowedCloudProviders = allowedCloudProviders,
        maxAttempts = maxAttempts,
        safetyMarginTokens = safetyMarginTokens,
    )
