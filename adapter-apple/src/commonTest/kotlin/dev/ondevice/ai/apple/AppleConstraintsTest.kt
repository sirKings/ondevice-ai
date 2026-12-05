package dev.ondevice.ai.apple

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaProperty
import dev.ondevice.ai.core.JsonSchemaValue
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.TokenAccuracy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppleConstraintsTest {
    @Test
    fun legacyBackendsKeepTextOnlyCapabilitiesAndRejectConstrainedDirectCalls() =
        runTest {
            val backend = ConstraintTextBackend()
            val provider = AppleProvider(backend)
            assertFalse(Capability.STRUCTURED_OUTPUT in provider.status().capabilities.features)
            assertTrue(Capability.STREAMING in provider.status().capabilities.features)
            assertEquals(
                ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNAVAILABLE_BACKEND),
                provider.checkConstraint(constraint),
            )
            val request = GenerationRequest("private input", constraint)
            assertInvalid { provider.countTokens(request) }
            assertInvalid { provider.stream(request).toList() }
            assertEquals(0, backend.textCounts)
            assertEquals(0, backend.textStreams)
        }

    @Test
    fun optionalStructuredBackendAdvertisesCapabilityWithoutChangingPccDestination() =
        runTest {
            val backend = ConstraintBackend(AppleModelMode.PRIVATE_CLOUD_COMPUTE)
            val provider = AppleProvider(backend)
            assertTrue(Capability.STRUCTURED_OUTPUT in provider.status().capabilities.features)
            assertTrue(Capability.STREAMING in provider.status().capabilities.features)
            assertEquals(ExecutionLocation.REMOTE, provider.descriptor.location)
            assertEquals("apple-pcc", provider.descriptor.id.value)
        }

    @Test
    fun unsafeNumericRangesAndKotlinCharsAreRejectedBeforeNativePreflight() =
        runTest {
            val backend = ConstraintBackend()
            val provider = AppleProvider(backend)
            val wide = JsonOutputConstraint(JsonSchemaValue.Integer(Long.MIN_VALUE, Long.MAX_VALUE))
            val char = JsonOutputConstraint(JsonSchemaValue.Character)
            assertEquals(ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE), provider.checkConstraint(wide))
            assertEquals(ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE), provider.checkConstraint(char))
            for (value in listOf(wide, char)) {
                val request = GenerationRequest("private input", value)
                assertInvalid { provider.countTokens(request) }
                assertInvalid { provider.stream(request).toList() }
            }
            assertEquals(0, backend.schemaChecks)
            assertEquals(0, backend.structuredCounts)
            assertEquals(0, backend.structuredStreams)
        }

    @Test
    fun structuredRequestsUseSchemaAwareCountingAndReplaceableJsonSnapshots() =
        runTest {
            val backend = ConstraintBackend()
            val provider = AppleProvider(backend)
            val request = GenerationRequest("private input", constraint, maxOutputTokens = 17)
            val count = provider.countTokens(request)
            assertEquals(42, count.tokens)
            assertEquals(TokenAccuracy.ESTIMATED, count.accuracy)
            val events = provider.stream(request).toList()
            assertEquals(
                listOf("{\"name\":\"a\"}", "{\"name\":\"ab\"}"),
                events.filterIsInstance<ProviderEvent.TextSnapshot>().map { it.text },
            )
            assertIs<ProviderEvent.Completed>(events.last())
            assertEquals(constraint.schemaJson, backend.lastSchema)
            assertEquals(17, backend.lastOutputCap)
            assertEquals(2, backend.schemaChecks)
            assertEquals(1, backend.structuredCounts)
            assertEquals(1, backend.structuredStreams)
            assertEquals(0, backend.textCounts)
            assertEquals(0, backend.textStreams)
        }

    @Test
    fun unsupportedNullableSchemaCannotSilentlyBecomeText() =
        runTest {
            val backend = ConstraintBackend()
            backend.schemaAction = { it.onUnsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE) }
            val provider = AppleProvider(backend)
            val nullable = JsonOutputConstraint(JsonSchemaValue.Nullable(JsonSchemaValue.String()))
            assertEquals(ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE), provider.checkConstraint(nullable))
            assertInvalid { provider.countTokens(GenerationRequest("input", nullable)) }
            assertInvalid { provider.stream(GenerationRequest("input", nullable)).toList() }
            assertEquals(0, backend.structuredCounts)
            assertEquals(0, backend.structuredStreams)
            assertEquals(0, backend.textCounts)
            assertEquals(0, backend.textStreams)
        }

    @Test
    fun schemaCallbackHasOneShotOwnershipAndTypedOperationalFailures() =
        runTest {
            val backend = ConstraintBackend()
            backend.schemaAction = {
                it.onSupported()
                it.onUnsupported(ConstraintUnsupportedReason.UNSUPPORTED_SHAPE)
                it.onFailure(FailureReason.NETWORK)
            }
            val provider = AppleProvider(backend)
            assertIs<ConstraintSupport.Supported>(provider.checkConstraint(constraint))
            assertEquals(1, backend.lastOperation.cancellations)
            backend.schemaAction = { it.onFailure(FailureReason.BLOCKED) }
            val failure = assertFailsWith<ProviderException> { provider.checkConstraint(constraint) }
            assertEquals(FailureReason.BLOCKED, failure.failure.reason)
        }

    @Test
    fun cancelledSchemaPreflightIgnoresLateCallbacksAndNeverStartsInference() =
        runTest {
            val backend = ConstraintBackend()
            var callback: AppleSchemaCallback? = null
            backend.schemaAction = { callback = it }
            val provider = AppleProvider(backend)
            val job = launch { provider.stream(GenerationRequest("input", constraint)).toList() }
            runCurrent()
            job.cancel()
            job.join()
            callback!!.onSupported()
            callback!!.onFailure(FailureReason.NETWORK)
            assertEquals(1, backend.lastOperation.cancellations)
            assertEquals(0, backend.structuredStreams)
        }

    @Test
    fun directOperationsRepeatNativeSchemaPreflight() =
        runTest {
            val backend = ConstraintBackend()
            val provider = AppleProvider(backend)
            assertIs<ConstraintSupport.Supported>(provider.checkConstraint(constraint))
            backend.schemaAction = { it.onUnsupported(ConstraintUnsupportedReason.UNAVAILABLE_BACKEND) }
            assertInvalid { provider.countTokens(GenerationRequest("input", constraint)) }
            assertInvalid { provider.stream(GenerationRequest("input", constraint)).toList() }
            assertEquals(3, backend.schemaChecks)
            assertEquals(0, backend.structuredCounts)
            assertEquals(0, backend.structuredStreams)
        }

    private suspend fun assertInvalid(block: suspend () -> Unit) {
        assertEquals(FailureReason.INVALID_REQUEST, assertFailsWith<ProviderException> { block() }.failure.reason)
    }

    private val constraint = JsonOutputConstraint(JsonSchemaValue.Object(listOf(JsonSchemaProperty("name", JsonSchemaValue.String()))))
}

