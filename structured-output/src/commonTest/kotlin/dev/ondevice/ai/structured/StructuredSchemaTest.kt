package dev.ondevice.ai.structured

import kotlinx.serialization.Contextual
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.buildSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.jvm.JvmInline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class, InternalSerializationApi::class)
class StructuredSchemaTest {
    @Test
    fun schemaPreservesSerializedNamesRequirednessAndNullability() {
        val schema = structuredSchema<Profile>().jsonSchema
        val properties = schema.getValue("properties").jsonObject
        assertEquals(setOf("user/name", "alias", "note", "forced"), properties.keys)
        assertEquals(
            listOf("user/name", "alias", "forced"),
            schema.getValue("required").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("false", schema.getValue("additionalProperties").jsonPrimitive.content)
        assertEquals("https://json-schema.org/draft/2020-12/schema", schema.getValue("\$schema").jsonPrimitive.content)
        assertEquals(
            "string",
            properties
                .getValue("user/name")
                .jsonObject
                .getValue("type")
                .jsonPrimitive.content,
        )
        val nullableAlternatives =
            properties
                .getValue("alias")
                .jsonObject
                .getValue("anyOf")
                .jsonArray
        assertEquals(
            listOf("string", "null"),
            nullableAlternatives.map {
                it.jsonObject
                    .getValue("type")
                    .jsonPrimitive.content
            },
        )
        assertFalse("default" in properties.getValue("note").jsonObject)
    }

    @Test
    fun missingNullableFieldIsStillRequiredAndOptionalDefaultMayBeAbsent() {
        val schema = structuredSchema<Profile>()
        val valid = Json.parseToJsonElement("""{"user/name":"Ada","alias":null,"forced":"yes"}""")
        assertTrue(schema.validate(valid).isEmpty())
        assertEquals(
            listOf(ValidationIssue("/alias", ValidationIssueReason.MISSING_PROPERTY)),
            schema.validate(Json.parseToJsonElement("""{"user/name":"Ada","forced":"yes"}""")),
        )
    }

    @Test
    fun explicitNullDoesNotBecomeAnOptionalNonNullDefault() {
        val issues =
            structuredSchema<Profile>().validate(
                Json.parseToJsonElement("""{"user/name":"Ada","alias":null,"note":null,"forced":"yes"}"""),
            )
        assertEquals(listOf(ValidationIssue("/note", ValidationIssueReason.TYPE_MISMATCH)), issues)
    }

    @Test
    fun requiredAnnotationOverridesTheDefaultValue() {
        val issues = structuredSchema<Profile>().validate(Json.parseToJsonElement("""{"user/name":"Ada","alias":null}"""))
        assertEquals(listOf(ValidationIssue("/forced", ValidationIssueReason.MISSING_PROPERTY)), issues)
    }

    @Test
    fun classAnnotationCannotPermitUnknownGeneratedProperties() {
        val issues = structuredSchema<PermissiveDto>().validate(Json.parseToJsonElement("""{"value":1,"private-secret":2}"""))
        assertEquals(listOf(ValidationIssue("", ValidationIssueReason.UNKNOWN_PROPERTY)), issues)
        assertFalse(issues.toString().contains("private-secret"))
    }

    @Test
    fun transientFieldsAreUnknownToTheSchema() {
        val issues =
            structuredSchema<Profile>().validate(
                Json.parseToJsonElement("""{"user/name":"Ada","alias":null,"forced":"yes","cache":"secret"}"""),
            )
        assertEquals(listOf(ValidationIssue("", ValidationIssueReason.UNKNOWN_PROPERTY)), issues)
    }

    @Test
    fun enumNamesUseSerialNameAndDoNotAcceptAlternativeNames() {
        val schema = structuredSchema<State>()
        assertEquals(
            listOf("ready", "WAITING"),
            schema.jsonSchema
                .getValue("enum")
                .jsonArray
                .map { it.jsonPrimitive.content },
        )
        assertTrue(schema.validate(JsonPrimitive("ready")).isEmpty())
        for (invalid in listOf("READY", "Ready", "available")) {
            assertEquals(listOf(ValidationIssue("", ValidationIssueReason.INVALID_VALUE)), schema.validate(JsonPrimitive(invalid)))
        }
        assertEquals(
            listOf(ValidationIssue("", ValidationIssueReason.TYPE_MISMATCH)),
            schema.validate(JsonPrimitive(0)),
        )
    }

    @Test
    fun propertyAlternativeNamesDoNotBypassClosedObjectValidation() {
        val issues = structuredSchema<Aliased>().validate(Json.parseToJsonElement("""{"legacy":1}"""))
        assertEquals(
            listOf(
                ValidationIssue("/value", ValidationIssueReason.MISSING_PROPERTY),
                ValidationIssue("", ValidationIssueReason.UNKNOWN_PROPERTY),
            ),
            issues,
        )
    }

    @Test
    fun signedIntegerLimitsUseExactLongArithmetic() {
        assertAccepted<Byte>("-128", "127")
        assertRejected<Byte>("-129", "128")
        assertAccepted<Short>("-32768", "32767")
        assertRejected<Short>("-32769", "32768")
        assertAccepted<Int>("-2147483648", "2147483647")
        assertRejected<Int>("-2147483649", "2147483648")
        assertAccepted<Long>("-9223372036854775808", "9223372036854775807", "9007199254740993", "0", "-0")
        assertRejected<Long>("-9223372036854775809", "9223372036854775808", "18446744073709551616")
        val schema = structuredSchema<Long>().jsonSchema
        assertEquals("-9223372036854775808", schema.getValue("minimum").jsonPrimitive.content)
        assertEquals("9223372036854775807", schema.getValue("maximum").jsonPrimitive.content)
    }

    @Test
    fun integersRejectNonCanonicalNotationAndQuotedCoercion() {
        assertRejected<Int>("1.0", "1e0", "1E1", "+1", "01", "-01", "--1", "", "true")
        assertEquals(
            listOf(ValidationIssue("", ValidationIssueReason.TYPE_MISMATCH)),
            structuredSchema<Int>().validate(JsonPrimitive("1")),
        )
    }

    @Test
    fun floatingPointValuesRequireValidNumberTokensAndFiniteConversion() {
        assertAccepted<Float>("0", "-0.25", "1e3", "3.4028235e38")
        assertAccepted<Double>("0", "-1.25e-10", "1.7976931348623157e308")
        assertRejected<Float>("3.5e38", "1e999", "NaN", "Infinity", "+1", ".1", "1.", "01", "1e", "1e+", "--1")
        assertRejected<Double>("1e999", "NaN", "-Infinity")
        assertEquals(
            listOf(ValidationIssue("", ValidationIssueReason.TYPE_MISMATCH)),
            structuredSchema<Double>().validate(JsonPrimitive("1.25")),
        )
    }

    @Test
    fun booleansRejectQuotedAndNumericCoercion() {
        val schema = structuredSchema<Boolean>()
        assertTrue(schema.validate(JsonPrimitive(true)).isEmpty())
        assertTrue(schema.validate(JsonPrimitive(false)).isEmpty())
        for (value in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonNull, JsonUnquotedLiteral("TRUE"))) {
            assertTrue(schema.validate(value).isNotEmpty())
        }
    }

