@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.apple

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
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

class AppleProviderTest {
    @Test
    fun destinationsAndIdentitiesAreFixed() {
        val local = AppleProvider(FakeBackend())
        val cloud = AppleProvider(FakeBackend(AppleModelMode.PRIVATE_CLOUD_COMPUTE))
        assertEquals("apple-on-device", local.descriptor.id.value)
        assertEquals(ExecutionLocation.ON_DEVICE, local.descriptor.location)
        assertEquals("apple-pcc", cloud.descriptor.id.value)
        assertEquals(ExecutionLocation.REMOTE, cloud.descriptor.location)
    }

    @Test
    fun limitsMustBePositive() {
        assertFailsWith<IllegalArgumentException> { AppleProvider(FakeBackend(), bufferCapacity = 0) }
        assertFailsWith<IllegalArgumentException> { AppleProvider(FakeBackend(), maximumResponseCharacters = 0) }
    }

    @Test
    fun statusMapsEveryNativeAvailabilityAndReleasesHandle() =
        runTest {
            for (native in AppleAvailability.entries) {
                val backend = FakeBackend()
                backend.statusAction = { callback ->
                    callback.onStatus(native, 8_192)
                    backend.operation
                }
                val result = AppleProvider(backend).status()
                assertEquals(8_192, result.capabilities.contextWindowTokens)
                when (native) {
                    AppleAvailability.AVAILABLE -> assertIs<ProviderAvailability.Available>(result.availability)
                    AppleAvailability.UNSUPPORTED_DEVICE ->
                        assertEquals(
                            UnavailableReason.UNSUPPORTED_DEVICE,
                            assertIs<ProviderAvailability.Unavailable>(result.availability).reason,
                        )
                    AppleAvailability.NOT_READY, AppleAvailability.NOT_ENABLED ->
                        assertEquals(
                            UnavailableReason.MODEL_NOT_READY,
                            assertIs<ProviderAvailability.Unavailable>(result.availability).reason,
                        )
                    AppleAvailability.MISSING_ENTITLEMENT ->
                        assertEquals(
                            UnavailableReason.MISSING_ENTITLEMENT,
                            assertIs<ProviderAvailability.Unavailable>(result.availability).reason,
                        )
                    AppleAvailability.QUOTA_EXHAUSTED ->
                        assertEquals(
                            UnavailableReason.QUOTA_EXHAUSTED,
                            assertIs<ProviderAvailability.Unavailable>(result.availability).reason,
                        )
                }
                assertEquals(1, backend.operation.cancellations)
            }
        }

