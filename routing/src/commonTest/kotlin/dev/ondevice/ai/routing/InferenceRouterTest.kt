@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.routing

import dev.ondevice.ai.core.Capability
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
import dev.ondevice.ai.core.ProviderRejection
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.RejectionReason
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class InferenceRouterTest {
    private val request = GenerationRequest("A private document", maxOutputTokens = 128)

    @Test
    fun localOnlyDoesNotProbeOrCountAnyRemoteProvider() =
        runTest {
            val pcc = TestProvider("apple-pcc", ExecutionLocation.REMOTE)
            val gemini = TestProvider("gemini", ExecutionLocation.REMOTE)

            val decision =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(pcc, gemini)).select(request, localOnly()),
                )

            assertEquals(
                listOf(
                    ProviderRejection(pcc.descriptor.id, RejectionReason.REMOTE_NOT_ALLOWED),
                    ProviderRejection(gemini.descriptor.id, RejectionReason.REMOTE_NOT_ALLOWED),
                ),
                decision.rejections,
            )
            assertEquals(0, pcc.statusCalls + pcc.countCalls + gemini.statusCalls + gemini.countCalls)
        }

    @Test
    fun allowingGeminiDoesNotAuthorizePcc() =
        runTest {
            val pcc = TestProvider("apple-pcc", ExecutionLocation.REMOTE)
            val gemini = TestProvider("gemini", ExecutionLocation.REMOTE)

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(pcc, gemini)).select(
                        request,
                        preferLocal(allowedCloudProviders = setOf(gemini.descriptor.id)),
                    ),
                )

            assertSame(gemini, selected.provider)
            assertEquals(0, pcc.statusCalls + pcc.countCalls)
            assertEquals(1, gemini.statusCalls)
            assertEquals(1, gemini.countCalls)
        }

    @Test
    fun allowingPccDoesNotAuthorizeGemini() =
        runTest {
            val gemini = TestProvider("gemini", ExecutionLocation.REMOTE)
            val pcc = TestProvider("apple-pcc", ExecutionLocation.REMOTE)

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(gemini, pcc)).select(
                        request,
                        preferLocal(allowedCloudProviders = setOf(pcc.descriptor.id)),
                    ),
                )

            assertSame(pcc, selected.provider)
            assertEquals(0, gemini.statusCalls + gemini.countCalls)
        }

    @Test
    fun localProviderIsPreferredRegardlessOfRegistrationOrder() =
        runTest {
            val remote = TestProvider("gemini", ExecutionLocation.REMOTE)
            val local = TestProvider("local")

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(remote, local)).select(
                        request,
                        preferLocal(setOf(remote.descriptor.id)),
                    ),
                )

            assertSame(local, selected.provider)
            assertEquals(0, remote.statusCalls + remote.countCalls)
        }

    @Test
    fun registrationOrderBreaksTiesBetweenLocalProviders() =
        runTest {
            val first = TestProvider("first")
            val second = TestProvider("second")

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(first, second)).select(request, localOnly()),
                )

            assertSame(first, selected.provider)
            assertEquals(0, second.statusCalls + second.countCalls)
        }

    @Test
    fun registrationOrderBreaksTiesBetweenPermittedRemoteProviders() =
        runTest {
            val first = TestProvider("first", ExecutionLocation.REMOTE)
            val second = TestProvider("second", ExecutionLocation.REMOTE)

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(first, second)).select(
                        request,
                        preferLocal(setOf(first.descriptor.id, second.descriptor.id)),
                    ),
                )

            assertSame(first, selected.provider)
            assertEquals(0, second.statusCalls + second.countCalls)
        }

    @Test
    fun unavailableProvidersAreNotGivenTheRequestForCounting() =
        runTest {
            val unavailable =
                TestProvider("downloading").apply {
                    availability = ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY)
                }
            val available = TestProvider("ready")

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(unavailable, available)).select(request, localOnly()),
                )

            assertSame(available, selected.provider)
            assertEquals(1, unavailable.statusCalls)
            assertEquals(0, unavailable.countCalls)
        }

    @Test
    fun unavailableProviderHasAnExplicitRejection() =
        runTest {
            val provider =
                TestProvider("pcc", ExecutionLocation.REMOTE).apply {
                    availability = ProviderAvailability.Unavailable(UnavailableReason.MISSING_ENTITLEMENT)
                }

            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(provider)).select(
                        request,
                        preferLocal(setOf(provider.descriptor.id)),
                    ),
                )

            assertEquals(RejectionReason.UNAVAILABLE, rejected.rejections.single().reason)
            assertEquals(0, provider.countCalls)
        }

    @Test
    fun missingRequiredCapabilitiesAreRejectedBeforeCounting() =
        runTest {
            val provider = TestProvider("text-only")
            val structured =
                GenerationRequest(
                    "Create a typed object",
                    requiredCapabilities = setOf(Capability.STRUCTURED_OUTPUT),
                )

            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(provider)).select(structured, localOnly()),
                )

            assertEquals(RejectionReason.MISSING_CAPABILITY, rejected.rejections.single().reason)
            assertEquals(0, provider.countCalls)
        }

    @Test
    fun outputAtProviderCapIsEligibleWhenTotalContextFits() =
        runTest {
            val provider =
                TestProvider("mlkit").apply {
                    contextWindowTokens = 32_768
                    maxOutputTokens = 4_096
                }
            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(provider)).select(
                        GenerationRequest("At native output cap", maxOutputTokens = 4_096),
                        localOnly(),
                    ),
                )

            assertSame(provider, selected.provider)
            assertEquals(1, provider.countCalls)
        }

    @Test
    fun outputAboveProviderCapIsRejectedBeforeCountingDespiteSpareContext() =
        runTest {
            val provider =
                TestProvider("mlkit").apply {
                    contextWindowTokens = 32_768
                    maxOutputTokens = 4_096
                }
            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(provider)).select(
                        GenerationRequest("Above native output cap", maxOutputTokens = 4_097),
                        localOnly(),
                    ),
                )

            assertEquals(
                listOf(ProviderRejection(provider.descriptor.id, RejectionReason.OUTPUT_LIMIT_EXCEEDED)),
                rejected.rejections,
            )
            assertEquals(1, provider.statusCalls)
            assertEquals(0, provider.countCalls)
        }

    @Test
    fun outputCapRejectionSelectsOnlyAnAuthorizedAlternative() =
        runTest {
            val local = TestProvider("local").apply { maxOutputTokens = 64 }
            val denied = TestProvider("apple-pcc", ExecutionLocation.REMOTE)
            val allowed = TestProvider("gemini", ExecutionLocation.REMOTE)
            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(local, denied, allowed)).select(
                        request,
                        preferLocal(allowedCloudProviders = setOf(allowed.descriptor.id)),
                    ),
                )

            assertSame(allowed, selected.provider)
            assertEquals(0, local.countCalls)
            assertEquals(0, denied.statusCalls + denied.countCalls)
            assertEquals(1, allowed.countCalls)
        }

    @Test
    fun localOnlyStillForbidsRemoteProbesAfterOutputCapRejection() =
        runTest {
            val local = TestProvider("local").apply { maxOutputTokens = 64 }
            val remote = TestProvider("gemini", ExecutionLocation.REMOTE)
            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(remote, local)).select(request, localOnly()),
                )

            assertEquals(
                listOf(
                    ProviderRejection(local.descriptor.id, RejectionReason.OUTPUT_LIMIT_EXCEEDED),
                    ProviderRejection(remote.descriptor.id, RejectionReason.REMOTE_NOT_ALLOWED),
                ),
                rejected.rejections,
            )
            assertEquals(0, local.countCalls)
            assertEquals(0, remote.statusCalls + remote.countCalls)
        }

    @Test
    fun contextBudgetIncludesInputOutputAndSafetyMarginAtExactBoundary() =
        runTest {
            val provider =
                TestProvider("boundary").apply {
                    contextWindowTokens = 1_000
                    count = TokenCount(808, TokenAccuracy.EXACT)
                }

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(provider)).select(request, localOnly(safetyMarginTokens = 64)),
                )

            assertSame(provider, selected.provider)
            assertSame(provider.count, selected.tokenCount)
            assertSame(request, provider.countedRequest)
        }

    @Test
    fun exceedingContextByOneTokenIsRejected() =
        runTest {
            val provider =
                TestProvider("overflow").apply {
                    contextWindowTokens = 1_000
                    count = TokenCount(809, TokenAccuracy.EXACT)
                }

            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(provider)).select(request, localOnly(safetyMarginTokens = 64)),
                )

            assertEquals(RejectionReason.CONTEXT_EXCEEDED, rejected.rejections.single().reason)
        }

    @Test
    fun largeCountsCannotOverflowIntoAnEligibleBudget() =
        runTest {
            val provider =
                TestProvider("overflow").apply {
                    contextWindowTokens = Int.MAX_VALUE
                    count = TokenCount(Int.MAX_VALUE)
                }

            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(provider)).select(
                        GenerationRequest("Large reserve", maxOutputTokens = Int.MAX_VALUE),
                        localOnly(safetyMarginTokens = Int.MAX_VALUE),
                    ),
                )

            assertEquals(RejectionReason.CONTEXT_EXCEEDED, rejected.rejections.single().reason)
        }

    @Test
    fun overflowingLocalContextCanSelectAnAuthorizedCloudProvider() =
        runTest {
            val local = TestProvider("local").apply { contextWindowTokens = 128 }
            val cloud = TestProvider("gemini", ExecutionLocation.REMOTE)

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(local, cloud)).select(
                        request,
                        preferLocal(setOf(cloud.descriptor.id)),
                    ),
                )

            assertSame(cloud, selected.provider)
        }

    @Test
    fun excludedProvidersAreNeverProbedAndDoNotAppearInRejections() =
        runTest {
            val excluded = TestProvider("already-attempted")
            val denied = TestProvider("not-authorized", ExecutionLocation.REMOTE)

            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(excluded, denied)).select(
                        request,
                        localOnly(),
                        excludedProviderIds = setOf(excluded.descriptor.id),
                    ),
                )

            assertEquals(0, excluded.statusCalls + excluded.countCalls)
            assertEquals(listOf(denied.descriptor.id), rejected.rejections.map { it.providerId })
        }

    @Test
    fun repeatedSelectionObtainsFreshAvailability() =
        runTest {
            val first = TestProvider("first")
            val second = TestProvider("second")
            val router = InferenceRouter(listOf(first, second))

            assertSame(first, assertIs<RoutingDecision.Selected>(router.select(request, localOnly())).provider)
            first.availability = ProviderAvailability.Unavailable(UnavailableReason.RESOURCE_LIMITED)
            assertSame(second, assertIs<RoutingDecision.Selected>(router.select(request, localOnly())).provider)

            assertEquals(2, first.statusCalls)
            assertEquals(1, first.countCalls)
        }

    @Test
    fun repeatedSelectionObtainsFreshTokenCounts() =
        runTest {
            val provider = TestProvider("changing-model")
            val router = InferenceRouter(listOf(provider))

            assertIs<RoutingDecision.Selected>(router.select(request, localOnly()))
            provider.count = TokenCount(Int.MAX_VALUE)
            assertIs<RoutingDecision.Rejected>(router.select(request, localOnly()))

            assertEquals(2, provider.countCalls)
        }

    @Test
    fun emptyRegistryProducesAnEmptyRejectionList() =
        runTest {
            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(emptyList()).select(request, localOnly()),
                )

            assertTrue(rejected.rejections.isEmpty())
        }

    @Test
    fun duplicateIdentitiesAreRejectedEvenForDifferentExecutionLocations() {
        assertFailsWith<IllegalArgumentException> {
            InferenceRouter(listOf(TestProvider("same"), TestProvider("same", ExecutionLocation.REMOTE)))
        }
    }

    @Test
    fun registryIsASnapshotOfTheCallerList() =
        runTest {
            val provider = TestProvider("registered")
            val original = mutableListOf<InferenceProvider>(provider)
            val router = InferenceRouter(original)
            original.clear()

            assertEquals(listOf(provider), router.providers)
            assertSame(provider, assertIs<RoutingDecision.Selected>(router.select(request, localOnly())).provider)
        }

    @Test
    fun changingTheCallerAllowlistCannotWidenPermissions() =
        runTest {
            val provider = TestProvider("gemini", ExecutionLocation.REMOTE)
            val original = mutableSetOf<ProviderId>()
            val policy = preferLocal(original)
            original += provider.descriptor.id

            assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(provider)).select(request, policy))
            assertTrue(policy.allowedCloudProviders.isEmpty())
            assertEquals(0, provider.statusCalls + provider.countCalls)
        }

    @Test
    fun changingTheCallerAllowlistCannotRemoveThePolicySnapshot() {
        val allowed = ProviderId("gemini")
        val original = mutableSetOf(allowed)
        val policy = preferLocal(original)
        original.clear()

        assertEquals(setOf(allowed), policy.allowedCloudProviders)
    }

    @Test
    fun policyLimitsAreValidated() {
        assertFailsWith<IllegalArgumentException> { localOnly(maxAttempts = 0) }
        assertFailsWith<IllegalArgumentException> { preferLocal(maxAttempts = -1) }
        assertFailsWith<IllegalArgumentException> { localOnly(safetyMarginTokens = -1) }
        assertEquals(1, localOnly(maxAttempts = 1, safetyMarginTokens = 0).maxAttempts)
    }

    @Test
    fun preferLocalDeniesCloudUnlessExplicitlyAllowed() =
        runTest {
            val provider = TestProvider("cloud", ExecutionLocation.REMOTE)

            assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(provider)).select(request, preferLocal()))

            assertEquals(0, provider.statusCalls + provider.countCalls)
        }

    @Test
    fun executionLocationControlsPrivacyRatherThanProviderName() =
        runTest {
            val provider = TestProvider("local", ExecutionLocation.REMOTE)

            assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(provider)).select(request, localOnly()))

            assertEquals(0, provider.statusCalls + provider.countCalls)
        }

    @Test
    fun expectedStatusFailuresProduceSafeRejections() =
        runTest {
            val provider =
                TestProvider("unavailable").apply {
                    statusError = ProviderException(ProviderFailure(descriptor.id, FailureReason.UNAVAILABLE))
                }

            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(provider)).select(request, localOnly()),
                )

            assertEquals(
                listOf(ProviderRejection(provider.descriptor.id, RejectionReason.UNAVAILABLE)),
                rejected.rejections,
            )
            assertEquals(0, provider.countCalls)
        }

    @Test
    fun expectedCountingFailuresProduceSafeRejections() =
        runTest {
            val provider =
                TestProvider("counter").apply {
                    countError = ProviderException(ProviderFailure(descriptor.id, FailureReason.NETWORK))
                }

            val rejected =
                assertIs<RoutingDecision.Rejected>(
                    InferenceRouter(listOf(provider)).select(request, localOnly()),
                )

            assertEquals(
                listOf(ProviderRejection(provider.descriptor.id, RejectionReason.TOKEN_COUNT_FAILED)),
                rejected.rejections,
            )
        }

    @Test
    fun selectionContinuesAfterAnExpectedStatusFailure() =
        runTest {
            val failing =
                TestProvider("failing").apply {
                    statusError = ProviderException(ProviderFailure(descriptor.id, FailureReason.UNAVAILABLE))
                }
            val ready = TestProvider("ready")

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(failing, ready)).select(request, localOnly()),
                )

            assertSame(ready, selected.provider)
        }

    @Test
    fun selectionContinuesAfterATransientCountingFailure() =
        runTest {
            val failing =
                TestProvider("failing").apply {
                    countError = ProviderException(ProviderFailure(descriptor.id, FailureReason.NETWORK))
                }
            val ready = TestProvider("ready")

            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(failing, ready)).select(request, localOnly()),
                )

            assertSame(ready, selected.provider)
        }

    @Test
    fun nonTransientStatusFailuresCannotSwitchProviders() =
        runTest {
            for (reason in FailureReason.entries.filterNot { ProviderFailure(ProviderId("first"), it).permitsFallback }) {
                val failure = ProviderFailure(ProviderId("first"), reason)
                val first = TestProvider("first").apply { statusError = ProviderException(failure) }
                val other = TestProvider("other")

                val decision =
                    assertIs<RoutingDecision.Failed>(
                        InferenceRouter(listOf(first, other)).select(request, localOnly()),
                    )

                assertSame(failure, decision.failure)
                assertEquals(0, first.countCalls, reason.name)
                assertEquals(0, other.statusCalls + other.countCalls, reason.name)
            }
        }

    @Test
    fun nonTransientCountingFailuresCannotSwitchProviders() =
        runTest {
            for (reason in FailureReason.entries.filterNot {
                it == FailureReason.CONTEXT_EXCEEDED || ProviderFailure(ProviderId("first"), it).permitsFallback
            }) {
                val failure = ProviderFailure(ProviderId("first"), reason)
                val first = TestProvider("first").apply { countError = ProviderException(failure) }
                val other = TestProvider("other")

                val decision =
                    assertIs<RoutingDecision.Failed>(
                        InferenceRouter(listOf(first, other)).select(request, localOnly()),
                    )

                assertSame(failure, decision.failure)
                assertEquals(0, other.statusCalls + other.countCalls, reason.name)
            }
        }

    @Test
    fun statusFailureWithAnotherProviderIdentityStopsSelection() =
        runTest {
            val first =
                TestProvider("first").apply {
                    statusError = ProviderException(ProviderFailure(ProviderId("impersonated"), FailureReason.NETWORK))
                }
            val other = TestProvider("other")

            val decision =
                assertIs<RoutingDecision.Failed>(
                    InferenceRouter(listOf(first, other)).select(request, localOnly()),
                )

            assertEquals(ProviderFailure(first.descriptor.id, FailureReason.PROTOCOL_VIOLATION), decision.failure)
            assertEquals(0, first.countCalls + other.statusCalls + other.countCalls)
        }

    @Test
    fun countingFailureWithAnotherProviderIdentityStopsSelection() =
        runTest {
            val first =
                TestProvider("first").apply {
                    countError = ProviderException(ProviderFailure(ProviderId("impersonated"), FailureReason.NETWORK))
                }
            val other = TestProvider("other")

            val decision =
                assertIs<RoutingDecision.Failed>(
                    InferenceRouter(listOf(first, other)).select(request, localOnly()),
                )

            assertEquals(ProviderFailure(first.descriptor.id, FailureReason.PROTOCOL_VIOLATION), decision.failure)
            assertEquals(0, other.statusCalls + other.countCalls)
        }

    @Test
    fun cancellationDuringStatusPropagatesWithoutSelectingAnotherProvider() =
        runTest {
            val cancellation = CancellationException("Caller cancelled")
            val failing = TestProvider("cancelled").apply { statusError = cancellation }
            val other = TestProvider("other")

            val thrown =
                assertFailsWith<CancellationException> {
                    InferenceRouter(listOf(failing, other)).select(request, localOnly())
                }

            assertSame(cancellation, thrown)
            assertEquals(0, other.statusCalls + other.countCalls)
        }

    @Test
    fun cancellationDuringCountingPropagatesWithoutSelectingAnotherProvider() =
        runTest {
            val cancellation = CancellationException("Caller cancelled")
            val failing = TestProvider("cancelled").apply { countError = cancellation }
            val other = TestProvider("other")

            val thrown =
                assertFailsWith<CancellationException> {
                    InferenceRouter(listOf(failing, other)).select(request, localOnly())
                }

            assertSame(cancellation, thrown)
            assertEquals(0, other.statusCalls + other.countCalls)
        }

    @Test
    fun cancelledStatusCallbackCannotProceedToTokenCounting() =
        runTest {
            val provider =
                TestProvider("cancelled").apply {
                    onStatus = { currentCoroutineContext().cancel() }
                }
            var selectionReturned = false
            val job =
                launch {
                    InferenceRouter(listOf(provider)).select(request, localOnly())
                    selectionReturned = true
                }

            job.join()

            assertTrue(job.isCancelled)
            assertFalse(selectionReturned)
            assertEquals(0, provider.countCalls)
        }

    @Test
    fun cancelledCountingCallbackCannotReturnAnEligibleProvider() =
        runTest {
            val provider =
                TestProvider("cancelled").apply {
                    onCount = { currentCoroutineContext().cancel() }
                }
            var selectionReturned = false
            val job =
                launch {
                    InferenceRouter(listOf(provider)).select(request, localOnly())
                    selectionReturned = true
                }

            job.join()

            assertTrue(job.isCancelled)
            assertFalse(selectionReturned)
        }

    @Test
    fun unexpectedStatusErrorsPropagateWithoutFallback() =
        runTest {
            val defect = IllegalStateException("Adapter bug")
            val failing = TestProvider("bug").apply { statusError = defect }
            val other = TestProvider("other")

            val thrown =
                assertFailsWith<IllegalStateException> {
                    InferenceRouter(listOf(failing, other)).select(request, localOnly())
                }

            assertSame(defect, thrown)
            assertEquals(0, other.statusCalls + other.countCalls)
        }

    @Test
    fun unexpectedCountingErrorsPropagateWithoutFallback() =
        runTest {
            val defect = IllegalStateException("Adapter bug")
            val failing = TestProvider("bug").apply { countError = defect }
            val other = TestProvider("other")

            val thrown =
                assertFailsWith<IllegalStateException> {
                    InferenceRouter(listOf(failing, other)).select(request, localOnly())
                }

            assertSame(defect, thrown)
            assertEquals(0, other.statusCalls + other.countCalls)
        }

    @Test
    fun rejectedDecisionCopiesItsExplanations() {
        val original = mutableListOf(ProviderRejection(ProviderId("cloud"), RejectionReason.REMOTE_NOT_ALLOWED))
        val rejected = RoutingDecision.Rejected(original)
        original.clear()

        assertEquals(1, rejected.rejections.size)
    }

    private class TestProvider(
        id: String,
        location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
    ) : InferenceProvider {
        override val descriptor = ProviderDescriptor(ProviderId(id), location)
        var availability: ProviderAvailability = ProviderAvailability.Available
        var contextWindowTokens: Int = 2_048
        var maxOutputTokens: Int? = null
        var count: TokenCount = TokenCount(64)
        var statusError: Throwable? = null
        var countError: Throwable? = null
        var onStatus: suspend () -> Unit = {}
        var onCount: suspend () -> Unit = {}
        var statusCalls: Int = 0
        var countCalls: Int = 0
        var countedRequest: GenerationRequest? = null

        override suspend fun status(): ProviderStatus {
            statusCalls += 1
            onStatus()
            statusError?.let { throw it }
            return ProviderStatus(
                availability,
                ProviderCapabilities(contextWindowTokens, maxOutputTokens = maxOutputTokens ?: contextWindowTokens),
            )
        }

        override suspend fun countTokens(request: GenerationRequest): TokenCount {
            countCalls += 1
            countedRequest = request
            onCount()
            countError?.let { throw it }
            return count
        }

        override fun stream(request: GenerationRequest): Flow<ProviderEvent> = flowOf(ProviderEvent.Completed())
    }
}
