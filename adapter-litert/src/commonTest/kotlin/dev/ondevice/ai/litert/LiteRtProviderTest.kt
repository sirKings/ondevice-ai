package dev.ondevice.ai.litert

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.resources.LocalInferenceResources
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LiteRtProviderTest {
    @Test
    fun modelAndBufferConfigurationIsValidated() {
        for (path in listOf("", "  ", "file\u0000path")) {
            assertFailsWith<IllegalArgumentException> { LiteRtModel(path, 100, 10, 50) }
        }
        assertFailsWith<IllegalArgumentException> { LiteRtModel("file", 0, 10, 50) }
        assertFailsWith<IllegalArgumentException> { LiteRtModel("file", 100, 0, 50) }
        assertFailsWith<IllegalArgumentException> { LiteRtModel("file", 100, 101, 50) }
        assertFailsWith<IllegalArgumentException> { LiteRtModel("file", 100, 10, 0) }
        assertFailsWith<IllegalArgumentException> { harness(buffer = 0) }
        assertFailsWith<IllegalArgumentException> { harness(limit = 0) }
    }

    @Test
    fun statusIsLocalAndDoesNotImplicitlyLoad() =
        runTest {
            val h = harness()
            assertEquals(ExecutionLocation.ON_DEVICE, h.provider.descriptor.location)
            assertEquals(ProviderId("litert-local"), h.provider.descriptor.id)
            assertIs<ProviderAvailability.Unavailable>(h.provider.status().availability)
            assertEquals(
                512,
                h.provider
                    .status()
                    .capabilities.contextWindowTokens,
            )
            assertEquals(
                64,
                h.provider
                    .status()
                    .capabilities.maxOutputTokens,
            )
            assertEquals(0, h.backend.loads)
            assertEquals(0, h.resources.reservedBytes.value)
            assertFailsWith<ProviderException> { h.provider.countTokens(request()) }
            assertFailsWith<ProviderException> { h.provider.stream(request()).toList() }
        }

    @Test
    fun explicitLoadUnloadAndReloadOwnOneReservation() =
        runTest {
            val h = harness()
            assertIs<InferenceResult.Success<Unit>>(h.provider.load())
            assertIs<InferenceResult.Success<Unit>>(h.provider.load())
            assertEquals(1, h.backend.loads)
            assertEquals(100, h.resources.reservedBytes.value)
            assertIs<ProviderAvailability.Available>(h.provider.status().availability)
            assertEquals(LiteRtModelState.READY, h.provider.state.value)
            assertIs<InferenceResult.Success<Unit>>(h.provider.unload())
            assertIs<InferenceResult.Success<Unit>>(h.provider.unload())
            assertEquals(1, h.backend.unloads)
            assertEquals(0, h.resources.reservedBytes.value)
            h.provider.load()
            assertEquals(2, h.backend.loads)
            h.provider.unload()
        }

    @Test
    fun deniedMemoryAdmissionDoesNotEnterNativeCode() =
        runTest {
            val h = harness(resources = LocalInferenceResources(99))
            assertEquals(FailureReason.UNAVAILABLE, h.provider.load().reason())
            assertEquals(0, h.backend.loads)
            assertEquals(LiteRtModelState.UNLOADED, h.provider.state.value)
        }

    @Test
    fun failedLoadReleasesReservationAndCanRetry() =
        runTest {
            val h = harness()
            h.backend.loadAction = { _, callback ->
                callback.onFailure(FailureReason.INVALID_REQUEST)
                operation()
            }
            assertEquals(FailureReason.INVALID_REQUEST, h.provider.load().reason())
            assertEquals(0, h.resources.reservedBytes.value)
            h.backend.loadAction = { _, callback ->
                callback.onSuccess()
                operation()
            }
            h.provider.load()
            assertEquals(LiteRtModelState.READY, h.provider.state.value)
        }

    @Test
    fun failedLoadWithUnconfirmedTeardownRetainsReservation() =
        runTest {
            val h = harness()
            h.backend.loadAction = { _, callback ->
                callback.onFailure(FailureReason.INVALID_REQUEST)
                operation()
            }
            h.backend.unloadAction = {
                it.onFailure(FailureReason.UNAVAILABLE)
                operation()
            }
            assertEquals(FailureReason.INVALID_REQUEST, h.provider.load().reason())
            assertEquals(100, h.resources.reservedBytes.value)
            assertEquals(LiteRtModelState.CLEANUP_REQUIRED, h.provider.state.value)
            assertEquals(FailureReason.UNAVAILABLE, h.provider.load().reason())
            h.backend.unloadAction = {
                it.onSuccess()
                operation()
            }
            h.provider.unload()
            assertEquals(0, h.resources.reservedBytes.value)
        }

    @Test
    fun loadBugWithCleanupBugPreservesOriginalAndReservation() =
        runTest {
            val h = harness()
            val original = Bug("load")
            val cleanup = Bug("cleanup")
            h.backend.loadAction = { _, _ -> throw original }
            h.backend.unloadAction = { throw cleanup }
            val result = assertFailsWith<Bug> { h.provider.load() }
            assertSame(original, result)
            assertTrue(result.suppressedExceptions.contains(cleanup))
            assertEquals(100, h.resources.reservedBytes.value)
            assertEquals(LiteRtModelState.CLEANUP_REQUIRED, h.provider.state.value)
        }

    @Test
    fun failedUnloadKeepsMemoryAndRequiresRetry() =
        runTest {
            val h = harness()
            h.provider.load()
            h.backend.unloadAction = {
                it.onFailure(FailureReason.UNAVAILABLE)
                operation()
            }
            assertEquals(FailureReason.UNAVAILABLE, h.provider.unload().reason())
            assertEquals(100, h.resources.reservedBytes.value)
            assertEquals(LiteRtModelState.CLEANUP_REQUIRED, h.provider.state.value)
            assertEquals(FailureReason.UNAVAILABLE, h.provider.load().reason())
            assertFailsWith<ProviderException> { h.provider.countTokens(request()) }
            h.backend.unloadAction = {
                it.onSuccess()
                operation()
            }
            h.provider.unload()
            assertEquals(0, h.resources.reservedBytes.value)
            assertEquals(LiteRtModelState.UNLOADED, h.provider.state.value)
        }

    @Test
    fun unexpectedUnloadErrorKeepsReservationAndPropagates() =
        runTest {
            val h = harness()
            h.provider.load()
            val bug = Bug("unload")
            h.backend.unloadAction = { throw bug }
            assertSame(bug, assertFailsWith<Bug> { h.provider.unload() })
            assertEquals(LiteRtModelState.CLEANUP_REQUIRED, h.provider.state.value)
            assertEquals(100, h.resources.reservedBytes.value)
        }

    @Test
    fun unexpectedLoadErrorAttemptsCleanupAndPreservesIdentity() =
        runTest {
            val h = harness()
            val bug = Bug("load")
            h.backend.loadAction = { _, _ -> throw bug }
            assertSame(bug, assertFailsWith<Bug> { h.provider.load() })
            assertEquals(1, h.backend.unloads)
            assertEquals(0, h.resources.reservedBytes.value)
        }

    @Test
    fun loadCancellationWaitsForNativeCompletionAndCleanup() =
        runTest {
            val h = harness()
            lateinit var callback: LiteRtCompletionCallback
            var cancelled = false
            h.backend.loadAction = { _, cb ->
                callback = cb
                operation { cancelled = true }
            }
            val loading = launch { h.provider.load() }
            runCurrent()
            assertEquals(LiteRtModelState.LOADING, h.provider.state.value)
            loading.cancel()
            runCurrent()
            assertTrue(cancelled)
            assertFalse(loading.isCompleted)
            assertEquals(100, h.resources.reservedBytes.value)
            callback.onFailure(FailureReason.UNAVAILABLE)
            loading.join()
            assertEquals(1, h.backend.unloads)
            assertEquals(0, h.resources.reservedBytes.value)
        }

    @Test
    fun cancellationRacingSuccessfulLoadStillUnloads() =
        runTest {
            val h = harness()
            lateinit var callback: LiteRtCompletionCallback
            h.backend.loadAction = { _, cb ->
                callback = cb
                operation()
            }
            val loading = launch { h.provider.load() }
            runCurrent()
            callback.onSuccess()
            loading.cancel()
            loading.join()
            assertEquals(1, h.backend.unloads)
            assertEquals(0, h.resources.reservedBytes.value)
        }

    @Test
    fun cancelledLoadWithFailedCleanupKeepsReservation() =
        runTest {
            val h = harness()
            h.backend.loadAction = { _, callback -> operation { callback.onSuccess() } }
            h.backend.unloadAction = {
                it.onFailure(FailureReason.UNAVAILABLE)
                operation()
            }
            val loading = launch { h.provider.load() }
            runCurrent()
            loading.cancelAndJoin()
            assertEquals(LiteRtModelState.CLEANUP_REQUIRED, h.provider.state.value)
            assertEquals(100, h.resources.reservedBytes.value)
        }

    @Test
    fun unloadCancellationFinishesTeardownBeforeReturning() =
        runTest {
            val h = harness()
            h.provider.load()
            lateinit var callback: LiteRtCompletionCallback
            h.backend.unloadAction = {
                callback = it
                operation()
            }
            val unloading = launch { h.provider.unload() }
            runCurrent()
            unloading.cancel()
            runCurrent()
            assertFalse(unloading.isCompleted)
            assertEquals(LiteRtModelState.UNLOADING, h.provider.state.value)
            assertEquals(100, h.resources.reservedBytes.value)
            callback.onSuccess()
            unloading.join()
            assertTrue(unloading.isCancelled)
            assertEquals(0, h.resources.reservedBytes.value)
        }

    @Test
    fun nativeTokenAccuracyAndFailuresArePreserved() =
        runTest {
            val h = harness()
            h.provider.load()
            assertEquals(TokenAccuracy.ESTIMATED, h.provider.countTokens(request()).accuracy)
            h.backend.countAction = { _, cb ->
                cb.onCount(12, true)
                cb.onCount(20, false)
                operation()
            }
            assertEquals(12, h.provider.countTokens(request()).tokens)
            assertEquals(TokenAccuracy.EXACT, h.provider.countTokens(request()).accuracy)
            h.backend.countAction = { _, cb ->
                cb.onCount(-1, true)
                operation()
            }
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> { h.provider.countTokens(request()) }.failure.reason,
            )
            h.backend.countAction = { _, cb ->
                cb.onFailure(FailureReason.INVALID_REQUEST)
                operation()
            }
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> { h.provider.countTokens(request()) }.failure.reason,
            )
        }

    @Test
    fun cancelledCountDrainsBeforeReleasingExecutionPermit() =
        runTest {
            val resources = LocalInferenceResources(200)
            val a = harness(resources)
            val b = harness(resources)
            a.provider.load()
            b.provider.load()
            lateinit var callback: LiteRtTokenCountCallback
            var cancelled = false
            a.backend.countAction = { _, cb ->
                callback = cb
                operation { cancelled = true }
            }
            val counting = launch { a.provider.countTokens(request()) }
            runCurrent()
            counting.cancel()
            val next = async { b.provider.countTokens(request()) }
            runCurrent()
            assertTrue(cancelled)
            assertFalse(next.isCompleted)
            assertEquals(0, b.backend.counts)
            callback.onFailure(FailureReason.UNAVAILABLE)
            counting.join()
            next.await()
            assertEquals(1, b.backend.counts)
        }

    @Test
    fun streamIsColdAndPreservesUnknownAndKnownUsage() =
        runTest {
            val h = harness()
            h.provider.load()
            val stream = h.provider.stream(request())
            assertEquals(0, h.backend.streams)
            assertEquals(listOf(ProviderEvent.TextDelta("hello"), ProviderEvent.Completed()), stream.toList())
            h.backend.streamAction = { prompt, cap, cb ->
                assertEquals("prompt", prompt)
                assertEquals(32, cap)
                cb.onDelta("")
                cb.onCompleted(4, 2)
                cb.onDelta("late")
                cb.onFailure(FailureReason.UNAVAILABLE)
                operation()
            }
            assertEquals(listOf(ProviderEvent.Completed(TokenUsage(4, 2))), stream.toList())
            assertEquals(2, h.backend.streams)
        }

    @Test
    fun directStreamEnforcesOutputCapAndSupportedCapabilities() =
        runTest {
            val h = harness()
            h.provider.load()
            for (req in listOf(GenerationRequest("p", 65), GenerationRequest("p", 1, setOf(Capability.EMBEDDINGS)))) {
                assertEquals(
                    FailureReason.INVALID_REQUEST,
                    assertIs<ProviderEvent.Failed>(
                        h.provider
                            .stream(req)
                            .toList()
                            .single(),
                    ).failure.reason,
                )
            }
            assertEquals(0, h.backend.streams)
        }

    @Test
    fun callbackOverflowFailsAndCancelsEvenBeforeHandleInstalled() =
        runTest {
            val h = harness(buffer = 1)
            h.provider.load()
            var cancelled = false
            h.backend.streamAction = { _, _, cb ->
                repeat(5) { cb.onDelta("piece") }
                cb.onCompleted(-1, -1)
                operation { cancelled = true }
            }
            val events = h.provider.stream(request()).toList()
            // One delta goes directly to the waiting receiver; one occupies the bounded queue.
            assertEquals(2, events.filterIsInstance<ProviderEvent.TextDelta>().size)
            assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<ProviderEvent.Failed>(events.last()).failure.reason)
            assertTrue(cancelled)
        }

    @Test
    fun responseSizeIsBoundedAcrossAllDeltas() =
        runTest {
            val h = harness(limit = 5)
            h.provider.load()
            h.backend.streamAction = { _, _, cb ->
                cb.onDelta("123")
                cb.onDelta("456")
                cb.onDelta("late")
                cb.onCompleted(-1, -1)
                operation()
            }
            val events = h.provider.stream(request()).toList()
            assertEquals(ProviderEvent.TextDelta("123"), events.first())
            assertEquals(FailureReason.INVALID_OUTPUT, assertIs<ProviderEvent.Failed>(events.last()).failure.reason)
        }

    @Test
    fun invalidOrExcessiveUsageCannotBecomeSuccess() =
        runTest {
            val h = harness()
            h.provider.load()
            for ((input, output) in listOf(-2 to 0, 0 to -2, 0 to 33)) {
                h.backend.streamAction = { _, _, cb ->
                    cb.onCompleted(input, output)
                    operation()
                }
                val event =
                    h.provider
                        .stream(request())
                        .toList()
                        .single()
                assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<ProviderEvent.Failed>(event).failure.reason)
            }
        }

    @Test
    fun nativeStreamFailureIsSafeAndTerminal() =
        runTest {
            val h = harness()
            h.provider.load()
            h.backend.streamAction = { _, _, cb ->
                cb.onFailure(FailureReason.BLOCKED)
                cb.onCompleted(0, 0)
                operation()
            }
            val failed =
                assertIs<ProviderEvent.Failed>(
                    h.provider
                        .stream(request())
                        .toList()
                        .single(),
                )
            assertEquals(FailureReason.BLOCKED, failed.failure.reason)
            assertEquals(h.provider.descriptor.id, failed.failure.providerId)
        }

    @Test
    fun consumerErrorCancelsAndDrainsWithoutMaskingException() =
        runTest {
            val h = harness()
            h.provider.load()
            var cancelled = false
            h.backend.streamAction = { _, _, cb ->
                cb.onDelta("one")
                operation {
                    cancelled = true
                    cb.onFailure(FailureReason.UNAVAILABLE)
                }
            }
            val bug = Bug("consumer")
            assertSame(bug, assertFailsWith<Bug> { h.provider.stream(request()).collect { throw bug } })
            assertTrue(cancelled)
            assertEquals(LiteRtModelState.READY, h.provider.state.value)
        }

    @Test
    fun streamCancellationWaitsForNativeDrainAndBlocksUnload() =
        runTest {
            val h = harness()
            h.provider.load()
            lateinit var callback: LiteRtStreamCallback
            val started = CompletableDeferred<Unit>()
            var cancelled = false
            h.backend.streamAction = { _, _, cb ->
                callback = cb
                started.complete(Unit)
                operation { cancelled = true }
            }
            val collecting = launch { h.provider.stream(request()).collect() }
            started.await()
            collecting.cancel()
            val unloading = async { h.provider.unload() }
            runCurrent()
            assertTrue(cancelled)
            assertFalse(collecting.isCompleted)
            assertEquals(0, h.backend.unloads)
            assertEquals(100, h.resources.reservedBytes.value)
            callback.onFailure(FailureReason.UNAVAILABLE)
            collecting.join()
            unloading.await()
            assertEquals(1, h.backend.unloads)
            assertEquals(0, h.resources.reservedBytes.value)
        }

    @Test
    fun unexpectedStreamStartErrorPropagatesWithoutHanging() =
        runTest {
            val h = harness()
            h.provider.load()
            val bug = Bug("start")
            h.backend.streamAction = { _, _, _ -> throw bug }
            assertSame(bug, assertFailsWith<Bug> { h.provider.stream(request()).toList() })
            h.provider.unload()
        }

    private fun request() = GenerationRequest("prompt", maxOutputTokens = 32)

    private fun InferenceResult<Unit>.reason(): FailureReason =
        assertIs<InferenceFailure.Provider>(assertIs<InferenceResult.Failure>(this).error).failure.reason

    private fun harness(
        resources: LocalInferenceResources = LocalInferenceResources(100),
        buffer: Int = 32,
        limit: Int = 262_144,
    ): Harness {
        val backend = FakeBackend()
        return Harness(
            backend,
            resources,
            LiteRtProvider(
                backend,
                LiteRtModel("/trusted/model.litertlm", 512, 64, 100),
                resources,
                bufferCapacity = buffer,
                maximumResponseCharacters = limit,
            ),
        )
    }

    private class Harness(
        val backend: FakeBackend,
        val resources: LocalInferenceResources,
        val provider: LiteRtProvider,
    )

    private class Bug(
        val identity: String,
    ) : RuntimeException()
}

