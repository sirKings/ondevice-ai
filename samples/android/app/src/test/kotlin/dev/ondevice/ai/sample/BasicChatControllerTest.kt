package dev.ondevice.ai.sample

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
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.routing.preferLocal
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BasicChatControllerTest {
    @Before
    fun startWithNoGlobalConfiguration() = OnDeviceAi.shutdown()

    @After
    fun releaseGlobalConfiguration() = OnDeviceAi.shutdown()

    @Test
    fun missingFirebaseConfigurationStopsBeforeAccessingTheGlobalSdk() =
        runTest {
            val controller = BasicChatController(this, isScripted = false, isConfigured = false)
            controller.send("A test prompt")
            advanceUntilIdle()
            assertEquals(BASIC_SETUP_NOTICE, controller.state.value.notice)
            assertFalse(controller.state.value.busy)
            assertTrue(
                controller.state.value.reply
                    .isEmpty(),
            )
            assertFalse(OnDeviceAi.isInitialized)
        }

    @Test
    fun validCloudCompletionHasNoScriptedOrLocalClaims() =
        runTest {
            initialize(
                BasicProvider {
                    emit(ProviderEvent.TextDelta("A complete test response."))
                    emit(ProviderEvent.Completed())
                },
            )
            val controller = BasicChatController(this, isScripted = false)
            controller.send("A test prompt")
            advanceUntilIdle()
            assertEquals("A complete test response.", controller.state.value.reply)
            assertEquals("Gemini response complete.", controller.state.value.notice)
            assertFalse(controller.state.value.busy)
            assertTrue(
                controller.state.value.preview
                    .isEmpty(),
            )
        }

    @Test
    fun promptBoundsAreCheckedBeforeStartingAnyProviderOperation() =
        runTest {
            val provider = BasicProvider { error("No content request is allowed") }
            initialize(provider)
            val controller = BasicChatController(this, isScripted = false)
            controller.send(" ")
            controller.send("x".repeat(2_001))
            advanceUntilIdle()
            assertEquals(0, provider.probes)
            assertEquals(0, provider.streams)
            assertEquals("Enter a message of up to 2,000 characters.", controller.state.value.notice)
            assertFalse(controller.state.value.busy)
        }

    @Test
    fun stopKeepsBusyUntilTheGlobalStreamDrainsAndRejectsAnotherRequest() =
        runTest {
            val drain = CompletableDeferred<Unit>()
            val provider =
                BasicProvider {
                    try {
                        emit(ProviderEvent.TextDelta("one"))
                        emit(ProviderEvent.TextDelta(" two"))
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { drain.await() }
                    }
                }
            initialize(provider)
            val controller = BasicChatController(this, isScripted = false)
            try {
                controller.send("First request")
                runCurrent()
                assertEquals("one two", controller.state.value.preview)
                controller.stop()
                runCurrent()
                assertTrue(controller.state.value.busy)
                controller.send("Must wait for drain")
                assertEquals(1, provider.streams)
            } finally {
                drain.complete(Unit)
                controller.stop()
                advanceUntilIdle()
            }
            assertFalse(controller.state.value.busy)
            assertTrue(
                controller.state.value.preview
                    .isEmpty(),
            )
            assertTrue(
                controller.state.value.reply
                    .isEmpty(),
            )
            assertEquals("Stopped. Partial text was discarded.", controller.state.value.notice)
        }

    @Test
    fun operationalFailuresUseSafeCategoriesAndNeverExposeProviderDiagnostics() =
        runTest {
            for ((reason, expected) in listOf(
                FailureReason.NETWORK to "Check your connection",
                FailureReason.AUTHENTICATION_FAILED to "Check Firebase configuration and App Check setup",
                FailureReason.RATE_LIMITED to "request limit reached",
                FailureReason.QUOTA_EXHAUSTED to "request limit reached",
            )) {
                initialize(BasicProvider { throw ProviderException(ProviderFailure(BASIC_PROVIDER_ID, reason)) })
                val controller = BasicChatController(this, isScripted = false)
                controller.send("A test prompt")
                advanceUntilIdle()
                assertTrue(
                    controller.state.value.notice
                        .orEmpty()
                        .contains(expected),
                )
                assertTrue(
                    controller.state.value.reply
                        .isEmpty(),
                )
                assertFalse(controller.state.value.busy)
                OnDeviceAi.shutdown()
            }
            initialize(BasicProvider { throw IllegalStateException("private SDK diagnostics and credentials") })
            val controller = BasicChatController(this, isScripted = false)
            controller.send("A test prompt")
            advanceUntilIdle()
            assertFalse(
                controller.state.value.notice
                    .orEmpty()
                    .contains("private"),
            )
            assertTrue(
                controller.state.value.reply
                    .isEmpty(),
            )
            assertFalse(controller.state.value.busy)
        }

    private fun initialize(provider: InferenceProvider) {
        OnDeviceAi.initialize(provider, maxOutputTokens = 128, policy = preferLocal(setOf(BASIC_PROVIDER_ID), maxAttempts = 1))
    }

    private class BasicProvider(
        private val behavior: suspend FlowCollector<ProviderEvent>.() -> Unit,
    ) : InferenceProvider {
        override val descriptor = ProviderDescriptor(BASIC_PROVIDER_ID, ExecutionLocation.REMOTE)
        var probes = 0
        var streams = 0

        override suspend fun status(): ProviderStatus {
            probes++
            return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(8_192, 1_024))
        }

        override suspend fun countTokens(request: GenerationRequest) = TokenCount(10, TokenAccuracy.ESTIMATED)

        override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
            flow {
                streams++
                behavior()
            }
    }

    private companion object {
        val BASIC_PROVIDER_ID = ProviderId("basic-controller-test")
    }
}
