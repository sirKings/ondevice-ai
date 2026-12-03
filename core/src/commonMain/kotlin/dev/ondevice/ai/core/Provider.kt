package dev.ondevice.ai.core

import kotlinx.coroutines.flow.Flow

/** An extensible provider identity. An identity must describe one execution destination. */
public data class ProviderId(
    public val value: String,
) {
    init {
        require(value.isNotBlank()) { "Provider identity must not be blank" }
    }
}

/** Where inference and token counting execute. PCC is [REMOTE]. */
public enum class ExecutionLocation {
    ON_DEVICE,
    REMOTE,
}

/** Stable routing metadata. Do not change the destination behind an identity. */
public data class ProviderDescriptor(
    public val id: ProviderId,
    public val location: ExecutionLocation,
)

/** Features a provider can explicitly advertise. */
public enum class Capability {
    TEXT_GENERATION,
    STREAMING,
    STRUCTURED_OUTPUT,
    EMBEDDINGS,
}

/**
 * A model's independent context and output limits. [features] is copied on construction.
 * The output limit is a per-response cap, separate from the combined context budget.
 */
public class ProviderCapabilities {
    public val contextWindowTokens: Int

    public val maxOutputTokens: Int

    public val features: Set<Capability>

    /** Preserves the original constructor, with output capacity equal to context capacity. */
    public constructor(
        contextWindowTokens: Int,
        features: Set<Capability> = setOf(Capability.TEXT_GENERATION, Capability.STREAMING),
    ) : this(contextWindowTokens, maxOutputTokens = contextWindowTokens, features = features)

    /** Declares an explicit positive output cap no larger than the context capacity. */
    public constructor(
        contextWindowTokens: Int,
        maxOutputTokens: Int,
        features: Set<Capability> = setOf(Capability.TEXT_GENERATION, Capability.STREAMING),
    ) {
        require(contextWindowTokens > 0) { "Context capacity must be positive" }
        require(maxOutputTokens > 0) { "Output capacity must be positive" }
        require(maxOutputTokens <= contextWindowTokens) { "Output capacity must not exceed context capacity" }
        this.contextWindowTokens = contextWindowTokens
        this.maxOutputTokens = maxOutputTokens
        this.features = features.toSet()
    }
}

/** Why a currently installed provider cannot execute. */
public enum class UnavailableReason {
    MODEL_NOT_READY,
    UNSUPPORTED_DEVICE,
    MISSING_ENTITLEMENT,
    QUOTA_EXHAUSTED,
    BACKGROUND_RESTRICTED,
    RESOURCE_LIMITED,
    OFFLINE,
    OTHER,
}

/** Availability is a snapshot, not a reservation of execution capacity. */
public sealed interface ProviderAvailability {
    public data object Available : ProviderAvailability

    public data class Unavailable(
        public val reason: UnavailableReason,
    ) : ProviderAvailability
}

/** The current availability and capabilities of a provider. */
public data class ProviderStatus(
    public val availability: ProviderAvailability,
    public val capabilities: ProviderCapabilities,
)

/** Whether a token count is exact or an approximation. */
public enum class TokenAccuracy {
    EXACT,
    ESTIMATED,
}

/** Token count of the complete provider-rendered input, including its framing. */
public data class TokenCount(
    public val tokens: Int,
    public val accuracy: TokenAccuracy = TokenAccuracy.ESTIMATED,
) {
    init {
        require(tokens >= 0) { "Token count must be non-negative" }
    }
}

/** Provider-reported usage. Null means unavailable; stream chunks are not tokens. */
public data class TokenUsage(
    public val inputTokens: Int? = null,
    public val outputTokens: Int? = null,
) {
    init {
        require(inputTokens == null || inputTokens >= 0) { "Input usage must be non-negative" }
        require(outputTokens == null || outputTokens >= 0) { "Output usage must be non-negative" }
    }
}

/**
 * Backend boundary implemented by native or remote integrations.
 *
 * Status must be a content-free probe. [countTokens] can transmit the request for remote
 * providers and must only be called after routing authorization. [stream] is cold, emits
 * exactly one terminal event, cooperates with cancellation and releases its resources
 * on cancellation or completion. Expected operational errors use [ProviderException]
 * or [ProviderEvent.Failed]. Unexpected programming errors propagate to the caller.
 */
public interface InferenceProvider {
    public val descriptor: ProviderDescriptor

    public suspend fun status(): ProviderStatus

    public suspend fun countTokens(request: GenerationRequest): TokenCount

    public fun stream(request: GenerationRequest): Flow<ProviderEvent>
}

/** Raw provider events. Snapshots replace previous text; deltas append to it. */
public sealed interface ProviderEvent {
    public data class TextDelta(
        public val text: String,
    ) : ProviderEvent

    public data class TextSnapshot(
        public val text: String,
    ) : ProviderEvent

    public data class Completed(
        public val usage: TokenUsage = TokenUsage(),
    ) : ProviderEvent

    public data class Failed(
        public val failure: ProviderFailure,
    ) : ProviderEvent
}