private fun operation(cancel: () -> Unit = {}): LiteRtOperation =
    object : LiteRtOperation {
        private var cancelled = false

        override fun cancel() {
            if (!cancelled) {
                cancelled = true
                cancel.invoke()
            }
        }
    }

private class FakeBackend : LiteRtBackend {
    var loads = 0
    var unloads = 0
    var counts = 0
    var streams = 0
    var loadAction: (LiteRtModel, LiteRtCompletionCallback) -> LiteRtOperation = { _, cb ->
        cb.onSuccess()
        operation()
    }
    var unloadAction: (LiteRtCompletionCallback) -> LiteRtOperation = { cb ->
        cb.onSuccess()
        operation()
    }
    var countAction: (String, LiteRtTokenCountCallback) -> LiteRtOperation = { _, cb ->
        cb.onCount(10, false)
        operation()
    }
    var streamAction: (
        String,
        Int,
        LiteRtStreamCallback,
    ) -> LiteRtOperation = { _, _, cb ->
        cb.onDelta("hello")
        cb.onCompleted(-1, -1)
        operation()
    }

    override fun load(
        model: LiteRtModel,
        callback: LiteRtCompletionCallback,
    ): LiteRtOperation {
        loads++
        return loadAction(model, callback)
    }

    override fun unload(callback: LiteRtCompletionCallback): LiteRtOperation {
        unloads++
        return unloadAction(callback)
    }

    override fun countTokens(
        prompt: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation {
        counts++
        return countAction(prompt, callback)
    }

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation {
        streams++
        return streamAction(prompt, maxOutputTokens, callback)
    }
}
