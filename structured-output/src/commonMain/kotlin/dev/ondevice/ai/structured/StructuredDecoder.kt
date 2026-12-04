package dev.ondevice.ai.structured

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Reads one complete, validated value. Syntax repair never changes an already valid JSON value.
 *
 * This bounded CPU operation runs on the caller's thread. Applications choose its dispatcher;
 * [StructuredAi] performs decoding off the UI thread. Unexpected serializer exceptions propagate.
 */
public fun <T> StructuredSchema<T>.decode(
    text: String,
    options: StructuredDecodingOptions = StructuredDecodingOptions(),
): StructuredDecodeResult<T> {
    var parsed = readStrictJson(text, options.limits)
    var repaired = false
    if (parsed is JsonReadResult.Invalid && parsed.reason == JsonReadFailure.MALFORMED && options.repairSyntax) {
        val candidate = repairJsonSyntax(text, options.limits)
        if (candidate != null) {
            parsed = readStrictJson(candidate, options.limits)
            repaired = parsed is JsonReadResult.Parsed
        }
    }
    val element =
        when (val result = parsed) {
            is JsonReadResult.Parsed -> result.value
            is JsonReadResult.Invalid -> {
                val reason =
                    when (result.reason) {
                        JsonReadFailure.MALFORMED -> StructuredOutputFailureReason.MALFORMED_JSON
                        JsonReadFailure.DUPLICATE_PROPERTY -> StructuredOutputFailureReason.DUPLICATE_PROPERTY
                        JsonReadFailure.LIMIT_EXCEEDED -> StructuredOutputFailureReason.LIMIT_EXCEEDED
                    }
                return StructuredDecodeResult.Failure(reason, emptyList())
            }
        }
    val issues = validate(element, options.limits)
    if (issues.isNotEmpty()) {
        val reason =
            if (issues.any { it.reason == ValidationIssueReason.LIMIT_EXCEEDED }) {
                StructuredOutputFailureReason.LIMIT_EXCEEDED
            } else {
                StructuredOutputFailureReason.SCHEMA_VIOLATION
            }
        return StructuredDecodeResult.Failure(reason, issues)
    }
    return try {
        StructuredDecodeResult.Success(structuredDecodingJson.decodeFromJsonElement(serializer, element), repaired)
    } catch (_: SerializationException) {
        // Serializer diagnostics may contain input values. Do not retain them,
        // their causes, or partial values in the public failure result.
        StructuredDecodeResult.Failure(StructuredOutputFailureReason.DESERIALIZATION_FAILED, emptyList())
    }
}

@OptIn(ExperimentalSerializationApi::class)
private val structuredDecodingJson: Json =
    Json {
        ignoreUnknownKeys = false
        explicitNulls = true
        coerceInputValues = false
        isLenient = false
        allowTrailingComma = false
        allowComments = false
        allowSpecialFloatingPointValues = false
        allowStructuredMapKeys = false
        useArrayPolymorphism = false
        useAlternativeNames = false
        decodeEnumsCaseInsensitive = false
        namingStrategy = null
        exceptionsWithDebugInfo = false
        maxNestingDepth = 128
    }