    @Test
    fun charsRequireOneValidUtf16Unit() {
        val schema = structuredSchema<Char>()
        assertTrue(schema.validate(JsonPrimitive("é")).isEmpty())
        for (value in listOf("", "ab", "😀", "\uD800", "\uDC00")) {
            assertEquals(listOf(ValidationIssue("", ValidationIssueReason.INVALID_VALUE)), schema.validate(JsonPrimitive(value)))
        }
    }

    @Test
    fun stringsRejectUnpairedSurrogatesButAcceptACompletePair() {
        val schema = structuredSchema<String>()
        assertTrue(schema.validate(JsonPrimitive("😀")).isEmpty())
        assertEquals(listOf(ValidationIssue("", ValidationIssueReason.INVALID_VALUE)), schema.validate(JsonPrimitive("\uD800")))
    }

    @Test
    fun nestedListsValidateElementsWithStableJsonPointers() {
        val schema = structuredSchema<List<List<Int?>>>()
        assertTrue(schema.validate(Json.parseToJsonElement("[[1,null],[]]")).isEmpty())
        assertEquals(
            listOf(ValidationIssue("/0/1", ValidationIssueReason.TYPE_MISMATCH)),
            schema.validate(Json.parseToJsonElement("""[[1,"secret"]]""")),
        )
    }

    @Test
    fun knownNamesUseJsonPointerEscapingAndUnknownNamesStayPrivate() {
        val schema = structuredSchema<Escaped>()
        assertEquals(
            listOf(ValidationIssue("/a~0~1b", ValidationIssueReason.TYPE_MISMATCH)),
            schema.validate(Json.parseToJsonElement("""{"a~/b":"secret"}""")),
        )
        val issues = structuredSchema<Nested>().validate(Json.parseToJsonElement("""{"child":{"value":1,"secret/key":2}}"""))
        assertEquals(listOf(ValidationIssue("/child", ValidationIssueReason.UNKNOWN_PROPERTY)), issues)
        assertFalse(issues.toString().contains("secret"))
    }

