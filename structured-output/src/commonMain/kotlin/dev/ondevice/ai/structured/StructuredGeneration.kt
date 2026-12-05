package dev.ondevice.ai.structured

import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.TokenUsage

public enum class StructuredGenerationMode {
    VALIDATED_PROMPT,

    /** Requires compatible native constraints; unsupported providers are excluded before counting. */
    NATIVE_REQUIRED,
}

/** One initial generation and at most three explicit self-corrections on the same provider. */
public class StructuredGenerationOptions private constructor(
    public val maxOutputTokens: Int,
    public val maxCorrectionAttempts: Int,
    public val decoding: StructuredDecodingOptions,
    public val mode: StructuredGenerationMode,
) {
    /** Retains the original JVM no-argument constructor as well as Kotlin defaults. */
    public constructor() : this(256, 1, StructuredDecodingOptions(), StructuredGenerationMode.VALIDATED_PROMPT)

    /** Preserves the original prompt-generation constructor. */
    public constructor(
        maxOutputTokens: Int = 256,
        maxCorrectionAttempts: Int = 1,
        decoding: StructuredDecodingOptions = StructuredDecodingOptions(),
    ) : this(maxOutputTokens, maxCorrectionAttempts, decoding, StructuredGenerationMode.VALIDATED_PROMPT)

    public constructor(
        mode: StructuredGenerationMode,
        maxOutputTokens: Int = 256,
        maxCorrectionAttempts: Int = 1,
        decoding: StructuredDecodingOptions = StructuredDecodingOptions(),
    ) : this(maxOutputTokens, maxCorrectionAttempts, decoding, mode)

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
