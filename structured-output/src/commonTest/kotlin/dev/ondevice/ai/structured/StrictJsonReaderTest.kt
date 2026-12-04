package dev.ondevice.ai.structured

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StrictJsonReaderTest {
    private val limits = StructuredOutputLimits()

    @Test
    fun readsNestedValuesWithoutCoercingStringsOrLosingIntegerPrecision() {
        val result = parsed(" {\"s\":\"42\",\"n\":9223372036854775807,\"a\":[true,false,null,{}]} \r\n") as JsonObject
        assertTrue((result.getValue("s") as JsonPrimitive).isString)
        assertEquals("9223372036854775807", (result.getValue("n") as JsonPrimitive).content)
        assertEquals(JsonNull, (result.getValue("a") as JsonArray)[2])
    }

    @Test
    fun acceptsExactlyJsonNumberGrammarAndPreservesSpellings() {
        for (number in listOf("0", "-0", "12", "-123", "0.0", "-0.123", "1e2", "1E+2", "-1E-22", "1e99999")) {
            val value = assertIs<JsonPrimitive>(parsed(number))
            assertEquals(number, value.content)
        }
        for (number in listOf(
            "+1",
            "01",
            "-01",
            "--1",
            ".1",
            "1.",
            "1e",
            "1e+",
            "1e--1",
            "NaN",
            "Infinity",
            "-Infinity",
            "0x10",
            "1_000",
        )) {
            invalid(number, JsonReadFailure.MALFORMED)
        }
    }

    @Test
    fun rejectsExtraRootsInvalidLiteralsCommentsAndTrailingCommas() {
        for (text in listOf(
            "",
            " ",
            "true false",
            "{}[]",
            "truex",
            "nul",
            "TRUE",
            "False",
            "undefined",
            "[1,]",
            "{\"a\":1,}",
            "//x\n{}",
            "/*x*/{}",
        )) {
            invalid(text, JsonReadFailure.MALFORMED)
        }
    }

    @Test
    fun objectSyntaxRequiresQuotedNamesColonsAndSeparators() {
        for (text in listOf("{a:1}", "{\"a\" 1}", "{\"a\":}", "{\"a\":1 \"b\":2}", "[1 2]", "[,1]", "[1,,2]", "{", "[", "\"unterminated")) {
            invalid(text, JsonReadFailure.MALFORMED)
        }
    }

    @Test
    fun duplicateDecodedKeysAreRejectedAtEveryDepth() {
        for (text in listOf(
            "{\"a\":1,\"a\":2}",
            "{\"a\":1,\"\\u0061\":2}",
            "[{\"x\":null,\"x\":false}]",
            "{\"outer\":{\"x\":1,\"x\":2}}",
        )) {
            invalid(text, JsonReadFailure.DUPLICATE_PROPERTY)
        }
        assertIs<JsonReadResult.Parsed>(readStrictJson("[{\"x\":1},{\"x\":2}]", limits))
    }

    @Test
    fun validEscapesDecodeAndEscapedKeysCollideAfterDecoding() {
        val value = assertIs<JsonPrimitive>(parsed("\"\\\"\\\\\\/\\b\\f\\n\\r\\t\\u0000\\u263a\""))
        assertEquals("\"\\/\b\u000C\n\r\t\u0000\u263a", value.content)
        invalid("{\"a/b\":1,\"a\\/b\":2}", JsonReadFailure.DUPLICATE_PROPERTY)
    }

    @Test
    fun rejectsControlCharactersBadEscapesAndMalformedHex() {
        for (text in listOf("\"line\nfeed\"", "\"x" + 0.toChar() + "\"", "\"\\x\"", "\"\\uZZZZ\"", "\"\\u12\"", "\"\\")) {
            invalid(text, JsonReadFailure.MALFORMED)
        }
    }

    @Test
    fun surrogatePairsAreValidatedAcrossRawAndEscapedCodeUnits() {
        val high = 0xD83D.toChar()
        val low = 0xDE00.toChar()
        val expected = "$high$low"
        for (text in listOf("\"\\uD83D\\uDE00\"", "\"$high$low\"", "\"$high\\uDE00\"", "\"\\uD83D$low\"")) {
            assertEquals(expected, assertIs<JsonPrimitive>(parsed(text)).content)
        }
        for (text in listOf("\"\\uD83D\"", "\"\\uDE00\"", "\"$high\"", "\"$low\"", "\"\\uD83Dx\"", "\"\\uD83D\\uD83D\"")) {
            invalid(text, JsonReadFailure.MALFORMED)
        }
    }

    @Test
    fun whitespaceIsLimitedToTheFourJsonCharacters() {
        assertEquals(JsonPrimitive(true), parsed("\t\r\n true "))
        for (extra in listOf(0xFEFF.toChar(), 0xA0.toChar(), 0xB.toChar(), 0xC.toChar())) {
            invalid("${extra}true", JsonReadFailure.MALFORMED)
        }
    }

    @Test
    fun originalSizeDepthAndNodeBudgetsHaveExactBoundaries() {
        assertIs<JsonReadResult.Parsed>(readStrictJson("null", StructuredOutputLimits(maxCharacters = 4)))
        assertIs<JsonReadResult.Invalid>(readStrictJson(" null", StructuredOutputLimits(maxCharacters = 4)))
        assertIs<JsonReadResult.Parsed>(readStrictJson("[]", StructuredOutputLimits(maxDepth = 1, maxNodes = 1)))
        assertEquals(
            JsonReadFailure.LIMIT_EXCEEDED,
            assertIs<JsonReadResult.Invalid>(readStrictJson("[0]", StructuredOutputLimits(maxDepth = 1))).reason,
        )
        assertIs<JsonReadResult.Parsed>(readStrictJson("{\"key\":0}", StructuredOutputLimits(maxNodes = 2)))
        assertEquals(
            JsonReadFailure.LIMIT_EXCEEDED,
            assertIs<JsonReadResult.Invalid>(readStrictJson("[0,1]", StructuredOutputLimits(maxNodes = 2))).reason,
        )
        assertEquals(
            JsonReadFailure.LIMIT_EXCEEDED,
            assertIs<JsonReadResult.Invalid>(readStrictJson("[[0]]", StructuredOutputLimits(maxDepth = 2))).reason,
        )
    }

    @Test
    fun excessiveDepthFailsBeforeRecursingBeyondTheBudget() {
        val text = "[".repeat(5000) + "0" + "]".repeat(5000)
        invalid(text, JsonReadFailure.LIMIT_EXCEEDED)
    }

    @Test
    fun repairsOnlyWholeFencesAndSyntacticTrailingCommas() {
        for (text in listOf("```json\n{\"a\":[1,],}\n```", " \r\n```JSON\r\n{\"a\":[1,],}\r\n```\t", "```\n{\"a\":[1,],}\n```")) {
            val candidate = repairJsonSyntax(text, limits)
            assertEquals("{\"a\":[1]}", candidate)
            assertIs<JsonReadResult.Parsed>(readStrictJson(candidate!!, limits))
        }
        assertEquals("[true,false,null,\"x\",{},[]]", repairJsonSyntax("[true,false,null,\"x\",{},[],]", limits))
    }

    @Test
    fun repairPreservesQuotedCommasEscapesAndFenceMarkers() {
        val text = "{\"a\":\",} ] ``` \\\"\",}"
        val candidate = repairJsonSyntax(text, limits)!!
        assertEquals((parsed(candidate) as JsonObject).getValue("a"), JsonPrimitive(",} ] ``` \""))
        assertNull(repairJsonSyntax("{\"a\":\",}\"}", limits))
    }

    @Test
    fun repairNeverExtractsProseInventsClosuresOrFillsMissingValues() {
        for (text in listOf("text {\"a\":1}", "{\"a\":1", "\"abc", "[1,,]", "[, ]", "{\"a\":,}")) {
            val candidate = repairJsonSyntax(text, limits)
            if (candidate != null) assertIs<JsonReadResult.Invalid>(readStrictJson(candidate, limits))
        }
        for (text in listOf(
            "```javascript\n{}\n```",
            "prefix\n```json\n{}\n```",
            "```json\n{}\n```suffix",
            "```json\n```\n{}\n```",
            "```json\n{} ```",
        )) {
            assertNull(repairJsonSyntax(text, limits))
        }
        assertNull(repairJsonSyntax("```json\n{}\n```", StructuredOutputLimits(maxCharacters = 2)))
    }

    private fun parsed(text: String) = assertIs<JsonReadResult.Parsed>(readStrictJson(text, limits)).value

    private fun invalid(
        text: String,
        reason: JsonReadFailure,
    ) {
        assertEquals(reason, assertIs<JsonReadResult.Invalid>(readStrictJson(text, limits)).reason)
    }
}
