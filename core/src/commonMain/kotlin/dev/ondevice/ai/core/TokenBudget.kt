package dev.ondevice.ai.core

/** Shared arithmetic for fully rendered input, output reserve, and framing safety margin. */
public object TokenBudget {
    /** Uses widened arithmetic to reject oversized requests without integer overflow. */
    public fun fits(
        inputTokens: Int,
        outputTokens: Int,
        contextWindowTokens: Int,
        safetyMarginTokens: Int = 64,
    ): Boolean {
        require(inputTokens >= 0) { "Input tokens must be non-negative" }
        require(outputTokens > 0) { "Output tokens must be positive" }
        require(contextWindowTokens > 0) { "Context capacity must be positive" }
        require(safetyMarginTokens >= 0) { "Safety margin must be non-negative" }
        return inputTokens.toLong() + outputTokens + safetyMarginTokens <= contextWindowTokens.toLong()
    }
}
