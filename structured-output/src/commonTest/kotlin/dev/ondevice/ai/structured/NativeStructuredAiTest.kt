package dev.ondevice.ai.structured

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ConstrainedInferenceProvider
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.JsonConstraintRequirement
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaValue
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.RejectionReason
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.routing.preferLocal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class NativeStructuredAiTest {
    private val native = StructuredGenerationOptions(mode = StructuredGenerationMode.NATIVE_REQUIRED, maxCorrectionAttempts = 0)

    @Test
    fun originalOptionsConstructorKeepsValidatedPromptMode() {
        assertEquals(StructuredGenerationMode.VALIDATED_PROMPT, StructuredGenerationOptions().mode)
        assertEquals(512, StructuredGenerationOptions(512, 0).maxOutputTokens)
        assertEquals(StructuredGenerationMode.NATIVE_REQUIRED, native.mode)
    }

    @Test
    fun compatibleNativeReceivesSchemaInCountAndStream() =
        runTest {
            val p = NativeProvider()
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer", options = native)
            assertEquals(Answer(42), assertIs<StructuredResult.Success<Answer>>(result).response.value)
            assertTrue(Capability.STRUCTURED_OUTPUT in p.requests.single().requiredCapabilities)
            assertSame(p.counted.single().outputConstraint, p.requests.single().outputConstraint)
            assertSame(p.checked.single(), p.requests.single().outputConstraint)
            val schema =
                Json.parseToJsonElement(
                    p.requests
                        .single()
                        .outputConstraint!!
                        .schemaJson,
                ) as JsonObject
            assertEquals(JsonPrimitive("object"), schema["type"])
        }

    @Test
    fun plainProviderCannotSilentlyHandleNativeRequired() =
        runTest {
            val p = PlainProvider()
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer", options = native)
            val error = assertIs<StructuredFailure.Inference>(assertIs<StructuredResult.Failure>(result).error)
            val rejected = assertIs<InferenceFailure.NoEligibleProvider>(error.error)
            assertEquals(RejectionReason.MISSING_CAPABILITY, rejected.rejections.single().reason)
            assertTrue(p.counted.isEmpty() && p.requests.isEmpty())
        }

    @Test
    fun validatedPromptModeDoesNotAttachNativeConstraint() =
        runTest {
            val p = NativeProvider()
            assertIs<StructuredResult.Success<Answer>>(
                StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer"),
            )
            assertTrue(p.checked.isEmpty())
            assertEquals(null, p.requests.single().outputConstraint)
        }

    @Test
    fun unsupportedNativeRangeDoesNotCountOrGenerate() =
        runTest {
            val p = NativeProvider()
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Long>("large identifier", options = native)
            val error = assertIs<StructuredFailure.Inference>(assertIs<StructuredResult.Failure>(result).error)
            assertEquals(
                RejectionReason.CONSTRAINT_UNSUPPORTED,
                assertIs<InferenceFailure.NoEligibleProvider>(error.error).rejections.single().reason,
            )
            assertTrue(p.counted.isEmpty() && p.requests.isEmpty())
            assertTrue(JsonConstraintRequirement.WIDE_INTEGER in p.checked.single().requirements)
        }

    @Test
    fun deniedRemoteCannotInspectSchemaInNativeMode() =
        runTest {
            val p = NativeProvider(location = ExecutionLocation.REMOTE)
            assertIs<StructuredResult.Failure>(
                StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("private", options = native),
            )
            assertEquals(0, p.statusCalls)
            assertTrue(p.checked.isEmpty() && p.counted.isEmpty() && p.requests.isEmpty())
        }

    @Test
    fun compatibleApprovedCloudCanBeSelectedAfterIncompatibleLocalPreflight() =
        runTest {
            val local = NativeProvider("local").apply { unsupported = true }
            val cloud = NativeProvider("cloud", ExecutionLocation.REMOTE)
            val result =
                StructuredAi(listOf(local, cloud), StandardTestDispatcher(testScheduler)).generate<Answer>(
                    "answer",
                    policy = preferLocal(setOf(cloud.descriptor.id)),
                    options = native,
                )
            assertEquals(cloud.descriptor, assertIs<StructuredResult.Success<Answer>>(result).response.attempt.provider)
            assertTrue(local.counted.isEmpty() && local.requests.isEmpty())
        }

    @Test
    fun nativeModeDisablesSyntaxRepairAndStillValidatesTypes() =
        runTest {
            for ((text, reason) in listOf(
                "```json\n{\"value\":42}\n```" to StructuredOutputFailureReason.MALFORMED_JSON,
                "{\"value\":42,}" to StructuredOutputFailureReason.MALFORMED_JSON,
                "{\"value\":\"42\"}" to StructuredOutputFailureReason.SCHEMA_VIOLATION,
                "{\"value\":42,\"extra\":0}" to StructuredOutputFailureReason.SCHEMA_VIOLATION,
            )) {
                val p = NativeProvider().apply { responses += text }
                val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer", options = native)
                assertEquals(reason, assertIs<StructuredFailure.InvalidOutput>(assertIs<StructuredResult.Failure>(result).error).reason)
                assertEquals(1, p.requests.size)
            }
        }

    @Test
    fun correctionsKeepNativeConstraintAndOriginalProvider() =
        runTest {
            val p = NativeProvider().apply { responses += "{}" }
            val other = NativeProvider("other")
            val result =
                StructuredAi(listOf(p, other), StandardTestDispatcher(testScheduler)).generate<Answer>(
                    "answer",
                    options = StructuredGenerationOptions(mode = StructuredGenerationMode.NATIVE_REQUIRED),
                )
            val response = assertIs<StructuredResult.Success<Answer>>(result).response
            assertEquals(1, response.correctionAttempts)
            assertFalse(response.repaired)
            assertSame(p.requests[0].outputConstraint, p.requests[1].outputConstraint)
            assertEquals(2, p.checked.size)
            assertEquals(0, other.statusCalls)
        }

    @Test
    fun constraintConversionPreservesAllDeclaredPrimitiveShapes() {
        val c = structuredSchema<AllTypes>().toOutputConstraint()
        assertTrue(
            c.requirements.containsAll(
                setOf(JsonConstraintRequirement.NULLABLE, JsonConstraintRequirement.WIDE_INTEGER, JsonConstraintRequirement.CHARACTER),
            ),
        )
        val root = assertIs<JsonSchemaValue.Object>(c.root)
        val fields = root.properties.associateBy { it.name }
        assertEquals(12, fields.size)
        assertIs<JsonSchemaValue.Integer>(fields.getValue("byte").value)
        assertIs<JsonSchemaValue.Integer>(fields.getValue("short").value)
        assertIs<JsonSchemaValue.Integer>(fields.getValue("int").value)
        assertEquals(Long.MAX_VALUE, assertIs<JsonSchemaValue.Integer>(fields.getValue("long").value).maximum)
        assertIs<JsonSchemaValue.Number>(fields.getValue("float").value)
        assertIs<JsonSchemaValue.Number>(fields.getValue("double").value)
        assertSame(JsonSchemaValue.Character, fields.getValue("char").value)
        assertIs<JsonSchemaValue.Nullable>(fields.getValue("nullable").value)
        assertEquals(listOf("ONE", "TWO"), assertIs<JsonSchemaValue.String>(fields.getValue("enum").value).enumValues)
        assertFalse(fields.getValue("list").required)
    }

    @Serializable private data class Answer(
        val value: Int,
    )

    @Serializable private enum class Choice { ONE, TWO }

    @Serializable private data class AllTypes(
        val byte: Byte,
        val short: Short,
        val int: Int,
        val long: Long,
        val float: Float,
        val double: Double,
        val char: Char,
        val string: String,
        val bool: Boolean,
        val nullable: String?,
        val enum: Choice,
        val list: List<Int> = emptyList(),
    )

    private open class PlainProvider(
        id: String = "local",
        location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
    ) : InferenceProvider {
        override val descriptor = ProviderDescriptor(ProviderId(id), location)
        var features = setOf(Capability.TEXT_GENERATION, Capability.STREAMING)
        var statusCalls = 0
        val counted = mutableListOf<GenerationRequest>()
        val requests = mutableListOf<GenerationRequest>()
        val responses = ArrayDeque<String>()

        override suspend fun status(): ProviderStatus {
            statusCalls++
            return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(65536, features))
        }

        override suspend fun countTokens(request: GenerationRequest): TokenCount {
            counted += request
            return TokenCount(1)
        }

        override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
            flow {
                requests += request
                emit(ProviderEvent.TextDelta(if (responses.isEmpty()) "{\"value\":42}" else responses.removeFirst()))
                emit(ProviderEvent.Completed())
            }
    }

    private class NativeProvider(
        id: String = "local",
        location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
    ) : PlainProvider(id, location),
        ConstrainedInferenceProvider {
        val checked = mutableListOf<JsonOutputConstraint>()
        var unsupported = false

        init {
            features += Capability.STRUCTURED_OUTPUT
        }

        override suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport {
            checked += constraint
            return if (unsupported ||
                JsonConstraintRequirement.WIDE_INTEGER in constraint.requirements ||
                JsonConstraintRequirement.CHARACTER in constraint.requirements
            ) {
                ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE)
            } else {
                ConstraintSupport.Supported
            }
        }
    }
}
