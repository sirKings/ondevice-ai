package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.ProviderFailure

public class ChatOptions(
    public val maxOutputTokens: Int = 256,
    public val maxResponseCharacters: Int = 262_144,
    public val eventBufferCapacity: Int = 16,
) {
    init {
        require(maxOutputTokens > 0) { "Output token limit must be positive" }
        require(maxResponseCharacters in 1..262_144) { "Response size is outside the supported range" }
        require(eventBufferCapacity in 1..256) { "Event buffer capacity must be between one and 256" }
    }
}

/** Completion means a complete canonical turn is committed to the configured store. Replays return that stored turn. */
public data class ChatResponse(
    public val turn: ChatTurn,
    public val version: SessionVersion,
    public val context: ContextSelection?,
    public val replayed: Boolean,
)

public sealed interface ChatEvent {
    public data class AttemptStarted(
        public val attempt: InferenceAttempt,
    ) : ChatEvent

    public data class TextUpdated(
        public val attempt: InferenceAttempt,
        public val text: String,
    ) : ChatEvent

    public data class AttemptFailed(
        public val attempt: InferenceAttempt,
        public val failure: ProviderFailure,
        public val willFallback: Boolean,
    ) : ChatEvent

    public data class Completed(
        public val response: ChatResponse,
    ) : ChatEvent

    public data class Failed(
        public val error: SessionFailure,
    ) : ChatEvent
}
