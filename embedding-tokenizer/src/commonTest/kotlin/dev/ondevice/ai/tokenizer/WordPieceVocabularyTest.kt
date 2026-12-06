package dev.ondevice.ai.tokenizer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class WordPieceVocabularyTest {
    @Test
    fun lineOrderDefinesIdsIncludingSpecialTokens() {
        val vocabulary = WordPieceVocabulary(listOf("hello", "[SEP]", "[PAD]", "[CLS]", "[UNK]", "世界", "🙂"))
        assertEquals(7, vocabulary.tokenCount)
        assertEquals(0L, vocabulary.tokenId("hello"))
        assertEquals(5L, vocabulary.tokenId("世界"))
        assertEquals(6L, vocabulary.tokenId("🙂"))
        assertEquals(2L, vocabulary.padTokenId)
        assertEquals(4L, vocabulary.unknownTokenId)
        assertEquals(3L, vocabulary.classificationTokenId)
        assertEquals(1L, vocabulary.separatorTokenId)
        assertNull(vocabulary.tokenId("HELLO"))
        assertNull(vocabulary.tokenId("missing"))
    }

    @Test
    fun callerListMutationCannotChangeIdsCountOrDigest() {
        val lines = (specials + listOf("hello", "world")).toMutableList()
        val vocabulary = WordPieceVocabulary(lines)
        val digest = vocabulary.digest
        lines[4] = "changed"
        lines.reverse()
        lines.clear()
        assertEquals(6, vocabulary.tokenCount)
        assertEquals(4L, vocabulary.tokenId("hello"))
        assertNull(vocabulary.tokenId("changed"))
        assertEquals(digest, vocabulary.digest)
    }

    @Test
    fun requiredSpecialTokensMustExistExactlyOnce() {
        for (special in specials) {
            assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(specials - special) }
            assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(specials + special) }
        }
        assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(specials + listOf("hello", "hello")) }
    }

    @Test
    fun tokensPreserveUnicodeAndWhitespaceWithoutNormalization() {
        val vocabulary = WordPieceVocabulary(specials + listOf("世界", "🙂", "é", "e\u0301", " spaced ", " "))
        assertEquals(4L, vocabulary.tokenId("世界"))
        assertEquals(5L, vocabulary.tokenId("🙂"))
        assertEquals(6L, vocabulary.tokenId("é"))
        assertEquals(7L, vocabulary.tokenId("e\u0301"))
        assertEquals(8L, vocabulary.tokenId(" spaced "))
        assertEquals(9L, vocabulary.tokenId(" "))
    }

    @Test
    fun invalidTokenTextIsRejectedWithoutLeakingIt() {
        for (invalid in listOf("", "secret\u0000", "secret\t", "secret\n", "secret\r", "secret\u007F", "\uD800", "\uDC00")) {
            val failure = assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(specials + invalid) }
            assertFalse(failure.message.orEmpty().contains("secret"))
        }
        assertEquals(5, WordPieceVocabulary(specials + "🙂".repeat(128)).tokenCount)
        assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(specials + "🙂".repeat(129)) }
        assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(specials + "x".repeat(257)) }
    }

    @Test
    fun vocabularyCountLimitIncludesSpecialTokens() {
        assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(emptyList()) }
        val lines = specials + List(65_532) { "v$it" }
        val vocabulary = WordPieceVocabulary(lines)
        assertEquals(65_536, vocabulary.tokenCount)
        assertEquals(65_535L, vocabulary.tokenId("v65531"))
        assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(lines + "overflow") }
    }

    @Test
    fun aggregateVocabularyLimitIsMeasuredInUtf16CharactersBeforeIndexing() {
        // 20 special-token characters + 16,383 * 256 + 236 = exactly 4 Mi characters.
        val lines = specials + List(16_383) { "v${it.toString().padStart(5, '0')}".padEnd(256, 'x') } + "z".repeat(236)
        assertEquals(4_194_304, lines.sumOf { it.length })
        assertEquals(lines.size, WordPieceVocabulary(lines).tokenCount)
        assertFailsWith<IllegalArgumentException> { WordPieceVocabulary(lines + "overflow") }
    }

    @Test
    fun digestHasIndependentGoldenForUnicodeUtf8AndBigEndianLengthPrefixes() {
        val vocabulary = WordPieceVocabulary(specials + listOf("hello", "世界", "🙂"))
        // Independently calculated with Python hashlib and struct.pack(">Q", byteLength).
        assertEquals("4671060cffc4b7f5072e9bdf456d9b1d662b5f6100d76958d65db8c6f4f1684d", vocabulary.digest)
        assertEquals(vocabulary.digest, WordPieceVocabulary(specials + listOf("hello", "世界", "🙂")).digest)
    }

    @Test
    fun digestBindsOrderFieldBoundariesAndExactUnicode() {
        assertNotEquals(WordPieceVocabulary(specials + listOf("ab", "c")).digest, WordPieceVocabulary(specials + listOf("a", "bc")).digest)
        assertNotEquals(WordPieceVocabulary(specials + listOf("a", "b")).digest, WordPieceVocabulary(specials + listOf("b", "a")).digest)
        assertNotEquals(WordPieceVocabulary(specials + "é").digest, WordPieceVocabulary(specials + "e\u0301").digest)
        assertNotEquals(WordPieceVocabulary(specials).digest, tokenizerDigest("other-domain", specials))
    }
}

private val specials: List<String> = listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]")
