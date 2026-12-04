package dev.ondevice.ai.structured

import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.TokenUsage

/** One initial generation and at most three explicit self-corrections on the same provider. */
public class StructuredGenerationOptions(
    public val maxOutputTokens: Int = 256,
    public val maxCorrectionAttempts: Int = 1,
    public val decoding: StructuredDecodingOptions = StructuredDecodingOptions(),
) {
    init {
        require(maxOutputTokens > 0) { "Output token limit must be positive" }
        require(maxCorrectionAttempts in 0..3) { "Correction attempts must be between zero and three" }
    }
}

/** A validated final value. Usage and attempt describe the successful generation, not a sum across corrections. */
public data class StructuredResponse<T>(
    public val value: T,
    public val attempt: InferenceAttempt,
    public val usage: TokenUsage,
    public val correctionAttempts: Int,
    public val repaired: Boolean,
)

public sealed interface StructuredFailure {
    public data class Inference(
        public val error: InferenceFailure,
    ) : StructuredFailure

    public class InvalidOutput(
        public val reason: StructuredOutputFailureReason,
        issues: List<ValidationIssue>,
        public val correctionAttempts: Int,
    ) : StructuredFailure {
        public val issues: List<ValidationIssue> = issues.toList()
    }
}

public sealed interface StructuredResult<out T> {
    public data class Success<T>(
        public val response: StructuredResponse<T>,
    ) : StructuredResult<T>

    public data class Failure(
        public val error: StructuredFailure,
    ) : StructuredResult<Nothing>
}
