package dev.ondevice.ai.tokenizer

/** A bounded input failure. Exception text never contains source text or vocabulary entries. */
public class TokenizationException(
    public val reason: TokenizationFailureReason,
) : Exception("Tokenization failed: $reason")

public enum class TokenizationFailureReason {
    UNSUPPORTED_TEXT,
    CONTEXT_EXCEEDED,
}

/**
 * Deterministic BERT-style WordPiece tokenization for the `ascii-v1` profile.
 *
 * Accepted input is ASCII space through tilde, tab, carriage return, and line feed.
 * Other Unicode and control characters are rejected rather than normalized or silently
 * mapped to unknown tokens. ASCII letters are optionally lowercased; whitespace and
 * punctuation follow the BERT basic-tokenizer ASCII rules. Each basic token is greedily
 * segmented with the `##` continuation prefix. An unsegmentable or overlong basic token
 * becomes exactly one unknown token.
 *
 * This is not a general Hugging Face tokenizer.json implementation. In particular,
 * literal special-token spellings in source text follow the same punctuation rules
 * as other source text; there is no AddedToken recognition or special-token injection.
 * Model-specific query/document prefixes must be applied by the caller before [encode]
 * and included in that model's preprocessing identity.
 */
public class BertWordPieceTokenizer(
    public val vocabulary: WordPieceVocabulary,
    private val lowerCase: Boolean = true,
    private val maxWordCharacters: Int = 100,
) {
    /** Binds the algorithm, vocabulary order, ASCII case rule, and word-length limit. */
    public val fingerprint: String

    init {
        require(maxWordCharacters in 1..MAX_TEXT_CHARACTERS) { "Word character limit is outside its supported range" }
        fingerprint =
            tokenizerDigest(
                "ondevice-ai-bert-wordpiece-ascii-v1",
                listOf(vocabulary.digest, lowerCase.toString(), maxWordCharacters.toString()),
            )
    }

    /**
     * Returns fresh INT64 token IDs with one leading CLS and one trailing SEP token.
     * No padding or truncation is applied. [maxTokens] must be in 2..512, including
     * those two special tokens. Input is limited to 16,384 UTF-16 characters.
     *
     * @throws TokenizationException for unsupported source characters or context overflow.
     * @throws IllegalArgumentException when [maxTokens] is outside its supported range.
     */
    public fun encode(
        text: String,
        maxTokens: Int,
    ): LongArray {
        require(maxTokens in 2..MAX_TOKENS) { "Token limit is outside its supported range" }
        if (text.length > MAX_TEXT_CHARACTERS) fail(TokenizationFailureReason.CONTEXT_EXCEEDED)
        for (char in text) {
            if (char !in ' '..'~' && char != '\t' && char != '\n' && char != '\r') {
                fail(TokenizationFailureReason.UNSUPPORTED_TEXT)
            }
        }

        val result = ArrayList<Long>(minOf(maxTokens, text.length + 2))
        result += vocabulary.classificationTokenId
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (isAsciiWhitespace(char)) {
                index++
                continue
            }
            val start = index++
            if (!isAsciiPunctuation(char)) {
                while (index < text.length && !isAsciiWhitespace(text[index]) && !isAsciiPunctuation(text[index])) index++
            }
            var token = text.substring(start, index)
            if (lowerCase) token = lowercaseAscii(token)
            val pieces = wordPieces(token)
            // Reserve the trailing SEP, and check only after full-word segmentation:
            // a late failed continuation discards every partial piece and becomes UNK.
            if (pieces.size > maxTokens - result.size - 1) fail(TokenizationFailureReason.CONTEXT_EXCEEDED)
            result.addAll(pieces)
        }
        result += vocabulary.separatorTokenId
        return result.toLongArray()
    }

    private fun wordPieces(token: String): List<Long> {
        if (token.length > maxWordCharacters) return listOf(vocabulary.unknownTokenId)
        val pieces = ArrayList<Long>()
        var start = 0
        while (start < token.length) {
            val prefix = if (start == 0) "" else "##"
            // No vocabulary entry exceeds 256 UTF-16 characters. Bounding each
            // candidate window avoids quadratic scans for large configured words.
            var end = minOf(token.length, start + MAX_TOKEN_CHARACTERS - prefix.length)
            var id: Long? = null
            while (end > start) {
                id = vocabulary.tokenId(prefix + token.substring(start, end))
                if (id != null) break
                end--
            }
            if (id == null) return listOf(vocabulary.unknownTokenId)
            pieces += id
            start = end
        }
        return pieces
    }
}

private fun lowercaseAscii(text: String): String =
    buildString(text.length) {
        for (char in text) append(if (char in 'A'..'Z') char + ('a' - 'A') else char)
    }

private fun isAsciiWhitespace(char: Char): Boolean = char == ' ' || char == '\t' || char == '\n' || char == '\r'

private fun isAsciiPunctuation(char: Char): Boolean = char in '!'..'/' || char in ':'..'@' || char in '['..'`' || char in '{'..'~'

private fun fail(reason: TokenizationFailureReason): Nothing = throw TokenizationException(reason)

private const val MAX_TEXT_CHARACTERS: Int = 16_384
private const val MAX_TOKENS: Int = 512
private const val MAX_TOKEN_CHARACTERS: Int = 256