    @Test
    fun nullableRootAcceptsNullWithoutLosingItsNonNullShape() {
        val schema = structuredSchema<Int?>()
        assertTrue(schema.validate(JsonNull).isEmpty())
        assertTrue(schema.validate(JsonPrimitive(1)).isEmpty())
        assertEquals(listOf(ValidationIssue("", ValidationIssueReason.TYPE_MISMATCH)), schema.validate(JsonPrimitive("1")))
    }

    @Test
    fun objectSingletonIsClosedAndEmpty() {
        val schema = structuredSchema<Empty>()
        assertTrue(schema.validate(JsonObject(emptyMap())).isEmpty())
        assertEquals(
            listOf(ValidationIssue("", ValidationIssueReason.UNKNOWN_PROPERTY)),
            schema.validate(JsonObject(mapOf("unexpected" to JsonNull))),
        )
    }

    @Test
    fun sameGenericSerialNameDoesNotConfuseDifferentTypeArguments() {
        val schema = structuredSchema<GenericPair>()
        assertTrue(schema.validate(Json.parseToJsonElement("""{"number":{"value":1},"text":{"value":"one"}}""")).isEmpty())
        assertEquals(
            listOf(ValidationIssue("/text/value", ValidationIssueReason.TYPE_MISMATCH)),
            schema.validate(Json.parseToJsonElement("""{"number":{"value":1},"text":{"value":1}}""")),
        )
    }

    @Test
    fun recursiveAndMutuallyRecursiveSchemasFailBeforeGeneration() {
        assertUnsupported(UnsupportedSchemaReason.RECURSION) { structuredSchema<Recursive>() }
        assertUnsupported(UnsupportedSchemaReason.RECURSION) { structuredSchema<MutualA>() }
    }

