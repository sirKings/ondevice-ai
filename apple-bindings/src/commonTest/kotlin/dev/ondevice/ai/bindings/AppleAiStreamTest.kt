package dev.ondevice.ai.bindings

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AppleAiStreamTest {
    private val clients = mutableListOf<AppleAiStream>()

    @Test
    fun constructionAndCloseDoNotInitializeTheGlobalRuntime() =
        bridgeTest {
            val client = client()
            assertFalse(OnDeviceAi.isInitialized)
            assertFalse(client.isClosed)
            client.close()
            client.close()
            assertTrue(client.isClosed)
            assertFalse(OnDeviceAi.isInitialized)
        }

    @Test
    fun textIsCumulativeAndCompletionArrivesAfterGlobalLeaseRelease() =
        bridgeTest {
            val provider = BridgeProvider()
            OnDeviceAi.initialize(provider, maxOutputTokens = 13)
            val observer = RecordingObserver()
            observer.finished = {
                OnDeviceAi.shutdown()
                assertFalse(OnDeviceAi.isInitialized)
            }
            client().stream("Hello", observer)
            assertTrue(observer.events.isEmpty())
            assertTrue(observer.outcomes.isEmpty())
            assertEquals(0, provider.calls)
            advanceUntilIdle()
            assertEquals(listOf("Hello", "Hello world"), observer.events.filterIsInstance<InferenceEvent.TextUpdated>().map { it.text })
            assertIs<InferenceEvent.Completed>(observer.events.last())
            assertEquals(listOf(AppleStreamOutcome.COMPLETED), observer.outcomes)
            assertEquals(13, provider.outputLimit)
        }

    @Test
    fun defaultConstructorDispatchesThroughMain() =
        bridgeTest {
            OnDeviceAi.initialize(BridgeProvider())
            val observer = RecordingObserver()
            val client = AppleAiStream().also(clients::add)
            client.stream("Hello", observer)
            assertTrue(observer.events.isEmpty())
            advanceUntilIdle()
            assertEquals(listOf(AppleStreamOutcome.COMPLETED), observer.outcomes)
        }

    @Test
    fun immediateCancellationStartsNoProviderAndStillFinishesOnce() =
        bridgeTest {
            val provider = BridgeProvider()
            OnDeviceAi.initialize(provider)
            val observer = RecordingObserver()
            val operation = client().stream("Hello", observer)
            operation.cancel()
            operation.cancel()
            assertTrue(observer.outcomes.isEmpty())
            advanceUntilIdle()
            assertEquals(0, provider.calls)
            assertTrue(observer.events.isEmpty())
            assertEquals(listOf(AppleStreamOutcome.CANCELLED), observer.outcomes)
        }

    @Test
    fun terminalCancellationWaitsForProviderDrain() =
        bridgeTest {
            val provider = BridgeProvider()
            val release = CompletableDeferred<Unit>()
            var drainStarted = false
            var drained = false
            provider.output = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("Partial"))
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            drainStarted = true
                            release.await()
                            drained = true
                        }
                    }
                }
            }
            OnDeviceAi.initialize(provider)
            val observer = RecordingObserver()
            observer.finished = {
                assertTrue(drained)
                OnDeviceAi.shutdown()
            }
            val operation = client().stream("Hello", observer)
            runCurrent()
            val preview =
                observer.events
                    .filterIsInstance<InferenceEvent.TextUpdated>()
                    .single()
                    .text
            assertEquals("Partial", preview)
            operation.cancel()
            try {
                runCurrent()
                assertTrue(drainStarted)
                assertFalse(drained)
                assertTrue(observer.outcomes.isEmpty())
            } finally {
                release.complete(Unit)
                advanceUntilIdle()
            }
            assertEquals(listOf(AppleStreamOutcome.CANCELLED), observer.outcomes)
        }

    @Test
    fun expectedFailureRetainsSafeCoreEventAndReportsFailed() =
        bridgeTest {
            val provider = BridgeProvider()
            provider.output = { flow { emit(ProviderEvent.Failed(ProviderFailure(provider.descriptor.id, FailureReason.BLOCKED))) } }
            OnDeviceAi.initialize(provider)
            val observer = RecordingObserver()
            client().stream("Hello", observer)
            advanceUntilIdle()
            assertIs<InferenceEvent.Failed>(observer.events.last())
            assertEquals(listOf(AppleStreamOutcome.FAILED), observer.outcomes)
        }

    @Test
    fun unexpectedProviderErrorFinishesWithoutExceptionText() =
        bridgeTest {
            val provider = BridgeProvider()
            provider.output = { flow { throw IllegalStateException("private backend diagnostic") } }
            OnDeviceAi.initialize(provider)
            val observer = RecordingObserver()
            client().stream("Hello", observer)
            advanceUntilIdle()
            assertTrue(observer.events.none { it is InferenceEvent.Completed })
            assertEquals(listOf(AppleStreamOutcome.FAILED), observer.outcomes)
            OnDeviceAi.shutdown()
        }

    @Test
    fun uninitializedRuntimeAndInvalidPromptFinishAsFailed() =
        bridgeTest {
            val uninitialized = RecordingObserver()
            val client = client()
            client.stream("Hello", uninitialized)
            advanceUntilIdle()
            assertTrue(uninitialized.events.isEmpty())
            assertEquals(listOf(AppleStreamOutcome.FAILED), uninitialized.outcomes)
            val provider = BridgeProvider()
            OnDeviceAi.initialize(provider)
            val blank = RecordingObserver()
            client.stream("  ", blank)
            advanceUntilIdle()
            assertTrue(blank.events.isEmpty())
            assertEquals(listOf(AppleStreamOutcome.FAILED), blank.outcomes)
            assertEquals(0, provider.calls)
        }

    @Test
    fun queuedRequestCannotSwitchToAReplacementGlobalRegistration() =
        bridgeTest {
            val original = BridgeProvider()
            val replacement = BridgeProvider()
            OnDeviceAi.initialize(original)
            val observer = RecordingObserver()
            val client = client()
            client.stream("Original destination", observer)
            OnDeviceAi.shutdown()
            OnDeviceAi.initialize(replacement)
            advanceUntilIdle()
            assertTrue(observer.events.isEmpty())
            assertEquals(listOf(AppleStreamOutcome.FAILED), observer.outcomes)
            assertEquals(0, original.calls)
            assertEquals(0, replacement.calls)
            val fresh = RecordingObserver()
            client.stream("Fresh destination", fresh)
            advanceUntilIdle()
            assertEquals(listOf(AppleStreamOutcome.COMPLETED), fresh.outcomes)
            assertEquals(1, replacement.calls)
        }

    @Test
    fun cancellingOneConcurrentOperationDoesNotCancelTheOther() =
        bridgeTest {
            val provider = BridgeProvider()
            provider.output = { request ->
                flow {
                    emit(ProviderEvent.TextDelta(request.prompt))
                    if (request.prompt == "Hold") awaitCancellation()
                    emit(ProviderEvent.Completed())
                }
            }
            OnDeviceAi.initialize(provider)
            val first = RecordingObserver()
            val second = RecordingObserver()
            val client = client()
            val holding = client.stream("Hold", first)
            client.stream("Complete", second)
            runCurrent()
            assertTrue(first.outcomes.isEmpty())
            assertEquals(listOf(AppleStreamOutcome.COMPLETED), second.outcomes)
            holding.cancel()
            advanceUntilIdle()
            assertEquals(listOf(AppleStreamOutcome.CANCELLED), first.outcomes)
            assertEquals(listOf(AppleStreamOutcome.COMPLETED), second.outcomes)
            assertFalse(client.isClosed)
        }

    @Test
    fun closeCancelsOwnedOperationsAndFutureCallsCannotInvokeProviders() =
        bridgeTest {
            val provider = BridgeProvider()
            provider.output = { flow { awaitCancellation() } }
            OnDeviceAi.initialize(provider)
            val client = client()
            val first = RecordingObserver()
            val second = RecordingObserver()
            client.stream("First", first)
            client.stream("Second", second)
            runCurrent()
            assertEquals(2, provider.calls)
            client.close()
            val later = RecordingObserver()
            client.stream("After close", later)
            assertTrue(later.outcomes.isEmpty())
            advanceUntilIdle()
            assertTrue(client.isClosed)
            assertEquals(2, provider.calls)
            listOf(first, second, later).forEach { assertEquals(listOf(AppleStreamOutcome.CANCELLED), it.outcomes) }
            assertTrue(OnDeviceAi.isInitialized)
        }

    private fun TestScope.client(): AppleAiStream = AppleAiStream(StandardTestDispatcher(testScheduler)).also(clients::add)

    private fun bridgeTest(body: suspend TestScope.() -> Unit) =
        runTest {
            OnDeviceAi.shutdown()
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                body()
            } finally {
                clients.forEach(AppleAiStream::close)
                advanceUntilIdle()
                OnDeviceAi.shutdown()
                Dispatchers.resetMain()
            }
        }
}

private class RecordingObserver : AppleStreamObserver {
    val events = mutableListOf<InferenceEvent>()
    val outcomes = mutableListOf<AppleStreamOutcome>()
    var finished: () -> Unit = {}

    override fun onEvent(event: InferenceEvent) {
        events += event
    }

    override fun onFinished(outcome: AppleStreamOutcome) {
        outcomes += outcome
        finished()
    }
}

private class BridgeProvider : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId("bridge-fixture"), ExecutionLocation.ON_DEVICE)
    var calls = 0
    var outputLimit: Int? = null
    var output: (GenerationRequest) -> Flow<ProviderEvent> = {
        flow {
            emit(ProviderEvent.TextDelta("Hello"))
            emit(ProviderEvent.TextDelta(" world"))
            emit(ProviderEvent.Completed())
        }
    }

    override suspend fun status(): ProviderStatus = ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(4096))

    override suspend fun countTokens(request: GenerationRequest): TokenCount = TokenCount(3)

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
        calls++
        outputLimit = request.maxOutputTokens
        return output(request)
    }
}
