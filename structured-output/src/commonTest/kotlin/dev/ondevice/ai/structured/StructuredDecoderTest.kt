package dev.ondevice.ai.structured

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import kotlinx.serialization.json.JsonNames
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class StructuredDecoderTest {
    @Test
    fun decodesOnlyCompleteSchemaValidatedObjects() {
        val result = assertIs<StructuredDecodeResult.Success<Person>>(structuredSchema<Person>().decode("""{"name":"Ada","age":7}"""))

        assertEquals(Person("Ada", 7), result.value)
        assertFalse(result.repaired)
    }

    @Test
    fun distinguishesRequiredNullableFieldsFromOptionalDefaultedFields() {
        val schema = structuredSchema<NullableFields>()
        val result = assertIs<StructuredDecodeResult.Success<NullableFields>>(schema.decode("""{"requiredNullable":null}"""))

        assertEquals(NullableFields(null), result.value)
        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("{}"))
        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("""{"requiredNullable":null,"defaulted":null}"""))
    }

    @Test
    fun requiredAnnotationRemainsRequiredDespiteDefaultValue() {
        val schema = structuredSchema<RequiredDefault>()

        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("{}"))
        val result = assertIs<StructuredDecodeResult.Success<RequiredDefault>>(schema.decode("""{"revision":9}"""))
        assertEquals(9, result.value.revision)
    }

    @Test
    fun enumNamesAreExactAndUnknownEnumsDoNotUseDefaults() {
        val schema = structuredSchema<EnumField>()
        val result = assertIs<StructuredDecodeResult.Success<EnumField>>(schema.decode("""{"state":"ready"}"""))

        assertEquals(State.READY, result.value.state)
        for (name in listOf("READY", "Ready", "unknown")) {
            assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("""{"state":"$name"}"""))
        }
        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("""{"state":null}"""))
    }

    @Test
    fun rejectsNumericAndBooleanCoercionBeforeDeserialization() {
        val schema = structuredSchema<Numbers>()
        val valid = assertIs<StructuredDecodeResult.Success<Numbers>>(schema.decode("""{"count":7,"enabled":true,"fraction":1.25}"""))
        assertEquals(Numbers(7, true, 1.25), valid.value)

        for (json in listOf(
            """{"count":"7","enabled":true,"fraction":1.25}""",
            """{"count":7.0,"enabled":true,"fraction":1.25}""",
            """{"count":7e0,"enabled":true,"fraction":1.25}""",
            """{"count":7,"enabled":"true","fraction":1.25}""",
            """{"count":7,"enabled":true,"fraction":"1.25"}""",
            """{"count":2147483648,"enabled":true,"fraction":1.25}""",
            """{"count":7,"enabled":true,"fraction":1e999}""",
        )) {
            assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode(json))
        }
    }

    @Test
    fun exactLongBoundariesSurvivePortableDecoding() {
        val schema = structuredSchema<LongField>()
        val maximum = assertIs<StructuredDecodeResult.Success<LongField>>(schema.decode("""{"value":9223372036854775807}"""))
        val minimum = assertIs<StructuredDecodeResult.Success<LongField>>(schema.decode("""{"value":-9223372036854775808}"""))

        assertEquals(Long.MAX_VALUE, maximum.value.value)
        assertEquals(Long.MIN_VALUE, minimum.value.value)
        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("""{"value":9223372036854775808}"""))
    }

    @Test
    fun unknownPropertiesFailEvenWhenSerializerAnnotationWouldIgnoreThem() {
        val result = structuredSchema<IgnoreAnnotated>().decode("""{"name":"Ada","private generated key":"private generated value"}""")
        val failure = assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, result)

        assertTrue(failure.issues.isNotEmpty())
        assertFalse(failure.issues.toString().contains("private generated"))
    }

    @Test
    fun alternativeNamesDoNotExpandTheDeclaredSchema() {
        val schema = structuredSchema<AlternativeName>()
        val result = assertIs<StructuredDecodeResult.Success<AlternativeName>>(schema.decode("""{"canonical":"Ada"}"""))

        assertEquals("Ada", result.value.canonical)
        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("""{"legacy":"Ada"}"""))
    }

    @Test
    fun duplicateKeysFailBeforeValidationOrSyntaxRepair() {
        val schema = structuredSchema<Person>()
        for (text in listOf(
            """{"name":"first","name":"second","age":7}""",
            "```json\n{\"name\":\"first\",\"name\":\"second\",\"age\":7,}\n```",
        )) {
            val failure = assertFailure(StructuredOutputFailureReason.DUPLICATE_PROPERTY, schema.decode(text))
            assertTrue(failure.issues.isEmpty())
        }
    }

    @Test
    fun repairsWholeFencesAndTrailingCommasThenValidatesAgain() {
        val text = "```json\n{\"name\":\"Ada\",\"age\":7,}\n```"
        val result = assertIs<StructuredDecodeResult.Success<Person>>(structuredSchema<Person>().decode(text))

        assertEquals(Person("Ada", 7), result.value)
        assertTrue(result.repaired)
    }

    @Test
    fun disablingRepairRejectsRepairableSyntax() {
        val schema = structuredSchema<Person>()
        val options = StructuredDecodingOptions(repairSyntax = false)

        assertFailure(StructuredOutputFailureReason.MALFORMED_JSON, schema.decode("""{"name":"Ada","age":7,}""", options))
        assertFailure(StructuredOutputFailureReason.MALFORMED_JSON, schema.decode("```json\n{\"name\":\"Ada\",\"age\":7}\n```", options))
    }

    @Test
    fun validJsonSemanticMismatchesAreNeverRepaired() {
        val schema = structuredSchema<Person>()

        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("""{"name":7,"age":7}"""))
        assertFailure(StructuredOutputFailureReason.SCHEMA_VIOLATION, schema.decode("""{"name":"Ada"}"""))
        assertFailure(StructuredOutputFailureReason.MALFORMED_JSON, schema.decode("""{"name":"Ada","age":}"""))
        assertFailure(StructuredOutputFailureReason.MALFORMED_JSON, schema.decode("""{"name":"Ada","age":7"""))
    }

    @Test
    fun syntaxInsideValidStringValuesIsPreserved() {
        val result =
            assertIs<StructuredDecodeResult.Success<Person>>(
                structuredSchema<Person>().decode("""{"name":"```json [,] {,}","age":7}"""),
            )

        assertEquals("```json [,] {,}", result.value.name)
        assertFalse(result.repaired)
    }

    @Test
    fun repairedSyntaxCannotBypassSchemaValidation() {
        val failure =
            assertFailure(
                StructuredOutputFailureReason.SCHEMA_VIOLATION,
                structuredSchema<Person>().decode("```json\n{\"name\":7,\"age\":7,}\n```"),
            )

        assertTrue(failure.issues.isNotEmpty())
    }

    @Test
    fun originalCharacterDepthAndNodeLimitsApplyBeforeDecoding() {
        val schema = structuredSchema<Person>()
        val bounded = StructuredDecodingOptions(limits = StructuredOutputLimits(maxCharacters = 8))
        assertFailure(StructuredOutputFailureReason.LIMIT_EXCEEDED, schema.decode("```json\n{}\n```", bounded))

        val nested = structuredSchema<Nested>()
        val text = """{"values":[[1]]}"""
        assertFailure(
            StructuredOutputFailureReason.LIMIT_EXCEEDED,
            nested.decode(text, StructuredDecodingOptions(limits = StructuredOutputLimits(maxDepth = 3))),
        )
        assertFailure(
            StructuredOutputFailureReason.LIMIT_EXCEEDED,
            nested.decode(text, StructuredDecodingOptions(limits = StructuredOutputLimits(maxNodes = 3))),
        )
        assertIs<StructuredDecodeResult.Success<Nested>>(
            nested.decode(text, StructuredDecodingOptions(limits = StructuredOutputLimits(maxDepth = 4, maxNodes = 4))),
        )
    }

    @Test
    fun serializerFailuresHaveNoInputDiagnosticsOrPartialValue() {
        val serializer = ThrowingStringSerializer { throw SerializationException("private model output") }
        val failure = assertFailure(StructuredOutputFailureReason.DESERIALIZATION_FAILED, structuredSchema(serializer).decode("\"value\""))

        assertTrue(failure.issues.isEmpty())
    }

    @Test
    fun cancellationFromTrustedSerializerPropagatesUnchanged() {
        val cancellation = CancellationException("cancelled")
        val serializer = ThrowingStringSerializer { throw cancellation }

        val actual = assertFailsWith<CancellationException> { structuredSchema(serializer).decode("\"value\"") }
        assertSame(cancellation, actual)
    }

    @Test
    fun programmingErrorsFromTrustedSerializerPropagateUnchanged() {
        val bug = IllegalStateException("serializer bug")
        val serializer = ThrowingStringSerializer { throw bug }

        val actual = assertFailsWith<IllegalStateException> { structuredSchema(serializer).decode("\"value\"") }
        assertSame(bug, actual)
    }

    private fun assertFailure(
        reason: StructuredOutputFailureReason,
        result: StructuredDecodeResult<*>,
    ): StructuredDecodeResult.Failure = assertIs<StructuredDecodeResult.Failure>(result).also { assertEquals(reason, it.reason) }

    @Serializable
    private data class Person(
        val name: String,
        val age: Int,
    )

    @Serializable
    private data class NullableFields(
        val requiredNullable: String?,
        val defaulted: String = "default",
    )

    @Serializable
    private data class RequiredDefault(
        @Required val revision: Int = 7,
    )

    @Serializable
    private data class EnumField(
        val state: State = State.READY,
    )

    @Serializable
    private enum class State {
        @SerialName("ready")
        READY,
        DONE,
    }

    @Serializable
    private data class Numbers(
        val count: Int,
        val enabled: Boolean,
        val fraction: Double,
    )

    @Serializable
    private data class LongField(
        val value: Long,
    )

    @Serializable
    @JsonIgnoreUnknownKeys
    private data class IgnoreAnnotated(
        val name: String,
    )

    @Serializable
    private data class AlternativeName(
        @JsonNames("legacy") val canonical: String,
    )

    @Serializable
    private data class Nested(
        val values: List<List<Int>>,
    )

    private class ThrowingStringSerializer(
        private val decoded: () -> String,
    ) : KSerializer<String> {
        override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("SyntheticString", PrimitiveKind.STRING)

        override fun deserialize(decoder: Decoder): String {
            decoder.decodeString()
            return decoded()
        }

        override fun serialize(
            encoder: Encoder,
            value: String,
        ) = encoder.encodeString(value)
    }
}
