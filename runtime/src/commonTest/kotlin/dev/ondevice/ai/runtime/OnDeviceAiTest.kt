package dev.ondevice.ai.runtime

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.routing.preferLocal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OnDeviceAiTest {
    @BeforeTest
    fun startUninitialized() {
        OnDeviceAi.shutdown()
    }

    @AfterTest
    fun resetGlobalRegistration() {
        OnDeviceAi.shutdown()
    }

    @Test
    fun generationAndStreamCreationRequireInitialization() =
        runTest {
            assertFalse(OnDeviceAi.isInitialized)
            assertFailsWith<IllegalStateException> { OnDeviceAi.generate("Hello") }
            assertFailsWith<IllegalStateException> { OnDeviceAi.generate(GenerationRequest("Hello")) }
            assertFailsWith<IllegalStateException> { OnDeviceAi.stream("Hello") }
            assertFailsWith<IllegalStateException> { OnDeviceAi.stream(GenerationRequest("Hello")) }
            OnDeviceAi.shutdown()
            OnDeviceAi.shutdown()
            assertFalse(OnDeviceAi.isInitialized)
        }

    @Test
    fun convenienceInitializationRegistersWithoutProbingOrLoadingProviders() {
        val provider = FacadeProvider("local")
        OnDeviceAi.initialize(provider)
        assertTrue(OnDeviceAi.isInitialized)
        assertUntouched(provider)
        OnDeviceAi.shutdown()
        assertFalse(OnDeviceAi.isInitialized)
        assertUntouched(provider)
    }

    @Test
    fun invalidConfigurationLeavesGlobalStateAvailableForAValidInitialization() {
        val first = FacadeProvider("same")
        val duplicate = FacadeProvider("same")
        assertFailsWith<IllegalArgumentException> { OnDeviceAi.initialize {} }
        assertFalse(OnDeviceAi.isInitialized)
        assertFailsWith<IllegalArgumentException> {
            OnDeviceAi.initialize {
                provider(first)
                provider(duplicate)
            }
        }
        assertFalse(OnDeviceAi.isInitialized)
        assertFailsWith<IllegalArgumentException> { OnDeviceAi.initialize(first, maxOutputTokens = 0) }
        assertFalse(OnDeviceAi.isInitialized)
        assertFailsWith<IllegalArgumentException> {
            OnDeviceAi.initialize {
                provider(first)
                maxOutputTokens = -1
            }
        }
        assertFalse(OnDeviceAi.isInitialized)
        val failure = FacadeTestFailure()
        assertSame(failure, assertFailsWith<FacadeTestFailure> { OnDeviceAi.initialize { throw failure } })
        assertFalse(OnDeviceAi.isInitialized)
        OnDeviceAi.initialize(first)
        assertTrue(OnDeviceAi.isInitialized)
        assertUntouched(first)
        assertUntouched(duplicate)
    }

    @Test
    fun reinitializationIsRejectedUntilShutdownAndPreservesTheFirstRegistration() =
        runTest {
            val first = FacadeProvider("first", output = "First")
            val replacement = FacadeProvider("replacement", output = "Replacement")
            OnDeviceAi.initialize(first)
            assertFailsWith<IllegalStateException> { OnDeviceAi.initialize(replacement) }
            assertFailsWith<IllegalStateException> { OnDeviceAi.initialize { provider(replacement) } }
            assertUntouched(first)
            assertUntouched(replacement)
            assertEquals("First", success(OnDeviceAi.generate("Hello")).text)
            assertUntouched(replacement)
            OnDeviceAi.shutdown()
            OnDeviceAi.initialize(replacement)
            assertEquals("Replacement", success(OnDeviceAi.generate("Hello")).text)
        }

    @Test
    fun convenienceDefaultsAndPerCallOutputLimitsApplyToBothRequestForms() =
        runTest {
            val provider = FacadeProvider("local")
            OnDeviceAi.initialize(provider, maxOutputTokens = 17)
            success(OnDeviceAi.generate("Default"))
            success(OnDeviceAi.generate("Override", maxOutputTokens = 23))
            success(OnDeviceAi.generate(GenerationRequest("Explicit request", maxOutputTokens = 11)))
            assertIs<InferenceEvent.Completed>(OnDeviceAi.stream("Stream default").toList().last())
            assertIs<InferenceEvent.Completed>(OnDeviceAi.stream("Stream override", maxOutputTokens = 29).toList().last())
            assertIs<InferenceEvent.Completed>(OnDeviceAi.stream(GenerationRequest("Stream request", maxOutputTokens = 13)).toList().last())
            assertEquals(listOf(17, 23, 11, 17, 29, 13), provider.generated.map { it.maxOutputTokens })
        }

    @Test
    fun defaultPolicyNeverProbesRemoteProvidersForGenerateOrStream() =
        runTest {
            val remote = FacadeProvider("gemini", ExecutionLocation.REMOTE)
            OnDeviceAi.initialize(remote)
            assertIs<InferenceFailure.NoEligibleProvider>(assertIs<InferenceResult.Failure>(OnDeviceAi.generate("Private")).error)
            assertIs<InferenceEvent.Failed>(OnDeviceAi.stream(GenerationRequest("Private")).toList().single())
            assertUntouched(remote)
        }

    @Test
    fun configuredPolicyAndExplicitOverridesApplyToBothGenerateOverloads() =
        runTest {
            val remote = FacadeProvider("gemini", ExecutionLocation.REMOTE)
            OnDeviceAi.initialize(remote, policy = preferLocal(setOf(remote.descriptor.id)))
            success(OnDeviceAi.generate("Authorized"))
            success(OnDeviceAi.generate(GenerationRequest("Authorized request")))
            assertEquals(2, remote.generated.size)
            assertIs<InferenceResult.Failure>(OnDeviceAi.generate("Private", policy = localOnly()))
            assertIs<InferenceResult.Failure>(OnDeviceAi.generate(GenerationRequest("Private request"), policy = localOnly()))
            assertEquals(2, remote.statusCalls)
            assertEquals(2, remote.counted.size)
            assertEquals(2, remote.generated.size)
        }

    @Test
    fun dslPolicyDefaultsAndExplicitOverridesApplyToBothStreamOverloads() =
        runTest {
            val remote = FacadeProvider("gemini", ExecutionLocation.REMOTE)
            OnDeviceAi.initialize {
                provider(remote)
                maxOutputTokens = 19
                policy = preferLocal(setOf(remote.descriptor.id))
            }
            assertIs<InferenceEvent.Completed>(OnDeviceAi.stream("Authorized").toList().last())
            assertIs<InferenceEvent.Completed>(OnDeviceAi.stream(GenerationRequest("Authorized request", 7)).toList().last())
            assertEquals(listOf(19, 7), remote.generated.map { it.maxOutputTokens })
            assertIs<InferenceEvent.Failed>(OnDeviceAi.stream("Private", policy = localOnly()).toList().single())
            assertIs<InferenceEvent.Failed>(OnDeviceAi.stream(GenerationRequest("Private request"), policy = localOnly()).toList().single())
            assertEquals(2, remote.statusCalls)
        }

    @Test
    fun retainedDslCannotAddProvidersToPublishedRegistration() =
        runTest {
            val unavailable = FacadeProvider("unavailable", available = false)
            val addedLater = FacadeProvider("added-later")
            lateinit var configuration: OnDeviceAiConfig
            OnDeviceAi.initialize {
                configuration = this
                provider(unavailable)
            }
            configuration.provider(addedLater)
            assertIs<InferenceResult.Failure>(OnDeviceAi.generate("Hello"))
            assertEquals(1, unavailable.statusCalls)
            assertUntouched(addedLater)
        }

    @Test
    fun retainedDslCannotChangePublishedPolicyOrDefaultOutputLimit() =
        runTest {
            val local = FacadeProvider("local")
            val remote = FacadeProvider("gemini", ExecutionLocation.REMOTE)
            lateinit var configuration: OnDeviceAiConfig
            OnDeviceAi.initialize {
                configuration = this
                provider(local)
                provider(remote)
                maxOutputTokens = 19
            }
            configuration.maxOutputTokens = 3
            configuration.policy = preferLocal(setOf(remote.descriptor.id))
            success(OnDeviceAi.generate("Local"))
            assertEquals(19, local.generated.single().maxOutputTokens)
            local.available = false
            assertIs<InferenceResult.Failure>(OnDeviceAi.generate("Private"))
            assertUntouched(remote)
        }

    @Test
    fun dslPolicyCopiesTheCallersMutableRemoteAllowlist() =
        runTest {
            val remote = FacadeProvider("gemini", ExecutionLocation.REMOTE)
            val allowed = mutableSetOf(remote.descriptor.id)
            OnDeviceAi.initialize {
                provider(remote)
                policy = preferLocal(allowed)
            }
            allowed.clear()
            assertEquals("Hello", success(OnDeviceAi.generate("Authorized")).text)
        }

    @Test
    fun streamsAreColdAndEachCollectionStartsANewExecution() =
        runTest {
            val provider = FacadeProvider("local")
            OnDeviceAi.initialize(provider)
            val stream = OnDeviceAi.stream("Hello")
            assertUntouched(provider)
            val first = assertIs<InferenceEvent.Completed>(stream.toList().last()).response
            val second = assertIs<InferenceEvent.Completed>(stream.toList().last()).response
            assertTrue(first.attempt.requestId != second.attempt.requestId)
            assertEquals(2, provider.statusCalls)
            assertEquals(2, provider.counted.size)
            assertEquals(2, provider.generated.size)
        }

    @Test
    fun aCapturedStreamCannotRunAfterShutdownOrSwitchToANewerRegistration() =
        runTest {
            val first = FacadeProvider("first")
            val replacement = FacadeProvider("replacement")
            OnDeviceAi.initialize(first)
            val oldStream = OnDeviceAi.stream("Original destination")
            OnDeviceAi.shutdown()
            assertFailsWith<IllegalStateException> { oldStream.toList() }
            OnDeviceAi.initialize(replacement)
            assertFailsWith<IllegalStateException> { oldStream.toList() }
            assertUntouched(first)
            assertUntouched(replacement)
            assertIs<InferenceEvent.Completed>(OnDeviceAi.stream("New destination").toList().last())
            assertEquals(1, replacement.generated.size)
        }

    @Test
    fun shutdownRejectsActiveWorkUntilCancellationAndProviderDrainFinish() =
        runTest {
            val provider = FacadeProvider("local")
            val drainStarted = CompletableDeferred<Unit>()
            val releaseDrain = CompletableDeferred<Unit>()
            var drained = false
            provider.streamAction = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("Partial"))
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            drainStarted.complete(Unit)
                            releaseDrain.await()
                            drained = true
                        }
                    }
                }
            }
            OnDeviceAi.initialize(provider)
            val collecting = launch { OnDeviceAi.stream("Hello").collect() }
            try {
                runCurrent()
                assertEquals(1, provider.generated.size)
                assertFailsWith<IllegalStateException> { OnDeviceAi.shutdown() }
                assertTrue(OnDeviceAi.isInitialized)
                collecting.cancel()
                runCurrent()
                assertTrue(drainStarted.isCompleted)
                assertFalse(drained)
                assertFailsWith<IllegalStateException> { OnDeviceAi.shutdown() }
                releaseDrain.complete(Unit)
                collecting.join()
                assertTrue(drained)
                OnDeviceAi.shutdown()
                assertFalse(OnDeviceAi.isInitialized)
            } finally {
                releaseDrain.complete(Unit)
                collecting.cancelAndJoin()
            }
        }

    @Test
    fun visibleOutputFailureNeverFallsBackThroughTheGlobalFacade() =
        runTest {
            val first = FacadeProvider("first")
            val fallback = FacadeProvider("fallback")
            first.streamAction = {
                flow {
                    emit(ProviderEvent.TextDelta("Partial"))
                    emit(ProviderEvent.Failed(ProviderFailure(first.descriptor.id, FailureReason.NETWORK)))
                }
            }
            OnDeviceAi.initialize {
                provider(first)
                provider(fallback)
            }
            val events = OnDeviceAi.stream("Hello").toList()
            assertEquals("Partial", events.filterIsInstance<InferenceEvent.TextUpdated>().single().text)
            val failed = assertIs<InferenceEvent.Failed>(events.last())
            assertEquals(FailureReason.NETWORK, assertIs<InferenceFailure.Provider>(failed.error).failure.reason)
            assertUntouched(fallback)
        }

    @Test
    fun unexpectedProviderErrorsPropagateAndReleaseTheGlobalLease() =
        runTest {
            val first = FacadeProvider("first")
            val fallback = FacadeProvider("fallback")
            val failure = FacadeTestFailure()
            first.streamAction = { flow { throw failure } }
            OnDeviceAi.initialize {
                provider(first)
                provider(fallback)
            }
            assertSame(failure, assertFailsWith<FacadeTestFailure> { OnDeviceAi.generate("Hello") })
            assertUntouched(fallback)
            OnDeviceAi.shutdown()
            assertFalse(OnDeviceAi.isInitialized)
        }

    @Test
    fun downstreamCollectorErrorsPropagateWithoutFallbackAndReleaseTheGlobalLease() =
        runTest {
            val first = FacadeProvider("first")
            val fallback = FacadeProvider("fallback")
            val failure = FacadeTestFailure()
            OnDeviceAi.initialize {
                provider(first)
                provider(fallback)
            }
            assertSame(
                failure,
                assertFailsWith<FacadeTestFailure> {
                    OnDeviceAi.stream("Hello").collect { if (it is InferenceEvent.TextUpdated) throw failure }
                },
            )
            assertUntouched(fallback)
            OnDeviceAi.shutdown()
            assertFalse(OnDeviceAi.isInitialized)
        }

    @Test
    fun simultaneousInitializationHasExactlyOneWinnerWithoutProviderProbes() =
        runTest {
            val providers = List(16) { FacadeProvider("candidate-$it") }
            val outcomes =
                coroutineScope {
                    providers
                        .map { candidate ->
                            async(Dispatchers.Default) {
                                try {
                                    OnDeviceAi.initialize(candidate)
                                    true
                                } catch (_: IllegalStateException) {
                                    false
                                }
                            }
                        }.awaitAll()
                }
            assertEquals(1, outcomes.count { it })
            assertTrue(OnDeviceAi.isInitialized)
            providers.forEach(::assertUntouched)
        }

    @Test
    fun explicitlyCreatedHybridClientsRemainIndependentOfGlobalShutdown() =
        runTest {
            val explicit = FacadeProvider("explicit", output = "Explicit")
            val global = FacadeProvider("global")
            val client = HybridAi(listOf(explicit))
            OnDeviceAi.initialize(global)
            OnDeviceAi.shutdown()
            assertEquals("Explicit", success(client.generate("Hello")).text)
            assertFalse(OnDeviceAi.isInitialized)
            assertUntouched(global)
            assertEquals(1, explicit.generated.size)
        }

    private fun success(result: InferenceResult<TextResponse>): TextResponse = assertIs<InferenceResult.Success<TextResponse>>(result).value

    private fun assertUntouched(provider: FacadeProvider) {
        assertEquals(0, provider.statusCalls)
        assertTrue(provider.counted.isEmpty())
        assertTrue(provider.generated.isEmpty())
    }
}

private class FacadeTestFailure : RuntimeException()

private class FacadeProvider(
    id: String,
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
    private val output: String = "Hello",
    var available: Boolean = true,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId(id), location)
    var statusCalls = 0
    val counted = mutableListOf<GenerationRequest>()
    val generated = mutableListOf<GenerationRequest>()
    var streamAction: (GenerationRequest) -> Flow<ProviderEvent> = {
        flow {
            emit(ProviderEvent.TextDelta(output))
            emit(ProviderEvent.Completed())
        }
    }

    override suspend fun status(): ProviderStatus {
        statusCalls++
        return ProviderStatus(
            if (available) ProviderAvailability.Available else ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY),
            ProviderCapabilities(4096, 512),
        )
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        counted += request
        return TokenCount(3)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
        generated += request
        return streamAction(request)
    }
}
