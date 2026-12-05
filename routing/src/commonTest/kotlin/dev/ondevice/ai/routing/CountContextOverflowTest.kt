package dev.ondevice.ai.routing

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.RejectionReason
import dev.ondevice.ai.core.TokenCount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class CountContextOverflowTest {
    private val request = GenerationRequest("synthetic complete request", maxOutputTokens = 10)

    @Test
    fun countOnlyContextOverflowSkipsToAnotherEligibleProvider() =
        runTest {
            val first = OverflowProvider("small").apply { countFailure = failure(FailureReason.CONTEXT_EXCEEDED) }
            val second = OverflowProvider("large")
            val selected = assertIs<RoutingDecision.Selected>(InferenceRouter(listOf(first, second)).select(request, localOnly()))
            assertSame(second, selected.provider)
            assertEquals(1, first.counts)
            assertEquals(1, second.counts)
            assertEquals(request, first.requests.single())
            assertEquals(request, second.requests.single())
            assertEquals(0, first.streams + second.streams)
        }

    @Test
    fun overflowOfEveryCounterProducesContextRejections() =
        runTest {
            val providers = listOf(OverflowProvider("a"), OverflowProvider("b"))
            for (provider in providers) provider.countFailure = provider.failure(FailureReason.CONTEXT_EXCEEDED)
            val rejected = assertIs<RoutingDecision.Rejected>(InferenceRouter(providers).select(request, localOnly()))
            assertEquals(listOf(RejectionReason.CONTEXT_EXCEEDED, RejectionReason.CONTEXT_EXCEEDED), rejected.rejections.map { it.reason })
            assertEquals(providers.map { it.descriptor.id }, rejected.rejections.map { it.providerId })
            assertEquals(listOf(1, 1), providers.map { it.counts })
        }

    @Test
    fun misattributedContextOverflowRemainsProtocolFailure() =
        runTest {
            val first =
                OverflowProvider("small").apply {
                    countFailure = ProviderException(ProviderFailure(ProviderId("unrelated"), FailureReason.CONTEXT_EXCEEDED))
                }
            val other = OverflowProvider("other")
            val failed = assertIs<RoutingDecision.Failed>(InferenceRouter(listOf(first, other)).select(request, localOnly()))
            assertEquals(ProviderFailure(first.descriptor.id, FailureReason.PROTOCOL_VIOLATION), failed.failure)
            assertEquals(0, other.statuses + other.counts)
        }

    @Test
    fun authenticationFailureDuringCountingDoesNotSwitchProviders() =
        runTest {
            val first = OverflowProvider("first").apply { countFailure = failure(FailureReason.AUTHENTICATION_FAILED) }
            val other = OverflowProvider("other")
            val failed = assertIs<RoutingDecision.Failed>(InferenceRouter(listOf(first, other)).select(request, localOnly()))
            assertEquals(FailureReason.AUTHENTICATION_FAILED, failed.failure.reason)
            assertEquals(0, other.statuses + other.counts)
        }

    @Test
    fun contextFailureFromStatusIsNotAnInputCountingRejection() =
        runTest {
            val first = OverflowProvider("first").apply { statusFailure = failure(FailureReason.CONTEXT_EXCEEDED) }
            val other = OverflowProvider("other")
            val failed = assertIs<RoutingDecision.Failed>(InferenceRouter(listOf(first, other)).select(request, localOnly()))
            assertEquals(FailureReason.CONTEXT_EXCEEDED, failed.failure.reason)
            assertEquals(0, first.counts)
            assertEquals(0, other.statuses + other.counts)
        }

    @Test
    fun localCountingOverflowDoesNotAuthorizeRemoteProbes() =
        runTest {
            val local = OverflowProvider("local").apply { countFailure = failure(FailureReason.CONTEXT_EXCEEDED) }
            val remote = OverflowProvider("remote", ExecutionLocation.REMOTE)
            val rejected = assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(local, remote)).select(request, localOnly()))
            assertEquals(
                listOf(RejectionReason.CONTEXT_EXCEEDED, RejectionReason.REMOTE_NOT_ALLOWED),
                rejected.rejections.map { it.reason },
            )
            assertEquals(0, remote.statuses + remote.counts + remote.streams)
        }

    @Test
    fun explicitlyAuthorizedRemoteCanFollowLocalCountingOverflow() =
        runTest {
            val local = OverflowProvider("local").apply { countFailure = failure(FailureReason.CONTEXT_EXCEEDED) }
            val remote = OverflowProvider("remote", ExecutionLocation.REMOTE)
            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(local, remote)).select(request, preferLocal(setOf(remote.descriptor.id))),
                )
            assertSame(remote, selected.provider)
            assertEquals(1, remote.counts)
            assertEquals(0, remote.streams)
        }
}

private class OverflowProvider(
    id: String,
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId(id), location)
    var statuses = 0
    var counts = 0
    var streams = 0
    val requests = mutableListOf<GenerationRequest>()
    var countFailure: ProviderException? = null
    var statusFailure: ProviderException? = null

    override suspend fun status(): ProviderStatus {
        statuses++
        statusFailure?.let { throw it }
        return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(1_000))
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        counts++
        requests += request
        countFailure?.let { throw it }
        return TokenCount(10)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
        streams++
        return emptyFlow()
    }

    fun failure(reason: FailureReason): ProviderException = ProviderException(ProviderFailure(descriptor.id, reason))
}