    @Test
    fun invalidStatusCapacityIsProtocolFailure() =
        runTest {
            val backend = FakeBackend()
            backend.statusAction = {
                it.onStatus(AppleAvailability.AVAILABLE, 0)
                backend.operation
            }
            assertFailure(FailureReason.PROTOCOL_VIOLATION) { AppleProvider(backend).status() }
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun statusFailurePreservesSafeReason() =
        runTest {
            val backend = FakeBackend()
            backend.statusAction = {
                it.onFailure(FailureReason.AUTHENTICATION_FAILED)
                backend.operation
            }
            assertFailure(FailureReason.AUTHENTICATION_FAILED) { AppleProvider(backend).status() }
        }

    @Test
    fun countPreservesExactAndEstimatedProvenance() =
        runTest {
            for (exact in listOf(true, false)) {
                val backend = FakeBackend()
                backend.countAction = { prompt, callback ->
                    assertEquals("private text", prompt)
                    callback.onCount(12, exact)
                    backend.operation
                }
                val result = AppleProvider(backend).countTokens(GenerationRequest("private text"))
                assertEquals(12, result.tokens)
                assertEquals(if (exact) TokenAccuracy.EXACT else TokenAccuracy.ESTIMATED, result.accuracy)
                assertEquals(1, backend.operation.cancellations)
            }
        }

    @Test
    fun invalidCountsAndNativeCountFailuresAreTyped() =
        runTest {
            val backend = FakeBackend()
            backend.countAction = { _, callback ->
                callback.onCount(-1, true)
                backend.operation
            }
            assertFailure(FailureReason.PROTOCOL_VIOLATION) { AppleProvider(backend).countTokens(request) }
            backend.countAction = { _, callback ->
                callback.onFailure(FailureReason.BLOCKED)
                backend.operation
            }
            assertFailure(FailureReason.BLOCKED) { AppleProvider(backend).countTokens(request) }
        }

    @Test
    fun duplicateSynchronousStatusCallbacksOnlyResolveOnce() =
        runTest {
            val backend = FakeBackend()
            backend.statusAction = { callback ->
                callback.onStatus(AppleAvailability.AVAILABLE, 4_096)
                callback.onFailure(FailureReason.BLOCKED)
                callback.onStatus(AppleAvailability.UNSUPPORTED_DEVICE, 1)
                backend.operation
            }
            assertIs<ProviderAvailability.Available>(AppleProvider(backend).status().availability)
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun duplicateCountCallbacksOnlyResolveOnce() =
        runTest {
            val backend = FakeBackend()
            backend.countAction = { _, callback ->
                callback.onCount(3, true)
                callback.onCount(9, false)
                callback.onFailure(FailureReason.BLOCKED)
                backend.operation
            }
            assertEquals(3, AppleProvider(backend).countTokens(request).tokens)
        }

    @Test
    fun statusCancellationCancelsNativeAndIgnoresLateCallback() =
        runTest {
            val backend = FakeBackend()
            var callback: AppleStatusCallback? = null
            backend.statusAction = {
                callback = it
                backend.operation
            }
            val job = launch { AppleProvider(backend).status() }
            runCurrent()
            job.cancel()
            job.join()
            callback!!.onStatus(AppleAvailability.AVAILABLE, 4_096)
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun countCancellationBeforeHandleInstallationStillCancelsNative() =
        runTest {
            val backend = FakeBackend()
            val childContext = CompletableDeferred<kotlin.coroutines.CoroutineContext>()
            backend.countAction = { _, callback ->
                childContext.getCompleted().cancel()
                callback.onCount(4, true)
                backend.operation
            }
            val job =
                launch(start = CoroutineStart.LAZY) {
                    childContext.complete(kotlinx.coroutines.currentCoroutineContext())
                    AppleProvider(backend).countTokens(request)
                }
            job.start()
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun countCancellationIgnoresLateFailure() =
        runTest {
            val backend = FakeBackend()
            var callback: AppleTokenCountCallback? = null
            backend.countAction = { _, value ->
                callback = value
                backend.operation
            }
            val job = launch { AppleProvider(backend).countTokens(request) }
            runCurrent()
            job.cancel()
            job.join()
            callback!!.onFailure(FailureReason.NETWORK)
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun alreadyCancelledCallsNeverStartNativeWork() =
        runTest {
            val backend = FakeBackend()
            var calls = 0
            backend.statusAction = {
                calls++
                backend.operation
            }
            backend.countAction = { _, _ ->
                calls++
                backend.operation
            }
            backend.streamAction = { _, _, _ ->
                calls++
                backend.operation
            }
            val provider = AppleProvider(backend)
            val job =
                launch {
                    kotlinx.coroutines.currentCoroutineContext().cancel()
                    assertFailsWith<CancellationException> { provider.status() }
                    assertFailsWith<CancellationException> { provider.countTokens(request) }
                    assertFailsWith<CancellationException> { provider.stream(request).toList() }
                }
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(0, calls)
        }

    @Test
    fun streamIsColdAndForwardsSnapshotsUsageAndOutputLimit() =
        runTest {
            val backend = FakeBackend()
            var calls = 0
            backend.streamAction = { prompt, maxTokens, callback ->
                assertEquals("hello", prompt)
                assertEquals(7, maxTokens)
                calls++
                callback.onSnapshot("A")
                callback.onSnapshot("A revised")
                callback.onCompleted(3, 2)
                backend.operation
            }
            val stream = AppleProvider(backend).stream(GenerationRequest("hello", maxOutputTokens = 7))
            assertEquals(0, calls)
            val first = stream.toList()
            assertEquals(listOf("A", "A revised"), first.filterIsInstance<ProviderEvent.TextSnapshot>().map { it.text })
            val usage = assertIs<ProviderEvent.Completed>(first.last()).usage
            assertEquals(3, usage.inputTokens)
            assertEquals(2, usage.outputTokens)
            assertEquals(first, stream.toList())
            assertEquals(2, calls)
            assertEquals(2, backend.operation.cancellations)
        }

    @Test
    fun streamAllowsUnknownUsage() =
        runTest {
            val result = AppleProvider(FakeBackend()).stream(request).toList().single()
            val usage = assertIs<ProviderEvent.Completed>(result).usage
            assertEquals(null, usage.inputTokens)
            assertEquals(null, usage.outputTokens)
        }

    @Test
    fun streamIgnoresCallbacksAfterTerminal() =
        runTest {
            val backend = FakeBackend()
            backend.streamAction = { _, _, callback ->
                callback.onCompleted(-1, -1)
                callback.onSnapshot("late")
                callback.onFailure(FailureReason.BLOCKED)
                callback.onCompleted(-1, -1)
                backend.operation
            }
            assertIs<ProviderEvent.Completed>(AppleProvider(backend).stream(request).toList().single())
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun invalidUsageFailsProtocol() =
        runTest {
            val backend = FakeBackend()
            backend.streamAction = { _, _, callback ->
                callback.onCompleted(-2, -1)
                backend.operation
            }
            assertFailure(FailureReason.PROTOCOL_VIOLATION) { AppleProvider(backend).stream(request).toList() }
        }

    @Test
    fun streamFailureReleasesHandleAndIgnoresLateEvents() =
        runTest {
            val backend = FakeBackend()
            backend.streamAction = { _, _, callback ->
                callback.onFailure(FailureReason.QUOTA_EXHAUSTED)
                callback.onSnapshot("late")
                callback.onCompleted(-1, -1)
                backend.operation
            }
            assertFailure(FailureReason.QUOTA_EXHAUSTED) { AppleProvider(backend).stream(request).toList() }
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun responseSizeIsBounded() =
        runTest {
            val backend = FakeBackend()
            backend.streamAction = { _, _, callback ->
                callback.onSnapshot("too long")
                backend.operation
            }
            assertFailure(FailureReason.INVALID_OUTPUT) {
                AppleProvider(backend, maximumResponseCharacters = 3).stream(request).toList()
            }
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun bufferOverflowFailsRatherThanDroppingOutput() =
        runTest {
            val backend = FakeBackend()
            backend.streamAction = { _, _, callback ->
                repeat(20) { callback.onSnapshot("$it") }
                callback.onCompleted(-1, -1)
                backend.operation
            }
            assertFailure(FailureReason.PROTOCOL_VIOLATION) {
                AppleProvider(backend, bufferCapacity = 1).stream(request).toList()
            }
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun completionOverflowAlsoFails() =
        runTest {
            val backend = FakeBackend()
            backend.streamAction = { _, _, callback ->
                callback.onSnapshot("first")
                callback.onSnapshot("second")
                callback.onCompleted(-1, -1)
                backend.operation
            }
            assertFailure(FailureReason.PROTOCOL_VIOLATION) {
                AppleProvider(backend, bufferCapacity = 1).stream(request).toList()
            }
        }

    @Test
    fun downstreamEarlyStopCancelsNativeOperation() =
        runTest {
            val backend = FakeBackend()
            var callback: AppleStreamCallback? = null
            backend.streamAction = { _, _, value ->
                callback = value
                value.onSnapshot("first")
                backend.operation
            }
            assertEquals(
                1,
                AppleProvider(backend)
                    .stream(request)
                    .take(1)
                    .toList()
                    .size,
            )
            callback!!.onSnapshot("late")
            callback.onCompleted(-1, -1)
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun cancellingPendingStreamCancelsHandle() =
        runTest {
            val backend = FakeBackend()
            backend.streamAction = { _, _, _ -> backend.operation }
            val job = launch { AppleProvider(backend).stream(request).collect() }
            runCurrent()
            assertEquals(0, backend.operation.cancellations)
            job.cancel()
            job.join()
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun downstreamExceptionIsNotConvertedToProviderFailure() =
        runTest {
            val backend = FakeBackend()
            val failure = CollectorDefect(Any())
            val actual =
                assertFailsWith<CollectorDefect> {
                    AppleProvider(backend).stream(request).collect { throw failure }
                }
            assertTrue(actual === failure)
            assertEquals(1, backend.operation.cancellations)
        }

    @Test
    fun changedModeCannotReclassifyRemoteExecution() =
        runTest {
            val backend = FakeBackend()
            val provider = AppleProvider(backend)
            backend.mode = AppleModelMode.PRIVATE_CLOUD_COMPUTE
            assertFailure(FailureReason.PROTOCOL_VIOLATION) { provider.status() }
            assertFailure(FailureReason.PROTOCOL_VIOLATION) { provider.countTokens(request) }
            assertFailure(FailureReason.PROTOCOL_VIOLATION) { provider.stream(request).toList() }
            assertEquals(ExecutionLocation.ON_DEVICE, provider.descriptor.location)
        }

    @Test
    fun nativeSetupDefectsPropagateAndDoNotHang() =
        runTest {
            val backend = FakeBackend()
            backend.statusAction = { error("native defect") }
            assertFailsWith<IllegalStateException> { AppleProvider(backend).status() }
            backend.countAction = { _, _ -> error("native defect") }
            assertFailsWith<IllegalStateException> { AppleProvider(backend).countTokens(request) }
            backend.streamAction = { _, _, _ -> error("native defect") }
            assertFailsWith<IllegalStateException> { AppleProvider(backend).stream(request).toList() }
        }

    private suspend fun assertFailure(
        reason: FailureReason,
        block: suspend () -> Unit,
    ) {
        val failure = assertFailsWith<ProviderException> { block() }
        assertEquals(reason, failure.failure.reason)
        assertFalse(failure.message.orEmpty().contains("private text"))
    }

    private val request = GenerationRequest("hello")
}

private class FakeBackend(
    override var mode: AppleModelMode = AppleModelMode.ON_DEVICE,
) : AppleBackend {
    val operation = FakeOperation()
    var statusAction: (AppleStatusCallback) -> AppleOperation = {
        it.onStatus(AppleAvailability.AVAILABLE, 4_096)
        operation
    }
    var countAction: (String, AppleTokenCountCallback) -> AppleOperation = { _, callback ->
        callback.onCount(1, true)
        operation
    }
    var streamAction: (String, Int, AppleStreamCallback) -> AppleOperation = { _, _, callback ->
        callback.onCompleted(-1, -1)
        operation
    }

    override fun status(callback: AppleStatusCallback): AppleOperation = statusAction(callback)

    override fun countTokens(
        prompt: String,
        callback: AppleTokenCountCallback,
    ): AppleOperation = countAction(prompt, callback)

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: AppleStreamCallback,
    ): AppleOperation = streamAction(prompt, maxOutputTokens, callback)
}

private class FakeOperation : AppleOperation {
    var cancellations = 0

    override fun cancel() {
        cancellations++
    }
}

// A payload-bearing application exception cannot be copied by coroutine stack-trace
// recovery, so identity here verifies that the adapter does not replace the defect.
private class CollectorDefect(
    val marker: Any,
) : RuntimeException("consumer defect")
