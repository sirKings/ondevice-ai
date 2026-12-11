package dev.ondevice.ai.apple

import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_COMPLETED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_COUNT
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_DRAINED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_FAILURE
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_SCHEMA_SUPPORTED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_SCHEMA_UNSUPPORTED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_SNAPSHOT
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_STATUS
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_CHECK_SCHEMA
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_COUNT
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_COUNT_STRUCTURED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_STATUS
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_STREAM
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
class IosAppleBackendTest {
    @Test
    fun factoriesKeepDestinationsSeparate() {
        assertEquals(ExecutionLocation.ON_DEVICE, AppleProvider.onDevice().descriptor.location)
        assertEquals(
            "apple-on-device",
            AppleProvider
                .onDevice()
                .descriptor.id.value,
        )
        assertEquals(ExecutionLocation.REMOTE, AppleProvider.privateCloudCompute().descriptor.location)
        assertEquals(
            "apple-pcc",
            AppleProvider
                .privateCloudCompute()
                .descriptor.id.value,
        )
    }

    @Test
    fun linkedNativePccWithoutEntitlementReportsUnavailableWithoutInference() =
        runBlocking {
            val status = withTimeout(5_000) { AppleProvider.privateCloudCompute().status() }
            assertEquals(UnavailableReason.MISSING_ENTITLEMENT, assertIs<ProviderAvailability.Unavailable>(status.availability).reason)
            assertTrue(status.capabilities.contextWindowTokens > 0)
        }

    @Test
    fun malformedOrOversizedInputFailsBeforeNativeWork() {
        val failures = mutableListOf<FailureReason>()
        val callback =
            object : AppleTokenCountCallback {
                override fun onCount(
                    tokens: Int,
                    exact: Boolean,
                ) = error("Invalid input reached token counting")

                override fun onFailure(reason: FailureReason) {
                    failures += reason
                }
            }
        val backend = IosAppleBackend()
        backend.countTokens("\uD800", callback).cancel()
        backend.countTokens("x".repeat(1_048_577), callback).cancel()
        assertEquals(listOf(FailureReason.INVALID_REQUEST, FailureReason.INVALID_REQUEST), failures)
    }

    @Test
    fun statusDeliveredBeforeStartReturnsCanCancelReentrantly() {
        val cancellations = mutableListOf<ULong>()
        var result: AppleAvailability? = null
        lateinit var call: AppleNativeCall
        call =
            AppleNativeCall(
                ODA_APPLE_REQUEST_STATUS.toInt(),
                failure = { error("Unexpected failure") },
                status = { availability, capacity ->
                    result = availability
                    assertEquals(4_096, capacity)
                    call.cancel()
                },
                cancelNative = { cancellations += it },
            )
        call.acceptId(17uL)
        call.event(ODA_APPLE_EVENT_STATUS.toInt(), 1, 4_096, 0, null)
        call.event(ODA_APPLE_EVENT_DRAINED.toInt(), 2, 0, 0, null)
        call.acceptId(17uL)
        assertEquals(AppleAvailability.AVAILABLE, result)
        assertTrue(cancellations.isNotEmpty() && cancellations.all { it == 17uL })
    }

    @Test
    fun cancellationBeforeIdInstallationSuppressesResultsAndStillDrains() {
        val cancellations = mutableListOf<ULong>()
        val call =
            AppleNativeCall(
                ODA_APPLE_REQUEST_COUNT.toInt(),
                failure = { error("Cancelled callback escaped") },
                count = { _, _ -> error("Cancelled result escaped") },
                cancelNative = { cancellations += it },
            )
        call.cancel()
        call.acceptId(9uL)
        call.event(ODA_APPLE_EVENT_COUNT.toInt(), 0, 5, 1, null)
        call.event(ODA_APPLE_EVENT_DRAINED.toInt(), 2, 0, 0, null)
        call.cancel()
        assertTrue(cancellations.all { it == 9uL })
    }

    @Test
    fun nativeCountRetainsExactnessAndRejectsOverflowOrInvalidFlags() {
        for (exact in listOf(false, true)) {
            var received: Pair<Int, Boolean>? = null
            val call = AppleNativeCall(ODA_APPLE_REQUEST_COUNT_STRUCTURED.toInt(), {}, count = { n, e -> received = n to e })
            call.event(ODA_APPLE_EVENT_COUNT.toInt(), 0, 123, if (exact) 1 else 0, null)
            call.event(ODA_APPLE_EVENT_DRAINED.toInt(), 1, 0, 0, null)
            assertEquals(123 to exact, received)
        }
        for ((tokens, flag) in listOf(-1L to 0L, Int.MAX_VALUE.toLong() + 1 to 0L, 1L to 2L)) {
            val call = AppleNativeCall(ODA_APPLE_REQUEST_COUNT.toInt(), {}, count = { _, _ -> error("Invalid count escaped") })
            assertFailsWith<IllegalStateException> { call.event(ODA_APPLE_EVENT_COUNT.toInt(), 0, tokens, flag, null) }
        }
    }

