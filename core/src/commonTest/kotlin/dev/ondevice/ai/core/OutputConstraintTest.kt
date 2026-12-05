package dev.ondevice.ai.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OutputConstraintTest {
    @Test
    fun rendersTheClosedVocabularyWithEscapedNamesAndDistinctPresenceRules() {
        val constraint =
            JsonOutputConstraint(
                JsonSchemaValue.Object(
                    listOf(
                        JsonSchemaProperty("line\n\"\\😀", JsonSchemaValue.String(listOf("ready", "wait\"\\\n"))),
                        JsonSchemaProperty("optional", JsonSchemaValue.Boolean, required = false),
                        JsonSchemaProperty("nullable", JsonSchemaValue.Nullable(JsonSchemaValue.String())),
                        JsonSchemaProperty("numbers", JsonSchemaValue.Array(JsonSchemaValue.Integer(-12, 12))),
                        JsonSchemaProperty("score", JsonSchemaValue.Number(-1.5, 1.5)),
                        JsonSchemaProperty("letter", JsonSchemaValue.Character),
                        JsonSchemaProperty("empty", JsonSchemaValue.Object(emptyList())),
                    ),
                ),
            )
        val expected =
            Json.parseToJsonElement(
                """
                {
                  "type":"object",
                  "properties":{
                    "line\n\"\\😀":{"type":"string","enum":["ready","wait\"\\\n"]},
                    "optional":{"type":"boolean"},
                    "nullable":{"anyOf":[{"type":"string"},{"type":"null"}]},
                    "numbers":{"type":"array","items":{"type":"integer","minimum":-12,"maximum":12}},
                    "score":{"type":"number","minimum":-1.5,"maximum":1.5},
                    "letter":{"type":"string","minLength":1,"maxLength":1},
                    "empty":{"type":"object","properties":{},"required":[],"additionalProperties":false}
                  },
                  "required":["line\n\"\\😀","nullable","numbers","score","letter","empty"],
                  "additionalProperties":false
                }
                """.trimIndent(),
            )
        assertEquals(expected, Json.parseToJsonElement(constraint.schemaJson))
        assertEquals(setOf(JsonConstraintRequirement.NULLABLE, JsonConstraintRequirement.CHARACTER), constraint.requirements)
    }

    @Test
    fun rendersLongLimitsAsExactDecimalIntegers() {
        val constraint = JsonOutputConstraint(JsonSchemaValue.Integer(Long.MIN_VALUE, Long.MAX_VALUE))
        assertEquals(
            """{"type":"integer","minimum":-9223372036854775808,"maximum":9223372036854775807}""",
            constraint.schemaJson,
        )
        val closeToDoubleBoundary = JsonOutputConstraint(JsonSchemaValue.Integer(9_007_199_254_740_993L, 9_007_199_254_740_993L))
        val schema = Json.parseToJsonElement(closeToDoubleBoundary.schemaJson).jsonObject
        assertEquals("9007199254740993", schema.getValue("minimum").jsonPrimitive.content)
        assertEquals("9007199254740993", schema.getValue("maximum").jsonPrimitive.content)
        assertFalse(schema.getValue("minimum").jsonPrimitive.isString)
    }

    @Test
    fun marksOnlyRangesBeyondTheExactSafeIntegerBoundaryAsWide() {
        for (range in listOf(-9_007_199_254_740_991L to 9_007_199_254_740_991L, 0L to 0L, -1L to 1L)) {
            assertTrue(JsonOutputConstraint(JsonSchemaValue.Integer(range.first, range.second)).requirements.isEmpty())
        }
        for (range in listOf(-9_007_199_254_740_992L to 0L, 0L to 9_007_199_254_740_992L)) {
            assertEquals(
                setOf(JsonConstraintRequirement.WIDE_INTEGER),
                JsonOutputConstraint(JsonSchemaValue.Integer(range.first, range.second)).requirements,
            )
        }
    }

    @Test
    fun collectsRequirementsThroughOptionalObjectsArraysAndNullableValues() {
        val constraint =
            JsonOutputConstraint(
                JsonSchemaValue.Object(
                    listOf(
                        JsonSchemaProperty(
                            "optional",
                            JsonSchemaValue.Array(JsonSchemaValue.Nullable(JsonSchemaValue.Integer(Long.MIN_VALUE, Long.MAX_VALUE))),
                            required = false,
                        ),
                        JsonSchemaProperty("character", JsonSchemaValue.Character),
                    ),
                ),
            )
        assertEquals(JsonConstraintRequirement.entries.toSet(), constraint.requirements)
        assertTrue(JsonOutputConstraint(JsonSchemaValue.Object(emptyList())).requirements.isEmpty())
        assertTrue(JsonOutputConstraint(JsonSchemaValue.String()).requirements.isEmpty())
        assertTrue(JsonOutputConstraint(JsonSchemaValue.Boolean).requirements.isEmpty())
        assertTrue(JsonOutputConstraint(JsonSchemaValue.Number(-Double.MAX_VALUE, Double.MAX_VALUE)).requirements.isEmpty())
    }

    @Test
    fun preservesTheOriginalTextConstructorAndDefaults() {
        val original = GenerationRequest("ordinary text")
        assertEquals("ordinary text", original.prompt)
        assertEquals(256, original.maxOutputTokens)
        assertEquals(setOf(Capability.TEXT_GENERATION), original.requiredCapabilities)
        assertNull(original.outputConstraint)
        val capabilities = mutableSetOf(Capability.STREAMING)
        val positional = GenerationRequest("text", 19, capabilities)
        capabilities.clear()
        assertEquals(19, positional.maxOutputTokens)
        assertEquals(setOf(Capability.TEXT_GENERATION, Capability.STREAMING), positional.requiredCapabilities)
        assertNull(positional.outputConstraint)
    }

    @Test
    fun constrainedConstructorAddsCapabilitiesAndCopiesCallerSets() {
        val constraint = JsonOutputConstraint(JsonSchemaValue.String())
        val defaults = GenerationRequest("structured", constraint)
        assertSame(constraint, defaults.outputConstraint)
        assertEquals(256, defaults.maxOutputTokens)
        assertEquals(setOf(Capability.TEXT_GENERATION, Capability.STRUCTURED_OUTPUT), defaults.requiredCapabilities)
        val capabilities = mutableSetOf(Capability.STREAMING)
        val request = GenerationRequest("structured", constraint, 37, capabilities)
        capabilities.clear()
        capabilities += Capability.EMBEDDINGS
        assertEquals(37, request.maxOutputTokens)
        assertEquals(setOf(Capability.TEXT_GENERATION, Capability.STRUCTURED_OUTPUT, Capability.STREAMING), request.requiredCapabilities)
        assertFailsWith<IllegalArgumentException> { GenerationRequest(" ", constraint) }
        assertFailsWith<IllegalArgumentException> { GenerationRequest("input", constraint, maxOutputTokens = 0) }
    }

    @Test
    fun sourceListMutationCannotChangeAnExistingSchemaOrItsRequirements() {
        val enumValues = mutableListOf("first", "second")
        val string = JsonSchemaValue.String(enumValues)
        val property = JsonSchemaProperty("value", string)
        val properties = mutableListOf(property)
        val root = JsonSchemaValue.Object(properties)
        val constraint = JsonOutputConstraint(root)
        val rendered = constraint.schemaJson
        enumValues.clear()
        enumValues += "mutated"
        properties.clear()
        properties += JsonSchemaProperty("new", JsonSchemaValue.Character)
        assertEquals(listOf("first", "second"), string.enumValues)
        assertEquals(listOf(property), root.properties)
        assertEquals(rendered, constraint.schemaJson)
        assertEquals(rendered, JsonOutputConstraint(root).schemaJson)
        assertTrue(constraint.requirements.isEmpty())
    }

    @Test
    fun rejectsInvertedOrNonFiniteNumericRanges() {
        assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(JsonSchemaValue.Integer(1, 0)) }
        for (range in listOf(
            Double.NaN to 1.0,
            0.0 to Double.NaN,
            Double.NEGATIVE_INFINITY to 0.0,
            0.0 to Double.POSITIVE_INFINITY,
            1.0 to 0.0,
        )) {
            assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(JsonSchemaValue.Number(range.first, range.second)) }
        }
        JsonOutputConstraint(JsonSchemaValue.Integer(Long.MIN_VALUE, Long.MAX_VALUE))
        JsonOutputConstraint(JsonSchemaValue.Number(-Double.MAX_VALUE, Double.MAX_VALUE))
        JsonOutputConstraint(JsonSchemaValue.Number(0.0, 0.0))
    }

    @Test
    fun rejectsNestedNullableWrappersAndDuplicateObjectOrEnumNames() {
        assertFailsWith<IllegalArgumentException> {
            JsonOutputConstraint(JsonSchemaValue.Nullable(JsonSchemaValue.Nullable(JsonSchemaValue.Boolean)))
        }
        assertFailsWith<IllegalArgumentException> {
            JsonOutputConstraint(
                JsonSchemaValue.Object(
                    listOf(JsonSchemaProperty("same", JsonSchemaValue.Boolean), JsonSchemaProperty("same", JsonSchemaValue.String())),
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(JsonSchemaValue.String(listOf("same", "same"))) }
        // Names are compared as Unicode strings; no normalization merges distinct names.
        JsonOutputConstraint(JsonSchemaValue.String(listOf("é", "e\u0301")))
    }

    @Test
    fun rejectsMalformedUnicodeInPropertyNamesAndEnumValues() {
        for (name in listOf("\uD800", "\uDC00", "a\uD800b", "\uDC00\uD800")) {
            assertFailsWith<IllegalArgumentException> {
                JsonOutputConstraint(JsonSchemaValue.Object(listOf(JsonSchemaProperty(name, JsonSchemaValue.Boolean))))
            }
            assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(JsonSchemaValue.String(listOf(name))) }
        }
        JsonOutputConstraint(JsonSchemaValue.Object(listOf(JsonSchemaProperty("😀", JsonSchemaValue.String(listOf("😀"))))))
    }

    @Test
    fun acceptsDepthSixteenAndRejectsDepthSeventeenIncludingNullableNodes() {
        JsonOutputConstraint(arrays(15, JsonSchemaValue.Boolean))
        assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(arrays(16, JsonSchemaValue.Boolean)) }
        JsonOutputConstraint(arrays(14, JsonSchemaValue.Nullable(JsonSchemaValue.Boolean)))
        assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(arrays(15, JsonSchemaValue.Nullable(JsonSchemaValue.Boolean))) }
    }

    @Test
    fun countsRepeatedSubtreesTowardTheNodeBudget() {
        // Root + 34 independent 15-node branches + one terminal property = 512 nodes.
        val branch = arrays(14, JsonSchemaValue.Boolean)
        val properties = List(34) { JsonSchemaProperty("branch$it", branch) } + JsonSchemaProperty("tail", JsonSchemaValue.Boolean)
        JsonOutputConstraint(JsonSchemaValue.Object(properties))
        assertFailsWith<IllegalArgumentException> {
            JsonOutputConstraint(JsonSchemaValue.Object(properties + JsonSchemaProperty("extra", JsonSchemaValue.Boolean)))
        }
    }

    @Test
    fun propertyBudgetIsAggregateAndIncludesNestedContainers() {
        val properties = List(128) { JsonSchemaProperty("property$it", JsonSchemaValue.Boolean) }
        JsonOutputConstraint(JsonSchemaValue.Object(properties))
        assertFailsWith<IllegalArgumentException> {
            JsonOutputConstraint(JsonSchemaValue.Object(properties + JsonSchemaProperty("extra", JsonSchemaValue.Boolean)))
        }
        val children = List(63) { JsonSchemaProperty("child$it", JsonSchemaValue.Boolean) }
        val left = JsonSchemaProperty("left", JsonSchemaValue.Object(children))
        val right = JsonSchemaProperty("right", JsonSchemaValue.Object(children))
        JsonOutputConstraint(JsonSchemaValue.Object(listOf(left, right)))
        assertFailsWith<IllegalArgumentException> {
            JsonOutputConstraint(JsonSchemaValue.Object(listOf(left, right, JsonSchemaProperty("extra", JsonSchemaValue.Boolean))))
        }
    }

    @Test
    fun enumBudgetIsAggregateAndAcceptsExactlyTwoHundredFiftySixValues() {
        val values = List(256) { "value$it" }
        JsonOutputConstraint(JsonSchemaValue.String(values))
        assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(JsonSchemaValue.String(values + "extra")) }
        val half = JsonSchemaValue.String(values.take(128))
        JsonOutputConstraint(JsonSchemaValue.Object(listOf(JsonSchemaProperty("left", half), JsonSchemaProperty("right", half))))
        assertFailsWith<IllegalArgumentException> {
            JsonOutputConstraint(
                JsonSchemaValue.Object(
                    listOf(JsonSchemaProperty("left", half), JsonSchemaProperty("right", JsonSchemaValue.String(values.take(129)))),
                ),
            )
        }
    }

    @Test
    fun serializedCharacterBudgetAcceptsItsExactBoundary() {
        val overhead = JsonOutputConstraint(JsonSchemaValue.String(listOf(""))).schemaJson.length
        val value = "a".repeat(32_768 - overhead)
        assertEquals(32_768, JsonOutputConstraint(JsonSchemaValue.String(listOf(value))).schemaJson.length)
        assertFailsWith<IllegalArgumentException> { JsonOutputConstraint(JsonSchemaValue.String(listOf(value + "a"))) }
    }

    @Test
    fun characterBudgetIncludesJsonEscapingAndRepeatedRequiredNames() {
        fun schema(name: String): JsonOutputConstraint =
            JsonOutputConstraint(JsonSchemaValue.Object(listOf(JsonSchemaProperty(name, JsonSchemaValue.Boolean))))

        val overhead = schema("").schemaJson.length
        // The name is emitted twice, with each control character using six JSON characters.
        val count = (32_768 - overhead) / 12
        val name = "\u0000".repeat(count)
        assertTrue(schema(name).schemaJson.length <= 32_768)
        assertFailsWith<IllegalArgumentException> { schema(name + "\u0000") }
    }

    private fun arrays(
        count: Int,
        leaf: JsonSchemaValue,
    ): JsonSchemaValue {
        var value = leaf
        repeat(count) { value = JsonSchemaValue.Array(value) }
        return value
    }
}
