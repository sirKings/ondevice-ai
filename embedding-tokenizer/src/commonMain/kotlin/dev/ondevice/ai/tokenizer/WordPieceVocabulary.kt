package dev.ondevice.ai.tokenizer

import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.use

/**
 * An ordered WordPiece vocabulary. Token IDs are the zero-based line positions.
 *
 * Unicode vocabulary entries are allowed even though [BertWordPieceTokenizer] accepts
 * only its documented ASCII input profile. Entries are preserved exactly; this class
 * does not trim, normalize, reorder, or load a Hugging Face tokenizer configuration.
 * The caller must bind this vocabulary's [digest] to the corresponding model artifact.
 */
public class WordPieceVocabulary(
    lines: List<String>,
) {
    private val tokens: List<String>
    private val ids: Map<String, Long>

    public val tokenCount: Int
    public val padTokenId: Long
    public val unknownTokenId: Long
    public val classificationTokenId: Long
    public val separatorTokenId: Long

    /** Domain-separated SHA-256 over the ordered, length-prefixed UTF-8 entries. */
    public val digest: String

    init {
        require(lines.size in 1..MAX_VOCABULARY_TOKENS) { "Vocabulary token count is outside its supported range" }
        var characters = 0
        for (token in lines) {
            require(token.isNotEmpty() && token.length <= MAX_TOKEN_CHARACTERS) { "Vocabulary token size is invalid" }
            require(token.length <= MAX_VOCABULARY_CHARACTERS - characters) { "Vocabulary text exceeds its supported limit" }
            characters += token.length
        }
        tokens = lines.toList()
        val indexed = HashMap<String, Long>(tokens.size)
        for ((index, token) in tokens.withIndex()) {
            requireVocabularyToken(token)
            require(indexed.put(token, index.toLong()) == null) { "Vocabulary tokens must be unique" }
        }
        ids = indexed
        tokenCount = tokens.size
        padTokenId = requireToken("[PAD]")
        unknownTokenId = requireToken("[UNK]")
        classificationTokenId = requireToken("[CLS]")
        separatorTokenId = requireToken("[SEP]")
        digest = tokenizerDigest(VOCABULARY_DOMAIN, tokens)
    }

    /** Exact lookup without normalization. Unknown entries return null. */
    public fun tokenId(token: String): Long? = ids[token]

    private fun requireToken(token: String): Long = requireNotNull(ids[token]) { "Vocabulary is missing a required special token" }
}

private fun requireVocabularyToken(token: String) {
    var index = 0
    while (index < token.length) {
        val char = token[index++]
        require(char.code !in 0..0x1F && char.code !in 0x7F..0x9F) {
            "Vocabulary tokens must not contain control characters"
        }
        if (char.isHighSurrogate()) {
            require(index < token.length && token[index++].isLowSurrogate()) { "Vocabulary tokens must contain valid Unicode" }
        } else {
            require(!char.isLowSurrogate()) { "Vocabulary tokens must contain valid Unicode" }
        }
    }
}

internal fun tokenizerDigest(
    domain: String,
    fields: List<String>,
): String {
    val hashing = HashingSink.sha256(blackholeSink())
    hashing.buffer().use { sink ->
        fun write(value: String) {
            val bytes = value.encodeToByteArray()
            sink.writeLong(bytes.size.toLong()).write(bytes)
        }
        write(domain)
        sink.writeLong(fields.size.toLong())
        for (field in fields) write(field)
    }
    return hashing.hash.hex()
}

private const val VOCABULARY_DOMAIN: String = "ondevice-ai-wordpiece-vocabulary-v1"
private const val MAX_VOCABULARY_TOKENS: Int = 65_536
private const val MAX_TOKEN_CHARACTERS: Int = 256
private const val MAX_VOCABULARY_CHARACTERS: Int = 4 * 1_024 * 1_024
