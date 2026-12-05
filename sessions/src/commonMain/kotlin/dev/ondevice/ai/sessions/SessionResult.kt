package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.InferenceFailure

public sealed interface SessionFailure {
    public data object NotFound : SessionFailure

    public data object AlreadyExists : SessionFailure

    public data class Conflict(
        public val currentVersion: SessionVersion?,
    ) : SessionFailure

    public data class Inference(
        public val error: InferenceFailure,
    ) : SessionFailure

    public data class Storage(
        public val reason: SessionStorageFailureReason,
    ) : SessionFailure

    public data object InvalidOutput : SessionFailure

    public data object OutputLimit : SessionFailure

    public data object HistoryLimit : SessionFailure

    public data object IdempotencyConflict : SessionFailure

    public data object SlowConsumer : SessionFailure
}

public sealed interface SessionResult<out T> {
    public data class Success<T>(
        public val value: T,
    ) : SessionResult<T>

    public data class Failure(
        public val error: SessionFailure,
    ) : SessionResult<Nothing>
}

public class CompressionOptions(
    public val keepRecentTurns: Int = 4,
    public val maxTurnsPerPass: Int = 8,
    public val maxOutputTokens: Int = 256,
    public val maxOutputCharacters: Int = 8_192,
    public val maxInputCharacters: Int = 65_536,
    public val maxCountAttempts: Int = 8,
    public val safetyMarginTokens: Int = 64,
    public val summarizerVersion: String = "local-memory-v1",
) {
    init {
        require(keepRecentTurns in 0..10_000 && maxTurnsPerPass in 1..256) { "Compression turn limits are invalid" }
        require(maxOutputTokens > 0 && maxOutputCharacters in 1..32_768) { "Compression output limits are invalid" }
        require(
            maxInputCharacters in 1..262_144 && maxCountAttempts in 1..32 && safetyMarginTokens >= 0,
        ) { "Compression input limits are invalid" }
        requireIdentifier(summarizerVersion)
    }
}
