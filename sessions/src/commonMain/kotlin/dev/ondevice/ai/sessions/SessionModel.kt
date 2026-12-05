package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.ProviderDescriptor
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.use

public data class SessionId(
    public val value: String,
) {
    init {
        requireIdentifier(value)
    }
}

public data class ChatTurnId(
    public val value: String,
) {
    init {
        requireIdentifier(value)
    }
}

/** Generation prevents stale writes after deletion and recreation of the same session ID. */
public data class SessionVersion(
    public val generation: String,
    public val revision: Long,
) {
    init {
        requireIdentifier(generation)
        require(revision >= 0) { "Session revision must be non-negative" }
    }
}

/** Canonical source history contains only complete turns. No pending or partial response is persisted. */
public class ChatTurn(
    public val id: ChatTurnId,
    public val sequence: Long,
    public val userText: String,
    public val assistantText: String,
    public val attempt: InferenceAttempt,
    public val inputTokens: Int? = null,
    public val outputTokens: Int? = null,
) {
    init {
        require(sequence in 1..10_000) { "Turn sequence is outside the supported history limit" }
        require(userText.isNotBlank()) { "User text must not be blank" }
        requireSessionText(userText, 65_536)
        requireSessionText(assistantText, 262_144)
        requireIdentifier(attempt.requestId, 256)
        requireIdentifier(attempt.provider.id.value, 256)
        require(inputTokens == null || inputTokens >= 0) { "Input usage must be non-negative" }
        require(outputTokens == null || outputTokens >= 0) { "Output usage must be non-negative" }
    }
}

/** Unverified derived memory. Coverage and provenance are supplied by the library, never by model output. */
public class SessionSummary(
    public val text: String,
    public val coveredThrough: Long,
    public val sourceVersion: SessionVersion,
    public val sourceDigest: String,
    public val provider: ProviderDescriptor,
    public val summarizerVersion: String,
    public val previousSummarySourceVersion: SessionVersion? = null,
) {
    init {
        require(text.isNotBlank()) { "Summary text must not be blank" }
        requireSessionText(text, 32_768)
        require(coveredThrough in 1..10_000) { "Summary coverage must be positive and bounded" }
        require(sourceDigest.length == 64 && sourceDigest.all { it in '0'..'9' || it in 'a'..'f' }) { "Summary digest must be SHA-256" }
        require(provider.location == ExecutionLocation.ON_DEVICE) { "Session compression must execute on-device" }
        requireIdentifier(provider.id.value, 256)
        requireIdentifier(summarizerVersion)
        previousSummarySourceVersion?.let {
            require(it.generation == sourceVersion.generation && it.revision < sourceVersion.revision) { "Summary lineage is invalid" }
        }
    }
}

/** A consistent immutable snapshot. Source history is retained even when context or summaries omit it. */
public class SessionSnapshot(
    public val id: SessionId,
    public val version: SessionVersion,
    public val instructions: String,
    turns: List<ChatTurn> = emptyList(),
    public val summary: SessionSummary? = null,
) {
    public val turns: List<ChatTurn> = turns.toList()

    init {
        requireSessionText(instructions, 32_768)
        require(this.turns.size <= 10_000) { "Session history exceeds the turn limit" }
        require(version.revision >= this.turns.size) { "Session revision precedes its source history" }
        val ids = mutableSetOf<ChatTurnId>()
        var characters = instructions.length.toLong()
        for ((index, turn) in this.turns.withIndex()) {
            require(turn.sequence == index.toLong() + 1 && ids.add(turn.id)) { "Session turns must be consecutive and unique" }
            characters += turn.userText.length.toLong() + turn.assistantText.length
        }
        require(characters <= 8_388_608) { "Session history exceeds the character limit" }
        summary?.let {
            require(it.coveredThrough <= this.turns.size) { "Summary covers missing source turns" }
            require(
                it.sourceVersion.generation == version.generation && it.sourceVersion.revision < version.revision,
            ) { "Summary version is invalid" }
            require(it.sourceDigest == sessionSourceDigest(id, version.generation, this.turns, it.coveredThrough)) {
                "Summary source does not match history"
            }
        }
    }

    /** Pure mutation helper shared by store implementations; durable writes still require version CAS. */
    public fun appending(turn: ChatTurn): SessionSnapshot {
        require(version.revision < Long.MAX_VALUE) { "Session revision limit reached" }
        return SessionSnapshot(id, version.copy(revision = version.revision + 1), instructions, turns + turn, summary)
    }

    /** Installs memory only for the exact source snapshot used to generate it. */
    public fun withSummary(replacement: SessionSummary?): SessionSnapshot {
        require(version.revision < Long.MAX_VALUE) { "Session revision limit reached" }
        if (replacement != null) {
            require(replacement.sourceVersion == version) { "Summary must use the current source version" }
            require(replacement.coveredThrough >= (summary?.coveredThrough ?: 0)) { "Summary coverage must not move backwards" }
        }
        return SessionSnapshot(id, version.copy(revision = version.revision + 1), instructions, turns, replacement)
    }
}

/** Length-prefixed UTF-8 source identity; independent of derived summaries and record revisions. */
public fun sessionSourceDigest(
    id: SessionId,
    generation: String,
    turns: List<ChatTurn>,
    coveredThrough: Long,
): String {
    requireIdentifier(generation)
    require(coveredThrough in 1..turns.size.toLong()) { "Digest coverage is invalid" }
    val hashing = HashingSink.sha256(blackholeSink())
    hashing.buffer().use { sink ->
        fun write(value: String) {
            sink.writeLong(value.encodeToByteArray().size.toLong())
            sink.writeUtf8(value)
        }
        write("ondevice-ai-session-source-v1")
        write(id.value)
        write(generation)
        for (index in 0 until coveredThrough.toInt()) {
            val turn = turns[index]
            sink.writeLong(turn.sequence)
            write(turn.id.value)
            write(turn.userText)
            write(turn.assistantText)
        }
    }
    return hashing.hash.hex()
}

internal fun requireIdentifier(
    value: String,
    maximum: Int = 128,
) {
    require(value.isNotBlank()) { "Identity must not be blank" }
    requireSessionText(value, maximum)
}

internal fun requireSessionText(
    value: String,
    maximum: Int,
) {
    require(value.length <= maximum && '\u0000' !in value) { "Session text exceeds its limit or contains NUL" }
    var index = 0
    while (index < value.length) {
        val char = value[index++]
        if (char.isHighSurrogate()) {
            require(index < value.length && value[index++].isLowSurrogate()) { "Session text must contain valid Unicode" }
        } else {
            require(!char.isLowSurrogate()) { "Session text must contain valid Unicode" }
        }
    }
}
