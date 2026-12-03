package dev.ondevice.ai.gemini

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TokenUsage
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

internal class GeminiStreamDecoder(
    private val providerId: ProviderId,
    private val limits: GeminiResponseLimits,
    private val json: Json,
) {
    private var finished = false
    private var outputCharacters = 0L
    private var usage = TokenUsage()

    fun accept(data: String): List<ProviderEvent> {
        val body = decodeJsonObject(data, providerId, json)
        val error = optionalObject(body, "error")
        if (error != null) {
            val status = optionalString(error, "status")
            fail(
                when (status) {
                    "UNAUTHENTICATED", "PERMISSION_DENIED" -> FailureReason.AUTHENTICATION_FAILED
                    "RESOURCE_EXHAUSTED" -> FailureReason.RATE_LIMITED
                    "UNAVAILABLE", "INTERNAL" -> FailureReason.UNAVAILABLE
                    "INVALID_ARGUMENT", "NOT_FOUND" -> FailureReason.INVALID_REQUEST
                    else -> FailureReason.PROTOCOL_VIOLATION
                },
            )
        }
        val feedback = optionalObject(body, "promptFeedback")
        val blockReason = feedback?.let { optionalString(it, "blockReason") }
        if (blockReason != null && blockReason != "BLOCK_REASON_UNSPECIFIED") fail(FailureReason.BLOCKED)
        val metadata = optionalObject(body, "usageMetadata")
        if (metadata != null) {
            usage =
                TokenUsage(
                    inputTokens = nonNegativeInt(metadata, "promptTokenCount", providerId) ?: usage.inputTokens,
                    outputTokens = nonNegativeInt(metadata, "candidatesTokenCount", providerId) ?: usage.outputTokens,
                )
        }

        val candidates =
            when (val value = body["candidates"]) {
                null, JsonNull -> emptyList()
                is JsonArray -> value
                else -> fail(FailureReason.PROTOCOL_VIOLATION)
            }
        if (candidates.isEmpty()) return emptyList()
        if (finished || candidates.size != 1) fail(FailureReason.PROTOCOL_VIOLATION)
        val candidate = candidates.single() as? JsonObject ?: fail(FailureReason.PROTOCOL_VIOLATION)
        val index = nonNegativeInt(candidate, "index", providerId)
        if (index != null && index != 0) fail(FailureReason.PROTOCOL_VIOLATION)

        val finish = optionalString(candidate, "finishReason")
        when (finish) {
            null, "", "FINISH_REASON_UNSPECIFIED" -> Unit
            "STOP" -> finished = true
            "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII",
            "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION", "ESCALATION",
            "PUP_LIMITED_DISABLED",
            -> fail(FailureReason.BLOCKED)
            else -> fail(FailureReason.INVALID_OUTPUT)
        }

        val content = optionalObject(candidate, "content") ?: return emptyList()
        val parts =
            when (val value = content["parts"]) {
                null, JsonNull -> emptyList()
                is JsonArray -> value
                else -> fail(FailureReason.PROTOCOL_VIOLATION)
            }
        val text =
            buildString {
                for (value in parts) {
                    val part = value as? JsonObject ?: fail(FailureReason.PROTOCOL_VIOLATION)
                    val thought =
                        when (val flag = part["thought"]) {
                            null, JsonNull -> false
                            is JsonPrimitive ->
                                if (!flag.isString) {
                                    flag.booleanOrNull ?: fail(FailureReason.PROTOCOL_VIOLATION)
                                } else {
                                    fail(FailureReason.PROTOCOL_VIOLATION)
                                }
                            else -> fail(FailureReason.PROTOCOL_VIOLATION)
                        }
                    val partText = optionalString(part, "text") ?: fail(FailureReason.INVALID_OUTPUT)
                    if (!thought) append(partText)
                }
            }
        outputCharacters += text.length
        if (outputCharacters > limits.maxOutputCharacters) fail(FailureReason.PROTOCOL_VIOLATION)
        return if (text.isEmpty()) emptyList() else listOf(ProviderEvent.TextDelta(text))
    }

    fun complete(): ProviderEvent.Completed {
        if (!finished) fail(FailureReason.PROTOCOL_VIOLATION)
        return ProviderEvent.Completed(usage)
    }

    private fun optionalObject(
        body: JsonObject,
        key: String,
    ): JsonObject? =
        when (val value = body[key]) {
            null, JsonNull -> null
            is JsonObject -> value
            else -> fail(FailureReason.PROTOCOL_VIOLATION)
        }

    private fun optionalString(
        body: JsonObject,
        key: String,
    ): String? =
        when (val value = body[key]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (value.isString) value.content else fail(FailureReason.PROTOCOL_VIOLATION)
            else -> fail(FailureReason.PROTOCOL_VIOLATION)
        }

    private fun fail(reason: FailureReason): Nothing = throw ProviderException(ProviderFailure(providerId, reason))
}

internal fun decodeJsonObject(
    text: String,
    providerId: ProviderId,
    json: Json,
): JsonObject {
    val parsed =
        try {
            json.parseToJsonElement(text)
        } catch (_: SerializationException) {
            throw ProviderException(ProviderFailure(providerId, FailureReason.PROTOCOL_VIOLATION))
        }
    return parsed as? JsonObject
        ?: throw ProviderException(ProviderFailure(providerId, FailureReason.PROTOCOL_VIOLATION))
}

internal fun nonNegativeInt(
    body: JsonObject,
    key: String,
    providerId: ProviderId,
): Int? =
    when (val value = body[key]) {
        null, JsonNull -> null
        is JsonPrimitive ->
            if (!value.isString && value.intOrNull != null && value.intOrNull!! >= 0) {
                value.intOrNull
            } else {
                throw ProviderException(ProviderFailure(providerId, FailureReason.PROTOCOL_VIOLATION))
            }
        else -> throw ProviderException(ProviderFailure(providerId, FailureReason.PROTOCOL_VIOLATION))
    }