    @Test
    fun allMapsAndPolymorphicOrContextualTypesAreUnsupported() {
        assertUnsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND) { structuredSchema<Map<String, Int>>() }
        assertUnsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND) { structuredSchema<Map<Int, String>>() }
        assertUnsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND) { structuredSchema<Variant>() }
        assertUnsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND) { structuredSchema<ContextualDto>() }
    }

    @Test
    fun inlineAndUnsignedDescriptorsAreUnsupported() {
        assertUnsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND) { structuredSchema<Value>() }
        assertUnsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND) { structuredSchema<UInt>() }
        assertUnsupported(UnsupportedSchemaReason.UNSUPPORTED_KIND) { structuredSchema<ULong>() }
    }

    @Test
    fun compilerDepthAndNodeBudgetsIncludeTheRoot() {
        structuredSchema<Int>(SchemaLimits(maxDepth = 1, maxNodes = 1))
        assertUnsupported(UnsupportedSchemaReason.DEPTH_LIMIT) { structuredSchema<List<Int>>(SchemaLimits(maxDepth = 1)) }
        assertUnsupported(UnsupportedSchemaReason.SIZE_LIMIT) { structuredSchema<List<Int>>(SchemaLimits(maxNodes = 1)) }
        structuredSchema<List<Int>>(SchemaLimits(maxDepth = 2, maxNodes = 2))
    }

    @Test
    fun compilerPropertyAndEnumBudgetsAreAggregateAcrossTheTree() {
        assertUnsupported(UnsupportedSchemaReason.SIZE_LIMIT) { structuredSchema<Nested>(SchemaLimits(maxProperties = 1)) }
        assertUnsupported(UnsupportedSchemaReason.SIZE_LIMIT) { structuredSchema<List<State>>(SchemaLimits(maxEnumValues = 1)) }
        assertUnsupported(UnsupportedSchemaReason.SIZE_LIMIT) { structuredSchema<TwoStates>(SchemaLimits(maxEnumValues = 3)) }
        structuredSchema<TwoStates>(SchemaLimits(maxEnumValues = 4))
    }

    @Test
    fun schemaCharacterBudgetIncludesTheRenderedSchema() {
        val schema = structuredSchema<Int>()
        val size = schema.jsonSchema.toString().length
        structuredSchema<Int>(SchemaLimits(maxSchemaCharacters = size))
        assertUnsupported(UnsupportedSchemaReason.SIZE_LIMIT) { structuredSchema<Int>(SchemaLimits(maxSchemaCharacters = size - 1)) }
    }

    @Test
    fun malformedListAndEmptyEnumDescriptorsFailSafely() {
        assertUnsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR) {
            structuredSchema(descriptorSerializer(buildSerialDescriptor("BrokenList", StructureKind.LIST)))
        }
        assertUnsupported(UnsupportedSchemaReason.INVALID_DESCRIPTOR) {
            structuredSchema(descriptorSerializer(buildSerialDescriptor("EmptyEnum", SerialKind.ENUM)))
        }
    }

    @Test
    fun validationDepthAndNodeBudgetsIncludeTheRoot() {
        val schema = structuredSchema<List<Int>>()
        assertEquals(
            listOf(ValidationIssue("/0", ValidationIssueReason.LIMIT_EXCEEDED)),
            schema.validate(JsonArray(listOf(JsonPrimitive(1))), StructuredOutputLimits(maxDepth = 1)),
        )
        assertEquals(
            listOf(ValidationIssue("/1", ValidationIssueReason.LIMIT_EXCEEDED)),
            schema.validate(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2))), StructuredOutputLimits(maxNodes = 2)),
        )
        assertTrue(schema.validate(JsonArray(listOf(JsonPrimitive(1))), StructuredOutputLimits(maxDepth = 2, maxNodes = 2)).isEmpty())
    }

    @Test
    fun characterBudgetAccountsForEscapesAndDoesNotCopyLargeValuesIntoIssues() {
        val schema = structuredSchema<String>()
        assertTrue(schema.validate(JsonPrimitive("\n"), StructuredOutputLimits(maxCharacters = 4)).isEmpty())
        assertEquals(
            listOf(ValidationIssue("", ValidationIssueReason.LIMIT_EXCEEDED)),
            schema.validate(JsonPrimitive("\n"), StructuredOutputLimits(maxCharacters = 3)),
        )
        val issues = schema.validate(JsonPrimitive("private".repeat(100)), StructuredOutputLimits(maxCharacters = 8))
        assertEquals(listOf(ValidationIssue("", ValidationIssueReason.LIMIT_EXCEEDED)), issues)
        assertFalse(issues.toString().contains("private"))
    }

    @Test
    fun validationIssueBudgetStopsCollection() {
        val issues =
            structuredSchema<List<Int>>().validate(
                JsonArray(List(100) { JsonPrimitive("private-$it") }),
                StructuredOutputLimits(maxIssues = 2),
            )
        assertEquals(
            listOf(
                ValidationIssue("/0", ValidationIssueReason.TYPE_MISMATCH),
                ValidationIssue("/1", ValidationIssueReason.TYPE_MISMATCH),
            ),
            issues,
        )
    }

    private inline fun <reified T> assertAccepted(vararg values: String) {
        val schema = structuredSchema<T>()
        values.forEach { assertTrue(schema.validate(JsonUnquotedLiteral(it)).isEmpty(), "Expected accepted numeric token") }
    }

    private inline fun <reified T> assertRejected(vararg values: String) {
        val schema = structuredSchema<T>()
        values.forEach {
            assertEquals(listOf(ValidationIssue("", ValidationIssueReason.INVALID_VALUE)), schema.validate(JsonUnquotedLiteral(it)))
        }
    }

    private fun assertUnsupported(
        reason: UnsupportedSchemaReason,
        block: () -> Unit,
    ) {
        assertEquals(reason, assertFailsWith<UnsupportedSchemaException>(block = block).reason)
    }

    private fun descriptorSerializer(descriptor: SerialDescriptor): KSerializer<Unit> =
        object : KSerializer<Unit> {
            override val descriptor: SerialDescriptor = descriptor

            override fun serialize(
                encoder: Encoder,
                value: Unit,
            ): Unit = error("Not used")

            override fun deserialize(decoder: Decoder): Unit = error("Not used")
        }

    @Serializable
    private data class Profile(
        @SerialName("user/name") val name: String,
        val alias: String?,
        val note: String = "default",
        @Required val forced: String = "required",
        @Transient val cache: String = "hidden",
    )

    @Serializable
    @JsonIgnoreUnknownKeys
    private data class PermissiveDto(
        val value: Int,
    )

    @Serializable
    private data class Aliased(
        @JsonNames("legacy") val value: Int,
    )

    @Serializable
    private enum class State {
        @SerialName("ready")
        @JsonNames("available")
        READY,
        WAITING,
    }

    @Serializable
    private data class Escaped(
        @SerialName("a~/b") val value: Int,
    )

    @Serializable
    private data class Nested(
        val child: PermissiveDto,
    )

    @Serializable
    private object Empty

    @Serializable
    private data class Box<T>(
        val value: T,
    )

    @Serializable
    private data class GenericPair(
        val number: Box<Int>,
        val text: Box<String>,
    )

    @Serializable
    private data class Recursive(
        val child: Recursive? = null,
    )

    @Serializable
    private data class MutualA(
        val child: MutualB? = null,
    )

    @Serializable
    private data class MutualB(
        val child: MutualA? = null,
    )

    @Serializable
    private sealed interface Variant {
        @Serializable
        data class One(
            val value: Int,
        ) : Variant
    }

    private class ContextualValue

    @Serializable
    private data class ContextualDto(
        @Contextual val value: ContextualValue,
    )

    @Serializable
    @JvmInline
    private value class Value(
        val value: Int,
    )

    @Serializable
    private data class TwoStates(
        val first: State,
        val second: State,
    )
}
