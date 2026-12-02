package dev.ondevice.ai.testkit

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScriptedProviderTest {
    private val descriptor = ProviderDescriptor(ProviderId("fake"), ExecutionLocation.ON_DEVICE)
    private val request = GenerationRequest("Synthetic prompt")

    @Test
    fun defaultsAreDeterministicAndRecordInvocation() =
        runTest {
            val provider = ScriptedProvider(descriptor)

            assertEquals(ProviderAvailability.Available, provider.status().availability)
            assertEquals(4_096, provider.status().capabilities.contextWindowTokens)
            assertEquals(TokenCount(0), provider.countTokens(request))
            val events = provider.stream(request).toList()

            assertEquals(listOf(ProviderEvent.Completed()), events)
            assertEquals(
                ProviderCallCounts(statusCalls = 2, tokenCountCalls = 1, streamCollections = 1, finishedStreams = 1),
                provider.calls.value,
            )
            val observations = provider.observations.value
            assertSame(request, assertIs<ProviderObservation.TokenCountRequested>(observations[2]).request)
            assertSame(request, assertIs<ProviderObservation.StreamCollected>(observations[3]).request)
            assertEquals(ProviderEvent.Completed(), assertIs<ProviderObservation.EventProduced>(observations[4]).event)
        }

    @Test
    fun customBehaviorsReceiveOriginalRequest() =
        runTest {
            val unavailable =
                ProviderStatus(
                    ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY),
                    ProviderCapabilities(1_024),
                )
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    statusBehavior = { unavailable },
                    tokenCountBehavior = {
                        assertSame(request, it)
                        TokenCount(17, TokenAccuracy.EXACT)
                    },
                    streamBehavior = {
                        assertSame(request, it)
                        flowOf(ProviderEvent.TextDelta("Synthetic output"), ProviderEvent.Completed())
                    },
                )

            assertSame(unavailable, provider.status())
            assertEquals(TokenCount(17, TokenAccuracy.EXACT), provider.countTokens(request))
            assertEquals(2, provider.stream(request).toList().size)
        }

    @Test
    fun streamIsColdAndEachCollectionGetsFreshScript() =
        runTest {
            var invocations = 0
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    streamBehavior = {
                        invocations += 1
                        flowOf(ProviderEvent.TextDelta("run $invocations"), ProviderEvent.Completed())
                    },
                )
            val stream = provider.stream(request)
            assertEquals(0, invocations)
            assertEquals(0, provider.calls.value.streamCollections)

            assertEquals(ProviderEvent.TextDelta("run 1"), stream.toList().first())
            assertEquals(ProviderEvent.TextDelta("run 2"), stream.toList().first())
            assertEquals(2, provider.calls.value.finishedStreams)
        }

    @Test
    fun cancellationReleasesScriptAndUpdatesLifecycleCounters() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            var released = false
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    streamBehavior = {
                        flow {
                            try {
                                entered.complete(Unit)
                                awaitCancellation()
                            } finally {
                                released = true
                            }
                        }
                    },
                )
            val job = launch { provider.stream(request).collect() }
            entered.await()
            assertEquals(1, provider.calls.value.activeStreams)

            job.cancelAndJoin()

            assertTrue(released)
            assertEquals(ProviderCallCounts(streamCollections = 1, finishedStreams = 1, cancelledStreams = 1), provider.calls.value)
        }

    @Test
    fun shortCircuitingCollectorCancelsTheScript() =
        runTest {
            var released = false
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    streamBehavior = {
                        flow {
                            try {
                                emit(ProviderEvent.TextDelta("first"))
                                error("The second event must never be produced")
                            } finally {
                                released = true
                            }
                        }
                    },
                )

            assertEquals(listOf(ProviderEvent.TextDelta("first")), provider.stream(request).take(1).toList())
            assertTrue(released)
            assertEquals(1, provider.calls.value.cancelledStreams)
            assertEquals(0, provider.calls.value.activeStreams)
        }

    @Test
    fun expectedProviderExceptionsRemainUnchanged() =
        runTest {
            val failure = ProviderException(ProviderFailure(descriptor.id, FailureReason.UNAVAILABLE))
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    statusBehavior = { throw failure },
                    tokenCountBehavior = { throw failure },
                    streamBehavior = { throw failure },
                )

            assertSame(failure, assertFailsWith<ProviderException> { provider.status() })
            assertSame(failure, assertFailsWith<ProviderException> { provider.countTokens(request) })
            assertSame(failure, assertFailsWith<ProviderException> { provider.stream(request).collect() })
            assertEquals(1, provider.calls.value.failedStreams)
            assertEquals(1, provider.calls.value.finishedStreams)
        }

    @Test
    fun statusAndCountingCancellationPropagate() =
        runTest {
            val cancelled = CancellationException("Synthetic cancellation")
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    statusBehavior = { throw cancelled },
                    tokenCountBehavior = { throw cancelled },
                )

            assertSame(cancelled, assertFailsWith<CancellationException> { provider.status() })
            assertSame(cancelled, assertFailsWith<CancellationException> { provider.countTokens(request) })
            assertEquals(1, provider.calls.value.statusCalls)
            assertEquals(1, provider.calls.value.tokenCountCalls)
        }

    @Test
    fun downstreamExceptionsAreNotTranslated() =
        runTest {
            val consumerFailure = IllegalStateException("Synthetic collector failure")
            val provider = ScriptedProvider(descriptor)

            assertSame(
                consumerFailure,
                assertFailsWith<IllegalStateException> {
                    provider.stream(request).collect { throw consumerFailure }
                },
            )
            assertEquals(1, provider.calls.value.failedStreams)
        }

    @Test
    fun concurrentCollectionsHaveIndependentLifecycle() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var activeScripts = 0
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    streamBehavior = {
                        flow {
                            activeScripts += 1
                            if (activeScripts == 2) entered.complete(Unit)
                            release.await()
                            emit(ProviderEvent.Completed())
                        }
                    },
                )
            val first = async { provider.stream(request).toList() }
            val second = async { provider.stream(request).toList() }
            entered.await()
            assertEquals(2, provider.calls.value.activeStreams)

            release.complete(Unit)
            first.await()
            second.await()

            assertEquals(2, provider.calls.value.finishedStreams)
            assertEquals(0, provider.calls.value.activeStreams)
        }

    @Test
    fun instrumentationKeepsAllUpdatesFromParallelCallers() =
        runTest {
            val provider = ScriptedProvider(descriptor)
            coroutineScope {
                List(64) {
                    launch(Dispatchers.Default) {
                        provider.status()
                        provider.countTokens(request)
                        provider.stream(request).collect()
                    }
                }.joinAll()
            }

            assertEquals(
                ProviderCallCounts(statusCalls = 64, tokenCountCalls = 64, streamCollections = 64, finishedStreams = 64),
                provider.calls.value,
            )
            assertEquals(64 * 4, provider.observations.value.size)
        }

    @Test
    fun stringRepresentationsContainNoRequestOrOutput() =
        runTest {
            val prompt = "Synthetic private input marker"
            val output = "Synthetic private output marker"
            val provider =
                ScriptedProvider(
                    descriptor = descriptor,
                    streamBehavior = { flowOf(ProviderEvent.TextDelta(output), ProviderEvent.Completed()) },
                )
            val sensitiveRequest = GenerationRequest(prompt)
            provider.countTokens(sensitiveRequest)
            provider.stream(sensitiveRequest).collect()

            val descriptions = provider.toString() + provider.observations.value.toString()
            assertTrue(prompt !in descriptions)
            assertTrue(output !in descriptions)
        }
}
