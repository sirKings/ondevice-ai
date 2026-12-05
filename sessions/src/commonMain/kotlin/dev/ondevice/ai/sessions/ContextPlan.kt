package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.TokenCount

public class ContextOptions(
    public val maxCountAttempts: Int = 8,
    public val maxCandidateCharacters: Int = 262_144,
) {
    init {
        require(maxCountAttempts in 2..32) { "Context counting attempts must be between two and 32" }
        require(maxCandidateCharacters in 1..8_388_608) { "Context character budget is outside the supported range" }
    }
}

/** Content-free context-selection metadata; all source turns remain in storage. */
public data class ContextSelection(
    public val firstRetainedSequence: Long?,
    public val retainedTurnCount: Int,
    public val omittedTurnCount: Int,
    public val summaryUsed: Boolean,
    public val countAttempts: Int,
    public val inputTokens: TokenCount,
)

public class ContextPlan(
    public val request: GenerationRequest,
    public val selection: ContextSelection,
)

public sealed interface ContextPlanResult {
    public data class Fitted(
        public val plan: ContextPlan,
    ) : ContextPlanResult

    public data object TooLarge : ContextPlanResult
}

/** Counter must belong to a provider already authorized by routing. It receives the complete rendered prompt. */
public interface ContextPlanner {
    public suspend fun plan(
        snapshot: SessionSnapshot,
        userText: String,
        maxOutputTokens: Int,
        capabilities: ProviderCapabilities,
        safetyMarginTokens: Int,
        counter: suspend (GenerationRequest) -> TokenCount,
    ): ContextPlanResult
}