    @Test
    fun streamSnapshotsReplaceAndLateTerminalCallbacksAreIgnored() {
        val snapshots = mutableListOf<String>()
        var usage: Pair<Int, Int>? = null
        val call =
            AppleNativeCall(
                ODA_APPLE_REQUEST_STREAM.toInt(),
                failure = { error("Late terminal escaped") },
                snapshot = { snapshots += it },
                completed = { input, output -> usage = input to output },
            )
        call.event(ODA_APPLE_EVENT_SNAPSHOT.toInt(), 0, 0, 0, "A\u0000")
        call.event(ODA_APPLE_EVENT_SNAPSHOT.toInt(), 0, 0, 0, "A\u0000B")
        call.event(ODA_APPLE_EVENT_COMPLETED.toInt(), 0, -1, 3, null)
        call.event(ODA_APPLE_EVENT_FAILURE.toInt(), 2, 0, 0, null)
        call.event(ODA_APPLE_EVENT_DRAINED.toInt(), 1, 0, 0, null)
        assertEquals(listOf("A\u0000", "A\u0000B"), snapshots)
        assertEquals(-1 to 3, usage)
    }

    @Test
    fun drainWithoutTerminalFailsInsteadOfLeavingTheCallerSuspended() {
        val failures = mutableListOf<FailureReason>()
        val call = AppleNativeCall(ODA_APPLE_REQUEST_STATUS.toInt(), failures::add, status = { _, _ -> error("Unexpected status") })
        call.event(ODA_APPLE_EVENT_DRAINED.toInt(), 1, 0, 0, null)
        assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), failures)
    }

    @Test
    fun resultForWrongRequestKindIsRejected() {
        val call = AppleNativeCall(ODA_APPLE_REQUEST_STATUS.toInt(), {}, status = { _, _ -> error("Unexpected status") })
        assertFailsWith<IllegalStateException> { call.event(ODA_APPLE_EVENT_COUNT.toInt(), 0, 5, 1, null) }
        assertFailsWith<IllegalStateException> { call.event(ODA_APPLE_EVENT_STATUS.toInt(), 99, 4_096, 0, null) }
        assertFailsWith<IllegalStateException> { call.event(ODA_APPLE_EVENT_STATUS.toInt(), 1, 0, 0, null) }
    }

    @Test
    fun fixedFailureCodesRemainContentFreeAndUnknownCodesFailClosed() {
        val codes =
            mapOf(
                1 to FailureReason.UNAVAILABLE,
                2 to FailureReason.NETWORK,
                3 to FailureReason.RATE_LIMITED,
                4 to FailureReason.QUOTA_EXHAUSTED,
                5 to FailureReason.AUTHENTICATION_FAILED,
                6 to FailureReason.BLOCKED,
                7 to FailureReason.INVALID_OUTPUT,
                8 to FailureReason.CONTEXT_EXCEEDED,
                9 to FailureReason.INVALID_REQUEST,
                10 to FailureReason.PROTOCOL_VIOLATION,
                999 to FailureReason.PROTOCOL_VIOLATION,
            )
        for ((code, expected) in codes) {
            val failures = mutableListOf<FailureReason>()
            val call = AppleNativeCall(ODA_APPLE_REQUEST_STREAM.toInt(), failures::add)
            call.event(ODA_APPLE_EVENT_FAILURE.toInt(), code, 0, 0, null)
            call.event(ODA_APPLE_EVENT_DRAINED.toInt(), 1, 0, 0, null)
            assertEquals(listOf(expected), failures)
        }
    }

    @Test
    fun schemaResultsPreserveUnsupportedReasons() {
        var supported = false
        AppleNativeCall(ODA_APPLE_REQUEST_CHECK_SCHEMA.toInt(), {}, supported = { supported = true })
            .event(ODA_APPLE_EVENT_SCHEMA_SUPPORTED.toInt(), 0, 0, 0, null)
        assertTrue(supported)
        val reasons =
            listOf(
                ConstraintUnsupportedReason.UNSUPPORTED_SHAPE,
                ConstraintUnsupportedReason.UNSUPPORTED_RANGE,
                ConstraintUnsupportedReason.UNSUPPORTED_FEATURE,
                ConstraintUnsupportedReason.UNAVAILABLE_BACKEND,
            )
        reasons.forEachIndexed { index, expected ->
            var received: ConstraintUnsupportedReason? = null
            val call = AppleNativeCall(ODA_APPLE_REQUEST_CHECK_SCHEMA.toInt(), {}, unsupported = { received = it })
            call.event(ODA_APPLE_EVENT_SCHEMA_UNSUPPORTED.toInt(), index + 1, 0, 0, null)
            call.event(ODA_APPLE_EVENT_DRAINED.toInt(), 1, 0, 0, null)
            assertEquals(expected, received)
        }
    }
}
