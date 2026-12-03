package dev.ondevice.ai.gemini

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Reads bounded UTF-8 lines without depending on transport chunk or code-point boundaries. */
internal suspend fun readSse(
    channel: ByteReadChannel,
    limits: GeminiResponseLimits,
    providerId: ProviderId,
    onData: suspend (String) -> Unit,
) {
    val line = ArrayList<Byte>(minOf(limits.maxLineBytes, 4_096))
    val data = StringBuilder()
    var eventBytes = 0L
    var dataLines = 0
    var totalBytes = 0L
    var firstLine = true
    var previousWasCr = false
    val buffer = ByteArray(4_096)

    fun fail(): Nothing = throw ProviderException(ProviderFailure(providerId, FailureReason.PROTOCOL_VIOLATION))

    suspend fun dispatch() {
        if (dataLines > 0) onData(data.toString())
        data.clear()
        dataLines = 0
        eventBytes = 0
    }

    suspend fun finishLine() {
        var text = decodeUtf8(line.toByteArray(), providerId)
        if (firstLine) {
            text = text.removePrefix("\uFEFF")
            firstLine = false
        }
        line.clear()
        if (text.isEmpty()) {
            dispatch()
            return
        }
        if (text.startsWith(':')) return
        val separator = text.indexOf(':')
        val name = if (separator < 0) text else text.substring(0, separator)
        if (name != "data") return
        var value = if (separator < 0) "" else text.substring(separator + 1)
        if (value.startsWith(' ')) value = value.substring(1)
        eventBytes += value.encodeToByteArray().size + if (dataLines > 0) 1 else 0
        if (eventBytes > limits.maxEventBytes) fail()
        if (dataLines > 0) data.append('\n')
        data.append(value)
        dataLines++
    }

    while (true) {
        currentCoroutineContext().ensureActive()
        val read = channel.readAvailable(buffer)
        if (read == -1) break
        totalBytes += read
        if (totalBytes > limits.maxResponseBytes) fail()
        for (index in 0 until read) {
            val byte = buffer[index]
            if (byte == 10.toByte() && previousWasCr) {
                previousWasCr = false
                continue
            }
            previousWasCr = byte == 13.toByte()
            if (byte == 10.toByte() || byte == 13.toByte()) {
                finishLine()
            } else {
                if (line.size == limits.maxLineBytes) fail()
                line.add(byte)
            }
        }
    }
    if (line.isNotEmpty()) finishLine()
    dispatch()
}

internal fun decodeUtf8(
    bytes: ByteArray,
    providerId: ProviderId,
): String =
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        throw ProviderException(ProviderFailure(providerId, FailureReason.PROTOCOL_VIOLATION))
    }
