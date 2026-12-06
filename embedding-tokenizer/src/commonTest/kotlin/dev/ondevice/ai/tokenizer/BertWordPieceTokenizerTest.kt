package dev.ondevice.ai.tokenizer

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class BertWordPieceTokenizerTest {
    @Test
    fun literalAsciiFixturesFollowBertBasicTokenizerAndWordPieceRules() {
        // Authored, weight-free vocabulary: fixed IDs exercise the reference BERT
        // ASCII algorithm, rather than depending on a changing remote model artifact.
        val tokenizer = tokenizer()
        val fixtures =
            listOf(
                "HELLO, world!" to longArrayOf(2, 4, 6, 5, 7, 3),
                "Unaffable" to longArrayOf(2, 11, 10, 3),
                "abc abd" to longArrayOf(2, 43, 42, 43, 44, 3),
                "can't" to longArrayOf(2, 24, 23, 25, 3),
                "hello-world..." to longArrayOf(2, 4, 17, 5, 40, 40, 40, 3),
                "\tHELLO\n\r world \t" to longArrayOf(2, 4, 5, 3),
                "$^`|~" to longArrayOf(2, 27, 28, 29, 32, 33, 3),
                "[CLS]" to longArrayOf(2, 18, 20, 19, 3),
            )
        for ((text, expected) in fixtures) assertContentEquals(expected, tokenizer.encode(text, 512))
    }

    @Test
    fun everyAsciiPunctuationCharacterIsAnIsolatedBasicToken() {
        val punctuation = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"
        val vocabulary = WordPieceVocabulary(specials + punctuation.map { it.toString() })
        val expected = longArrayOf(2) + LongArray(32) { it + 4L } + longArrayOf(3)
        assertContentEquals(expected, BertWordPieceTokenizer(vocabulary).encode(punctuation, 34))
    }

    @Test
    fun caseSensitiveProfileDoesNotApplyAsciiLowercase() {
        val tokenizer = tokenizer(lowerCase = false)
        assertContentEquals(longArrayOf(2, 41, 4, 1, 3), tokenizer.encode("HELLO hello Hello", 5))
        assertContentEquals(longArrayOf(2, 45, 46, 3), tokenizer.encode("DD", 4))
        assertContentEquals(longArrayOf(2, 1, 3), tokenizer.encode("dd", 3))
    }

    @Test
    fun greedilyChoosesLongestWholeAndContinuationPieces() {
        assertContentEquals(longArrayOf(2, 11, 10, 3), tokenizer().encode("unaffable", 4))
        assertContentEquals(longArrayOf(2, 43, 42, 44, 49, 3), tokenizer().encode("abcdx", 6))
    }

    @Test
    fun anyFailedContinuationDiscardsAllPartialPieces() {
        // "ab" and "##c" match before final z fails. The complete word becomes one UNK.
        assertContentEquals(longArrayOf(2, 1, 3), tokenizer().encode("abcz", 3))
        assertContentEquals(longArrayOf(2, 1, 4, 3), tokenizer().encode("xyz hello", 4))
    }

    @Test
    fun emptyAndWhitespaceOnlyInputsStillContainBothSpecialTokens() {
        for (text in listOf("", " ", "\t\r\n  ", " ".repeat(16_384))) {
            assertContentEquals(longArrayOf(2, 3), tokenizer().encode(text, 2))
        }
    }

    @Test
    fun maximumWordLengthUsesWholeWordUnknownBehavior() {
        val boundary = tokenizer().encode("a".repeat(100), 102)
        assertContentEquals(longArrayOf(2, 14) + LongArray(99) { 12 } + longArrayOf(3), boundary)
        assertContentEquals(longArrayOf(2, 1, 3), tokenizer().encode("a".repeat(101), 3))
        assertEquals(103, tokenizer(maxWordCharacters = 101).encode("a".repeat(101), 103).size)
        assertContentEquals(longArrayOf(2, 1, 3), tokenizer(maxWordCharacters = 4).encode("hello", 3))
    }

    @Test
    fun tokenBudgetIncludesClsAndSepAndNeverTruncates() {
        assertContentEquals(longArrayOf(2, 4, 3), tokenizer().encode("hello", 3))
        assertFailure(TokenizationFailureReason.CONTEXT_EXCEEDED) { tokenizer().encode("hello", 2) }
        assertFailure(TokenizationFailureReason.CONTEXT_EXCEEDED) { tokenizer().encode("abc", 3) }
        assertEquals(512, tokenizer().encode(List(510) { "hello" }.joinToString(" "), 512).size)
        assertFailure(TokenizationFailureReason.CONTEXT_EXCEEDED) {
            tokenizer().encode(List(511) { "hello" }.joinToString(" "), 512)
        }
    }

    @Test
    fun textLimitIsIndependentOfTokenBudgetAndNeverTruncates() {
        assertContentEquals(longArrayOf(2, 1, 3), tokenizer().encode("a".repeat(16_384), 3))
        assertFailure(TokenizationFailureReason.CONTEXT_EXCEEDED) { tokenizer().encode(" ".repeat(16_385), 2) }
    }

    @Test
    fun unsupportedUnicodeControlsAndMalformedUtf16HaveTypedContentFreeFailures() {
        for (unsupported in listOf(
            "\u0000",
            "\u0001",
            "\u000B",
            "\u000C",
            "\u001F",
            "\u007F",
            "\u0080",
            "\u00A0",
            "é",
            "e\u0301",
            "世界",
            "🙂",
            "\uD800",
            "\uDC00",
            "\u200D",
            "\uFFFD",
        )) {
            val error =
                assertFailure(TokenizationFailureReason.UNSUPPORTED_TEXT) {
                    tokenizer().encode("private-source-$unsupported", 512)
                }
            assertFalse(error.message.orEmpty().contains("private-source"))
            assertFalse(error.toString().contains("private-source"))
        }
    }

    @Test
    fun validatesAllInputCharactersEvenWhenAnEarlierWordWouldExceedBudget() {
        assertFailure(TokenizationFailureReason.UNSUPPORTED_TEXT) { tokenizer().encode("hello world é", 2) }
    }

    @Test
    fun vocabularyUnicodeDoesNotExpandTheAcceptedInputProfile() {
        val vocabulary = WordPieceVocabulary(specials + listOf("世界", "🙂"))
        assertFailure(TokenizationFailureReason.UNSUPPORTED_TEXT) { BertWordPieceTokenizer(vocabulary).encode("世界", 3) }
        assertFailure(TokenizationFailureReason.UNSUPPORTED_TEXT) { BertWordPieceTokenizer(vocabulary).encode("🙂", 3) }
    }

    @Test
    fun configurationAndTokenLimitMisuseRemainProgrammerErrors() {
        for (limit in listOf(Int.MIN_VALUE, -1, 0, 1, 513, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { tokenizer().encode("hello", limit) }
        }
        for (limit in listOf(Int.MIN_VALUE, -1, 0, 16_385, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { tokenizer(maxWordCharacters = limit) }
        }
        assertContentEquals(longArrayOf(2, 1, 3), tokenizer(maxWordCharacters = 16_384).encode("z".repeat(16_384), 3))
    }

    @Test
    fun returnedIdsAreFreshAndDoNotExposeSharedState() {
        val tokenizer = tokenizer()
        val first = tokenizer.encode("hello", 3)
        first.fill(42)
        assertContentEquals(longArrayOf(2, 4, 3), tokenizer.encode("hello", 3))
    }

    @Test
    fun fingerprintBindsVocabularyOrderCaseRuleWordLimitAndAlgorithmDomain() {
        val vocabulary = WordPieceVocabulary(specials + listOf("hello", "世界", "🙂"))
        val tokenizer = BertWordPieceTokenizer(vocabulary)
        assertEquals("f929721a6e883ad3dcb3b28b0b0cd069cc4dac23ec1c87747f37b6687f367cc7", tokenizer.fingerprint)
        assertEquals(tokenizer.fingerprint, BertWordPieceTokenizer(vocabulary).fingerprint)
        val alternatives =
            listOf(
                BertWordPieceTokenizer(vocabulary, lowerCase = false).fingerprint,
                BertWordPieceTokenizer(vocabulary, maxWordCharacters = 99).fingerprint,
                BertWordPieceTokenizer(WordPieceVocabulary(specials + listOf("世界", "hello", "🙂"))).fingerprint,
            )
        for (fingerprint in alternatives) assertNotEquals(tokenizer.fingerprint, fingerprint)
        assertEquals(3, alternatives.distinct().size)
        assertNotEquals(tokenizer.fingerprint, tokenizerDigest("other-domain", listOf(vocabulary.digest, "true", "100")))
    }
}

private fun assertFailure(
    reason: TokenizationFailureReason,
    block: () -> Unit,
): TokenizationException = assertFailsWith<TokenizationException>(block = block).also { assertEquals(reason, it.reason) }

private fun tokenizer(
    lowerCase: Boolean = true,
    maxWordCharacters: Int = 100,
): BertWordPieceTokenizer = BertWordPieceTokenizer(WordPieceVocabulary(fixtureVocabulary), lowerCase, maxWordCharacters)

private val specials: List<String> = listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]")

private val fixtureVocabulary: List<String> =
    specials +
        listOf(
            "hello",
            "world",
            ",",
            "!",
            "un",
            "##aff",
            "##able",
            "unaff",
            "##a",
            "##b",
            "a",
            "b",
            "c",
            "-",
            "[",
            "]",
            "cls",
            "sep",
            "?",
            "'",
            "can",
            "t",
            "#",
            "$",
            "^",
            "`",
            "{",
            "}",
            "|",
            "~",
            "/",
            ":",
            ";",
            "=",
            "@",
            "_",
            ".",
            "HELLO",
            "##c",
            "ab",
            "##d",
            "D",
            "##D",
            "C",
            "x",
            "##x",
        )
