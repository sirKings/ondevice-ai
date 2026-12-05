package dev.ondevice.ai.core

/** Immutable input for the initial text-generation API. */
public class GenerationRequest private constructor(
    public val prompt: String,
    public val maxOutputTokens: Int,
    requiredCapabilities: Set<Capability>,
    public val outputConstraint: JsonOutputConstraint?,
) {
    public constructor(
        prompt: String,
        maxOutputTokens: Int = 256,
        requiredCapabilities: Set<Capability> = setOf(Capability.TEXT_GENERATION),
    ) : this(prompt, maxOutputTokens, requiredCapabilities, null)

    public constructor(
        prompt: String,
        outputConstraint: JsonOutputConstraint,
        maxOutputTokens: Int = 256,
        requiredCapabilities: Set<Capability> = setOf(Capability.TEXT_GENERATION),
    ) : this(prompt, maxOutputTokens, requiredCapabilities, outputConstraint)

    public val requiredCapabilities: Set<Capability> =
        requiredCapabilities.toSet() + Capability.TEXT_GENERATION +
            if (outputConstraint != null) setOf(Capability.STRUCTURED_OUTPUT) else emptySet()

    init {
        require(prompt.isNotBlank()) { "Prompt must not be blank" }
        require(maxOutputTokens > 0) { "Output token reserve must be positive" }
    }
}

/** Expected operational failure categories. Only transient categories permit fallback. */
public enum class FailureReason {
    UNAVAILABLE,
    NETWORK,
    RATE_LIMITED,
    QUOTA_EXHAUSTED,
    AUTHENTICATION_FAILED,
    BLOCKED,
    INVALID_OUTPUT,
    CONTEXT_EXCEEDED,
    INVALID_REQUEST,
    PROTOCOL_VIOLATION,
}

/** A safe operational failure description containing no prompt or provider exception text. */
public data class ProviderFailure(
    public val providerId: ProviderId,
    public val reason: FailureReason,
) {
    public val permitsFallback: Boolean
        get() =
            reason == FailureReason.UNAVAILABLE ||
                reason == FailureReason.NETWORK ||
                reason == FailureReason.RATE_LIMITED ||
                reason == FailureReason.QUOTA_EXHAUSTED
}

/** Adapters may throw this for expected errors during status, counting, or generation. */
public class ProviderException(
    public val failure: ProviderFailure,
) : Exception("Provider ${failure.providerId.value}: ${failure.reason}")

/** Why routing excluded a provider before inference. */
public enum class RejectionReason {
    REMOTE_NOT_ALLOWED,
    UNAVAILABLE,
    MISSING_CAPABILITY,
    CONTEXT_EXCEEDED,
    TOKEN_COUNT_FAILED,
    OUTPUT_LIMIT_EXCEEDED,
    CONSTRAINT_UNSUPPORTED,
}

/** Content-free explanation of a routing exclusion. */
public data class ProviderRejection(
    public val providerId: ProviderId,
    public val reason: RejectionReason,
)

/** Terminal request failure, independent of any provider SDK. */
public sealed interface InferenceFailure {
    public class NoEligibleProvider(
        rejections: List<ProviderRejection>,
    ) : InferenceFailure {
        public val rejections: List<ProviderRejection> = rejections.toList()
    }

    public data class Provider(
        public val failure: ProviderFailure,
    ) : InferenceFailure
}

/** Domain result for expected failures. Coroutine cancellation and programming errors propagate. */
public sealed interface InferenceResult<out T> {
    public data class Success<T>(
        public val value: T,
    ) : InferenceResult<T>

    public data class Failure(
        public val error: InferenceFailure,
    ) : InferenceResult<Nothing>
}

/** Identifies one execution and its one-based provider attempt. */
public data class InferenceAttempt(
    public val requestId: String,
    public val number: Int,
    public val provider: ProviderDescriptor,
) {
    init {
        require(requestId.isNotBlank()) { "Request identity must not be blank" }
        require(number > 0) { "Attempt number must be positive" }
    }
}

/** Completed text and the attempt that produced it. */
public data class TextResponse(
    public val text: String,
    public val attempt: InferenceAttempt,
    public val usage: TokenUsage = TokenUsage(),
)

/**
 * Normalized execution events. [TextUpdated] always carries the entire current text.
 * Exactly one [Completed] or [Failed] is emitted unless collection is cancelled or a
 * programming error propagates. Retrying after visible text is not automatic.
 */
public sealed interface InferenceEvent {
    public data class AttemptStarted(
        public val attempt: InferenceAttempt,
    ) : InferenceEvent

    public data class TextUpdated(
        public val attempt: InferenceAttempt,
        public val text: String,
    ) : InferenceEvent

    public data class AttemptFailed(
        public val attempt: InferenceAttempt,
        public val failure: ProviderFailure,
        public val willFallback: Boolean,
    ) : InferenceEvent

    public data class Completed(
        public val response: TextResponse,
    ) : InferenceEvent

    public data class Failed(
        public val requestId: String,
        public val error: InferenceFailure,
    ) : InferenceEvent
}