private open class ConstraintTextBackend(
    override val mode: AppleModelMode = AppleModelMode.ON_DEVICE,
) : AppleBackend {
    var textCounts = 0
    var textStreams = 0

    override fun status(callback: AppleStatusCallback): AppleOperation {
        callback.onStatus(AppleAvailability.AVAILABLE, 4_096)
        return ConstraintOperation()
    }

    override fun countTokens(
        prompt: String,
        callback: AppleTokenCountCallback,
    ): AppleOperation {
        textCounts++
        callback.onCount(1, true)
        return ConstraintOperation()
    }

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: AppleStreamCallback,
    ): AppleOperation {
        textStreams++
        callback.onCompleted(-1, -1)
        return ConstraintOperation()
    }
}

private class ConstraintBackend(
    mode: AppleModelMode = AppleModelMode.ON_DEVICE,
) : ConstraintTextBackend(mode),
    AppleStructuredBackend {
    var schemaChecks = 0
    var structuredCounts = 0
    var structuredStreams = 0
    var lastSchema: String? = null
    var lastOutputCap: Int? = null
    var lastOperation = ConstraintOperation()
    var schemaAction: (AppleSchemaCallback) -> Unit = { it.onSupported() }

    override fun checkSchema(
        schemaJson: String,
        callback: AppleSchemaCallback,
    ): AppleOperation {
        schemaChecks++
        lastSchema = schemaJson
        lastOperation = ConstraintOperation()
        schemaAction(callback)
        return lastOperation
    }

    override fun countStructuredTokens(
        prompt: String,
        schemaJson: String,
        callback: AppleTokenCountCallback,
    ): AppleOperation {
        structuredCounts++
        lastSchema = schemaJson
        callback.onCount(42, false)
        return ConstraintOperation()
    }

    override fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: AppleStreamCallback,
    ): AppleOperation {
        structuredStreams++
        lastSchema = schemaJson
        lastOutputCap = maxOutputTokens
        callback.onSnapshot("{\"name\":\"a\"}")
        callback.onSnapshot("{\"name\":\"ab\"}")
        callback.onCompleted(42, 9)
        return ConstraintOperation()
    }
}

private class ConstraintOperation : AppleOperation {
    var cancellations = 0

    override fun cancel() {
        cancellations++
    }
}
