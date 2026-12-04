package dev.ondevice.ai.structured

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

internal sealed interface JsonReadResult {
    data class Parsed(
        val value: JsonElement,
    ) : JsonReadResult

    data class Invalid(
        val reason: JsonReadFailure,
    ) : JsonReadResult
}

internal enum class JsonReadFailure {
    MALFORMED,
    DUPLICATE_PROPERTY,
    LIMIT_EXCEEDED,
}

/** Reads one RFC 8259 value without accepting duplicate decoded object keys. */
internal fun readStrictJson(
    text: String,
    limits: StructuredOutputLimits,
): JsonReadResult = StrictJsonReader(text, limits).read()

private class StrictJsonReader(
    private val text: String,
    private val limits: StructuredOutputLimits,
) {
    private var position = 0
    private var nodes = 0
    private var failure: JsonReadFailure? = null

    fun read(): JsonReadResult {
        if (text.length > limits.maxCharacters) return JsonReadResult.Invalid(JsonReadFailure.LIMIT_EXCEEDED)
        skipWhitespace()
        val value = readValue(depth = 1) ?: return JsonReadResult.Invalid(checkNotNull(failure))
        skipWhitespace()
        return if (position == text.length) JsonReadResult.Parsed(value) else JsonReadResult.Invalid(JsonReadFailure.MALFORMED)
    }

    private fun readValue(depth: Int): JsonElement? {
        // Check before allocating a container or primitive. Keys belong to their
        // object node; root depth is one and child values increase depth by one.
        if (depth > limits.maxDepth || nodes >= limits.maxNodes) return fail(JsonReadFailure.LIMIT_EXCEEDED)
        nodes++
        if (position == text.length) return fail(JsonReadFailure.MALFORMED)
        return when (text[position]) {
            '{' -> readObject(depth)
            '[' -> readArray(depth)
            '"' -> readString()?.let(::JsonPrimitive)
            't' -> readLiteral("true", JsonPrimitive(true))
            'f' -> readLiteral("false", JsonPrimitive(false))
            'n' -> readLiteral("null", JsonNull)
            '-', in '0'..'9' -> readNumber()
            else -> fail(JsonReadFailure.MALFORMED)
        }
    }

    private fun readObject(depth: Int): JsonObject? {
        position++
        skipWhitespace()
        val values = linkedMapOf<String, JsonElement>()
        if (consume('}')) return JsonObject(values)
        while (position < text.length) {
            if (text[position] != '"') return fail(JsonReadFailure.MALFORMED)
            val key = readString() ?: return null
            if (values.containsKey(key)) return fail(JsonReadFailure.DUPLICATE_PROPERTY)
            skipWhitespace()
            if (!consume(':')) return fail(JsonReadFailure.MALFORMED)
            skipWhitespace()
            val value = readValue(depth + 1) ?: return null
            values[key] = value
            skipWhitespace()
            if (consume('}')) return JsonObject(values)
            if (!consume(',')) return fail(JsonReadFailure.MALFORMED)
            skipWhitespace()
        }
        return fail(JsonReadFailure.MALFORMED)
    }

    private fun readArray(depth: Int): JsonArray? {
        position++
        skipWhitespace()
        val values = mutableListOf<JsonElement>()
        if (consume(']')) return JsonArray(values)
        while (position < text.length) {
            val value = readValue(depth + 1) ?: return null
            values += value
            skipWhitespace()
            if (consume(']')) return JsonArray(values)
            if (!consume(',')) return fail(JsonReadFailure.MALFORMED)
            skipWhitespace()
        }
        return fail(JsonReadFailure.MALFORMED)
    }

    private fun readString(): String? {
        position++ // The caller already checked the opening quote.
        val result = StringBuilder()
        var highSurrogate: Char? = null
        while (position < text.length) {
            val raw = text[position++]
            if (raw == '"') {
                return if (highSurrogate == null) result.toString() else fail(JsonReadFailure.MALFORMED)
            }
            if (raw < ' ') return fail(JsonReadFailure.MALFORMED)
            val decoded = if (raw == '\\') readEscape() ?: return null else raw
            val pending = highSurrogate
            when {
                pending != null -> {
                    if (!decoded.isLowSurrogate()) return fail(JsonReadFailure.MALFORMED)
                    result.append(pending).append(decoded)
                    highSurrogate = null
                }
                decoded.isHighSurrogate() -> highSurrogate = decoded
                decoded.isLowSurrogate() -> return fail(JsonReadFailure.MALFORMED)
                else -> result.append(decoded)
            }
        }
        return fail(JsonReadFailure.MALFORMED)
    }

    private fun readEscape(): Char? {
        if (position == text.length) return fail(JsonReadFailure.MALFORMED)
        return when (val escaped = text[position++]) {
            '"', '\\', '/' -> escaped
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> readHexCodeUnit()
            else -> fail(JsonReadFailure.MALFORMED)
        }
    }

    private fun readHexCodeUnit(): Char? {
        if (text.length - position < 4) return fail(JsonReadFailure.MALFORMED)
        var value = 0
        repeat(4) {
            val digit =
                when (val character = text[position++]) {
                    in '0'..'9' -> character.code - '0'.code
                    in 'a'..'f' -> character.code - 'a'.code + 10
                    in 'A'..'F' -> character.code - 'A'.code + 10
                    else -> return fail(JsonReadFailure.MALFORMED)
                }
            value = value * 16 + digit
        }
        return value.toChar()
    }

    private fun readLiteral(
        literal: String,
        value: JsonElement,
    ): JsonElement? {
        if (!text.startsWith(literal, position)) return fail(JsonReadFailure.MALFORMED)
        position += literal.length
        return value
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun readNumber(): JsonElement? {
        val start = position
        consume('-')
        if (!consume('0')) {
            if (position == text.length || text[position] !in '1'..'9') return fail(JsonReadFailure.MALFORMED)
            position++
            consumeDigits()
        }
        if (consume('.')) {
            if (!consumeDigits()) return fail(JsonReadFailure.MALFORMED)
        }
        if (position < text.length && (text[position] == 'e' || text[position] == 'E')) {
            position++
            if (position < text.length && (text[position] == '+' || text[position] == '-')) position++
            if (!consumeDigits()) return fail(JsonReadFailure.MALFORMED)
        }
        // Preserve arbitrarily large integer/exponent spellings without Double
        // conversion. Only the validated number token reaches this raw constructor.
        return JsonUnquotedLiteral(text.substring(start, position))
    }

    private fun consumeDigits(): Boolean {
        val start = position
        while (position < text.length && text[position] in '0'..'9') position++
        return position > start
    }

    private fun skipWhitespace() {
        while (position < text.length && isJsonWhitespace(text[position])) position++
    }

    private fun consume(character: Char): Boolean {
        if (position < text.length && text[position] == character) {
            position++
            return true
        }
        return false
    }

    private fun fail(reason: JsonReadFailure): Nothing? {
        check(failure == null || failure == reason)
        failure = reason
        return null
    }
}

internal fun isJsonWhitespace(character: Char): Boolean = character == ' ' || character == '\t' || character == '\r' || character == '\n'
