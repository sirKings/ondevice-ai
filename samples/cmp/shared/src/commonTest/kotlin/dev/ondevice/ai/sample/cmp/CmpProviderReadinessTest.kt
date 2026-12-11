package dev.ondevice.ai.sample.cmp

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CmpProviderReadinessTest {
    @Test
    fun transientColdReadinessWaitsBetweenProbesWithoutGenerating() =
        runTest {
            val provider = StatusProvider { probe -> if (probe < 3) notReady else ready }
            assertSame(ready, awaitCmpProviderReadiness(provider))
            assertEquals(3, provider.probes)
            assertEquals(1_000L, testScheduler.currentTime)
            assertEquals(0, provider.generationAttempts)
        }

    @Test
    fun unsupportedDeviceReturnsImmediatelyWithoutRetry() =
        runTest {
            val unsupported = ProviderStatus(ProviderAvailability.Unavailable(UnavailableReason.UNSUPPORTED_DEVICE), capabilities)
            val provider = StatusProvider { unsupported }
            assertSame(unsupported, awaitCmpProviderReadiness(provider))
            assertEquals(1, provider.probes)
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(0, provider.generationAttempts)
        }

    @Test
    fun modelThatStaysColdStopsAtTheOverallDeadline() =
        runTest {
            val provider = StatusProvider { notReady }
            assertNull(awaitCmpProviderReadiness(provider))
            assertEquals(30_000L, testScheduler.currentTime)
            val finalProbes = provider.probes
            assertTrue(finalProbes > 1)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(finalProbes, provider.probes)
            assertEquals(0, provider.generationAttempts)
        }

    @Test
    fun overallDeadlineAlsoCancelsAnUnfinishedStatusProbe() =
        runTest {
            var probeCancelled = false
            val provider =
                StatusProvider {
                    try {
                        awaitCancellation()
                    } finally {
                        probeCancelled = true
                    }
                }
            assertNull(awaitCmpProviderReadiness(provider))
            assertEquals(30_000L, testScheduler.currentTime)
            assertTrue(probeCancelled)
            assertEquals(1, provider.probes)
            assertEquals(0, provider.generationAttempts)
        }

    @Test
    fun ownerCancellationIsPreservedAndStopsFurtherProbes() =
        runTest {
            val provider = StatusProvider { notReady }
            val pending = async { awaitCmpProviderReadiness(provider) }
            runCurrent()
            assertEquals(1, provider.probes)
            pending.cancelAndJoin()
            assertTrue(pending.isCancelled)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(1, provider.probes)
            assertEquals(0, provider.generationAttempts)
        }

    @Test
    fun providerExceptionIsPreservedWithoutRetry() =
        runTest {
            val failure = IllegalStateException("Authored status failure")
            val provider = StatusProvider { throw failure }
            val observed = assertFailsWith<IllegalStateException> { awaitCmpProviderReadiness(provider) }
            // JVM coroutine stack recovery can copy the exception, preserving its original as the cause.
            assertSame(failure, observed.cause ?: observed)
            assertEquals(1, provider.probes)
            assertEquals(0, provider.generationAttempts)
        }

    private class StatusProvider(
        private val probe: suspend (Int) -> ProviderStatus,
    ) : InferenceProvider {
        override val descriptor = ProviderDescriptor(ProviderId("cmp-readiness-test"), ExecutionLocation.ON_DEVICE)
        var probes = 0
        var generationAttempts = 0

        override suspend fun status(): ProviderStatus = probe(++probes)

        override suspend fun countTokens(request: GenerationRequest): TokenCount = error("Readiness must not count prompt tokens")

        override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
            generationAttempts++
            error("Readiness must not generate")
        }
    }

    private companion object {
        val capabilities = ProviderCapabilities(4_096, 128)
        val ready = ProviderStatus(ProviderAvailability.Available, capabilities)
        val notReady = ProviderStatus(ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY), capabilities)
    }
}
