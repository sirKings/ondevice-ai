package dev.ondevice.ai.sample.cmp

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
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CmpChatControllerTest {
    @BeforeTest
    fun resetGlobalConfiguration() = OnDeviceAi.shutdown()

    @AfterTest
    fun clearGlobalConfiguration() = OnDeviceAi.shutdown()

    @Test
    fun sharedScriptedProviderCompletesThroughTheRealGlobalApi() =
        runTest {
            OnDeviceAi.initialize(ScriptedDemoProvider(chunkDelayMillis = 10), maxOutputTokens = 128)
            val chat = CmpChatController(this)
            chat.send("A sample prompt")
            assertTrue(chat.state.value.busy)
            advanceUntilIdle()
            assertEquals(SCRIPTED_REPLY, chat.state.value.reply)
            assertEquals("Scripted response complete.", chat.state.value.notice)
            assertEquals("", chat.state.value.preview)
            assertFalse(chat.state.value.busy)
        }

    @Test
    fun stopFixtureWaitsForCancellationAndCanStartAnotherRequest() =
        runTest {
            OnDeviceAi.initialize(
                ScriptedDemoProvider(chunkDelayMillis = 0, waitForCancellationAfterFirstChunk = true),
                maxOutputTokens = 128,
            )
            val chat = CmpChatController(this)
            try {
                repeat(2) {
                    chat.send("A request to stop")
                    runCurrent()
                    assertEquals(SCRIPTED_REPLY.take(8), chat.state.value.preview)
                    assertTrue(chat.state.value.busy)
                    advanceTimeBy(600_000)
                    runCurrent()
                    assertEquals(SCRIPTED_REPLY.take(8), chat.state.value.preview)
                    assertEquals("", chat.state.value.reply)
                    assertTrue(chat.state.value.busy)
                    chat.stop()
                    advanceUntilIdle()
                    assertFalse(chat.state.value.busy)
                    assertEquals("", chat.state.value.preview)
                    assertEquals("", chat.state.value.reply)
                    assertEquals("Stopped. Partial text was discarded.", chat.state.value.notice)
                }
            } finally {
                chat.stop()
                advanceUntilIdle()
            }
        }

    @Test
    fun nativeModeKeepsItsAvailabilityAndCompletionLabelAcrossMessages() =
        runTest {
            OnDeviceAi.initialize(ScriptedDemoProvider(chunkDelayMillis = 10), maxOutputTokens = 128)
            val chat = CmpChatController(this, completionNotice = "On-device response complete.")
            chat.showProviderStatus("Apple model ready.")
            repeat(2) {
                chat.send("A sample prompt")
                assertEquals("Apple model ready.", chat.state.value.providerStatus)
                advanceUntilIdle()
                assertEquals("On-device response complete.", chat.state.value.notice)
                assertEquals("Apple model ready.", chat.state.value.providerStatus)
            }
        }

    @Test
    fun cancellationRetainsOwnershipUntilProviderCleanupFinishes() =
        runTest {
            val drain = CompletableDeferred<Unit>()
            val provider =
                FixtureProvider {
                    try {
                        emit(ProviderEvent.TextDelta("Partial response"))
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { drain.await() }
                    }
                }
            OnDeviceAi.initialize(provider)
            val chat = CmpChatController(this)
            try {
                chat.send("First request")
                runCurrent()
                assertEquals("Partial response", chat.state.value.preview)
                chat.stop()
                runCurrent()
                assertTrue(chat.state.value.busy)
                // A new screen reuses this application-owned controller while cleanup drains.
                chat.send("Second screen must wait")
                assertEquals(1, provider.streams)
            } finally {
                drain.complete(Unit)
                chat.stop()
                advanceUntilIdle()
            }
            assertFalse(chat.state.value.busy)
            assertEquals("", chat.state.value.preview)
            assertEquals("", chat.state.value.reply)
            assertEquals("Stopped. Partial text was discarded.", chat.state.value.notice)
        }

    @Test
    fun blankAndOversizedPromptsNeverProbeTheProvider() =
        runTest {
            val provider = FixtureProvider { error("Must not generate") }
            OnDeviceAi.initialize(provider)
            val chat = CmpChatController(this)
            chat.send(" ")
            chat.send("x".repeat(2_001))
            advanceUntilIdle()
            assertEquals(0, provider.probes)
            assertEquals(0, provider.streams)
            assertFalse(chat.state.value.busy)
            assertEquals("Enter a message of up to 2,000 characters.", chat.state.value.notice)
        }

    @Test
    fun providerFailureDoesNotDisplayPartialOutputOrDiagnostics() =
        runTest {
            OnDeviceAi.initialize(
                FixtureProvider {
                    emit(ProviderEvent.TextDelta("Partial private output"))
                    throw ProviderException(ProviderFailure(ProviderId("cmp-controller-test"), FailureReason.NETWORK))
                },
            )
            val chat = CmpChatController(this)
            chat.send("A prompt")
            advanceUntilIdle()
            assertEquals("The example could not finish. Try again.", chat.state.value.notice)
            assertEquals("", chat.state.value.reply)
            assertEquals("", chat.state.value.preview)
            assertFalse(chat.state.value.busy)
        }

    @Test
    fun unexpectedProviderExceptionUsesAContentFreeNotice() =
        runTest {
            OnDeviceAi.initialize(FixtureProvider { throw IllegalStateException("private diagnostic") })
            val chat = CmpChatController(this)
            chat.send("A prompt")
            advanceUntilIdle()
            assertEquals("The example could not finish. Try again.", chat.state.value.notice)
            assertFalse(
                chat.state.value.notice
                    .orEmpty()
                    .contains("private"),
            )
            assertFalse(chat.state.value.busy)
        }

    @Test
    fun cancellationBeforeTheCoroutineStartsStillClearsBusy() =
        runTest {
            OnDeviceAi.initialize(ScriptedDemoProvider())
            val chat = CmpChatController(this)
            chat.send("Cancel before dispatch")
            chat.stop()
            advanceUntilIdle()
            assertFalse(chat.state.value.busy)
            assertEquals("Stopped. Partial text was discarded.", chat.state.value.notice)
        }

    @Test
    fun cancelledOwnerCannotLeaveTheScreenPermanentlyBusy() =
        runTest {
            OnDeviceAi.initialize(ScriptedDemoProvider())
            val owner = CoroutineScope(coroutineContext + SupervisorJob())
            owner.cancel()
            val chat = CmpChatController(owner)
            chat.send("No active owner")
            advanceUntilIdle()
            assertFalse(chat.state.value.busy)
            assertEquals("", chat.state.value.reply)
        }

    private class FixtureProvider(
        private val behavior: suspend FlowCollector<ProviderEvent>.() -> Unit,
    ) : InferenceProvider {
        override val descriptor = ProviderDescriptor(ProviderId("cmp-controller-test"), ExecutionLocation.ON_DEVICE)
        var streams = 0
        var probes = 0

        override suspend fun status(): ProviderStatus {
            probes++
            return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(8_192, 512))
        }

        override suspend fun countTokens(request: GenerationRequest) = TokenCount(10, TokenAccuracy.ESTIMATED)

        override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
            flow {
                streams++
                behavior()
            }
    }
}
