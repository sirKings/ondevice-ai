package dev.ondevice.ai.routing

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ConstrainedInferenceProvider
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaValue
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

class ConstraintRoutingTest {
    private val constraint = JsonOutputConstraint(JsonSchemaValue.Boolean)
    private val request = GenerationRequest("private task", constraint, maxOutputTokens = 16)

    @Test
    fun deniedRemoteHasNoStatusSchemaOrCountingCalls() =
        runTest {
            val remote = NativeProvider("remote", ExecutionLocation.REMOTE)
            val rejected = assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(remote)).select(request, localOnly()))
            assertEquals(RejectionReason.REMOTE_NOT_ALLOWED, rejected.rejections.single().reason)
            assertEquals(0, remote.statusCalls + remote.checkCalls + remote.countCalls)
        }

    @Test
    fun claimedCapabilityWithoutNativeContractCannotIgnoreConstraint() =
        runTest {
            val plain = PlainProvider("dishonest").apply { features += Capability.STRUCTURED_OUTPUT }
            val rejected = assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(plain)).select(request, localOnly()))
            assertEquals(RejectionReason.CONSTRAINT_UNSUPPORTED, rejected.rejections.single().reason)
            assertEquals(0, plain.countCalls)
        }

    @Test
    fun missingNativeCapabilityIsRejectedBeforeSchemaCheck() =
        runTest {
            val provider = NativeProvider("missing").apply { features -= Capability.STRUCTURED_OUTPUT }
            val rejected = assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(provider)).select(request, localOnly()))
            assertEquals(RejectionReason.MISSING_CAPABILITY, rejected.rejections.single().reason)
            assertEquals(0, provider.checkCalls + provider.countCalls)
        }

    @Test
    fun compatibleLocalReceivesOriginalConstraintAndRetainsPriority() =
        runTest {
            val cloud = NativeProvider("cloud", ExecutionLocation.REMOTE)
            val local = NativeProvider("local")
            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(cloud, local)).select(request, preferLocal(setOf(cloud.descriptor.id))),
                )
            assertSame(local, selected.provider)
            assertSame(constraint, local.counted!!.outputConstraint)
            assertEquals(1, local.checkCalls)
            assertEquals(0, cloud.statusCalls + cloud.checkCalls + cloud.countCalls)
        }

    @Test
    fun incompatibleSchemaSkipsCountingAndCanSelectExplicitlyAllowedCloud() =
        runTest {
            val local =
                NativeProvider("local").apply {
                    support =
                        ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE)
                }
            val cloud = NativeProvider("cloud", ExecutionLocation.REMOTE)
            val selected =
                assertIs<RoutingDecision.Selected>(
                    InferenceRouter(listOf(local, cloud)).select(request, preferLocal(setOf(cloud.descriptor.id))),
                )
            assertSame(cloud, selected.provider)
            assertEquals(0, local.countCalls)
            assertEquals(1, cloud.checkCalls)
        }

    @Test
    fun noCompatibleProviderDoesNotDowngradeToPlainText() =
        runTest {
            val native =
                NativeProvider("native").apply {
                    support =
                        ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE)
                }
            val plain = PlainProvider("plain")
            val result = assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(native, plain)).select(request, localOnly()))
            assertEquals(
                listOf(RejectionReason.CONSTRAINT_UNSUPPORTED, RejectionReason.MISSING_CAPABILITY),
                result.rejections.map { it.reason },
            )
            assertEquals(0, native.countCalls + plain.countCalls)
        }

    @Test
    fun outputCapIsCheckedBeforeConstraintCompatibility() =
        runTest {
            val p = NativeProvider("small").apply { outputCap = 8 }
            val result = assertIs<RoutingDecision.Rejected>(InferenceRouter(listOf(p)).select(request, localOnly()))
            assertEquals(RejectionReason.OUTPUT_LIMIT_EXCEEDED, result.rejections.single().reason)
            assertEquals(0, p.checkCalls + p.countCalls)
        }

    @Test
    fun textRequestDoesNotInvokeNativeNegotiation() =
        runTest {
            val p = NativeProvider("native")
            assertIs<RoutingDecision.Selected>(InferenceRouter(listOf(p)).select(GenerationRequest("text"), localOnly()))
            assertEquals(0, p.checkCalls)
            assertEquals(null, p.counted!!.outputConstraint)
        }

    @Test
    fun transientCompatibilityFailureIsSafePreflightRejection() =
        runTest {
            val first =
                NativeProvider(
                    "first",
                ).apply { error = ProviderException(ProviderFailure(descriptor.id, FailureReason.UNAVAILABLE)) }
            val second = NativeProvider("second")
            assertSame(
                second,
                assertIs<RoutingDecision.Selected>(InferenceRouter(listOf(first, second)).select(request, localOnly())).provider,
            )
            assertEquals(0, first.countCalls)
        }

    @Test
    fun terminalAndMisattributedCompatibilityFailuresDoNotSwitchProviders() =
        runTest {
            for ((reason, id, expected) in listOf(
                Triple(FailureReason.BLOCKED, "first", FailureReason.BLOCKED),
                Triple(FailureReason.UNAVAILABLE, "different", FailureReason.PROTOCOL_VIOLATION),
            )) {
                val first = NativeProvider("first").apply { error = ProviderException(ProviderFailure(ProviderId(id), reason)) }
                val second = NativeProvider("second")
                val failed = assertIs<RoutingDecision.Failed>(InferenceRouter(listOf(first, second)).select(request, localOnly()))
                assertEquals(expected, failed.failure.reason)
                assertEquals(0, first.countCalls + second.statusCalls)
            }
        }

    @Test
    fun cancellingCompatibilityCallbackCannotReturnEligibleProvider() =
        runTest {
            val p = NativeProvider("cancel").apply { hook = { currentCoroutineContext().cancel() } }
            var returned = false
            val job =
                launch {
                    InferenceRouter(listOf(p)).select(request, localOnly())
                    returned = true
                }
            job.join()
            assertTrue(job.isCancelled)
            assertFalse(returned)
            assertEquals(0, p.countCalls)
        }

    @Test
    fun unexpectedCompatibilityBugPropagatesWithoutFallback() =
        runTest {
            val bug = Bug("schema")
            val p = NativeProvider("bug").apply { error = bug }
            val other = NativeProvider("other")
            assertSame(bug, assertFailsWith<Bug> { InferenceRouter(listOf(p, other)).select(request, localOnly()) })
            assertEquals(0, other.statusCalls)
        }

    private class Bug(
        val identity: String,
    ) : RuntimeException()

    private open class PlainProvider(
        id: String,
        location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
    ) : InferenceProvider {
        override val descriptor = ProviderDescriptor(ProviderId(id), location)
        var features = setOf(Capability.TEXT_GENERATION, Capability.STREAMING)
        var outputCap = 2048
        var statusCalls = 0
        var countCalls = 0
        var counted: GenerationRequest? = null

        override suspend fun status(): ProviderStatus {
            statusCalls++
            return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(2048, outputCap, features))
        }

        override suspend fun countTokens(request: GenerationRequest): TokenCount {
            countCalls++
            counted = request
            return TokenCount(1)
        }

        override fun stream(request: GenerationRequest): Flow<ProviderEvent> = flowOf(ProviderEvent.Completed())
    }

    private class NativeProvider(
        id: String,
        location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
    ) : PlainProvider(id, location),
        ConstrainedInferenceProvider {
        var support: ConstraintSupport = ConstraintSupport.Supported
        var error: Throwable? = null
        var hook: suspend () -> Unit = {}
        var checkCalls = 0

        init {
            features += Capability.STRUCTURED_OUTPUT
        }

        override suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport {
            checkCalls++
            hook()
            error?.let { throw it }
            return support
        }
    }
}
