package dev.ondevice.ai.gemini

/** Bounds memory and accepted network input independently of the model's token budget. */
public class GeminiResponseLimits(
    public val maxLineBytes: Int = 65_536,
    public val maxEventBytes: Int = 262_144,
    public val maxResponseBytes: Long = 8_388_608,
    public val maxOutputCharacters: Int = 1_048_576,
    public val maxCountResponseBytes: Int = 65_536,
) {
    init {
        require(maxLineBytes > 0) { "Line limit must be positive" }
        require(maxEventBytes > 0) { "Event limit must be positive" }
        require(maxResponseBytes > 0) { "Response limit must be positive" }
        require(maxOutputCharacters > 0) { "Output limit must be positive" }
        require(maxCountResponseBytes > 0) { "Count response limit must be positive" }
    }
}
