package dev.ondevice.ai.litert

import dev.ondevice.ai.core.FailureReason
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun iosLiteRtUtf8(
    text: String,
    reason: FailureReason,
): ByteArray =
    try {
        text.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: Throwable) {
        iosLiteRtFail(reason)
    }

internal fun iosLiteRtUserMessage(prompt: String): String {
    if (prompt.isBlank() || '\u0000' in prompt || iosLiteRtUtf8(prompt, FailureReason.INVALID_REQUEST).size > 4 * 1_024 * 1_024) {
        iosLiteRtFail(FailureReason.INVALID_REQUEST)
    }
    return buildJsonObject {
        put("role", "user")
        put(
            "content",
            JsonArray(
                listOf(
                    buildJsonObject {
                        put("type", "text")
                        put("text", prompt)
                    },
                ),
            ),
        )
    }.toString()
}

internal fun iosLiteRtSchema(schemaJson: String?) {
    if (schemaJson == null) return
    if (schemaJson.length > 32_768 ||
        '\u0000' in schemaJson ||
        iosLiteRtUtf8(schemaJson, FailureReason.INVALID_REQUEST).size > 131_072
    ) {
        iosLiteRtFail(FailureReason.INVALID_REQUEST)
    }
    if (parseBoundedJson(schemaJson, FailureReason.INVALID_REQUEST) !is JsonObject) {
        iosLiteRtFail(FailureReason.INVALID_REQUEST)
    }
}

internal fun iosLiteRtTextDelta(json: String): String {
    if (iosLiteRtUtf8(json, FailureReason.PROTOCOL_VIOLATION).size > 1_024 * 1_024) {
        iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
    }
    val message =
        parseBoundedJson(json, FailureReason.PROTOCOL_VIOLATION) as? JsonObject
            ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
    message["role"]?.let {
        if (it !is JsonPrimitive || !it.isString || it.content !in setOf("assistant", "model")) {
            iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
        }
    }
    message["tool_calls"]?.let {
        if (it !is JsonArray || it.isNotEmpty()) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
    }
    message["channels"]?.let {
        if (it !is JsonObject || it.values.any { value -> value !is JsonPrimitive || !value.isString }) {
            iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
        }
    }
    val raw = message["content"]
    if (raw == null && message["channels"] != null) return ""
    val content = raw as? JsonArray ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
    return buildString {
        content.forEach { item ->
            val value = item as? JsonObject ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
            val type = value["type"] as? JsonPrimitive
            val text = value["text"] as? JsonPrimitive
            if (type?.isString != true || type.content != "text" || text?.isString != true) {
                iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
            }
            iosLiteRtUtf8(text.content, FailureReason.PROTOCOL_VIOLATION)
            append(text.content)
        }
    }
}

private fun parseBoundedJson(
    text: String,
    reason: FailureReason,
): kotlinx.serialization.json.JsonElement {
    // Bound nesting before recursive JSON parsing, including direct backend calls.
    var depth = 0
    var nodes = 0
    var quoted = false
    var escaped = false
    for (character in text) {
        if (quoted) {
            when {
                escaped -> escaped = false
                character == '\\' -> escaped = true
                character == '"' -> quoted = false
            }
        } else {
            when (character) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > 64 || ++nodes > 8_192) iosLiteRtFail(reason)
                '}', ']' -> if (--depth < 0) iosLiteRtFail(reason)
                ',' -> if (++nodes > 8_192) iosLiteRtFail(reason)
            }
        }
    }
    return try {
        Json.parseToJsonElement(text)
    } catch (_: Throwable) {
        iosLiteRtFail(reason)
    }
}
