package dev.ondevice.ai.sample

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.core.TokenUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Controller ownership checks use gated fixtures; they make no native-inference claim. */
@OptIn(ExperimentalCoroutinesApi::class)
class QwenChatControllerTest {
    @Test
    fun foregroundSendWaitsForBackgroundDrainAndUnloadThenKeepsStopAvailable() =
        runTest {
            val firstDrain = CompletableDeferred<Unit>()
            val unload = CompletableDeferred<Unit>()
            val reload = CompletableDeferred<Unit>()
            val nextDrain = CompletableDeferred<Unit>()
            var loads = 0
            var unloads = 0
            var streams = 0
            val controller =
                QwenChatController(
                    scope = this,
                    loadModel = {
                        loads++
                        if (loads == 2) reload.await()
                    },
                    unloadModel = {
                        unloads++
                        if (unloads == 1) unload.await()
                    },
                    stream = { _, _ ->
                        flow {
                            val call = ++streams
                            try {
                                emit(InferenceEvent.TextUpdated(ATTEMPT, "Provisional response $call"))
                                awaitCancellation()
                            } finally {
                                withContext(NonCancellable) {
                                    if (call == 1) firstDrain.await() else nextDrain.await()
                                }
                            }
                        }
                    },
                )
            try {
                controller.onForeground()
                runCurrent()
                assertEquals(1, loads)
                assertTrue(controller.state.value.modelReady)
                controller.selectOutputLimit(128)
                controller.updatePrompt("First request")
                controller.send()
                runCurrent()
                assertEquals(1, streams)

                controller.onBackground()
                runCurrent()
                assertTrue(controller.state.value.busy)
                assertEquals(0, unloads, "Unload must wait until the cancelled stream drains.")
                firstDrain.complete(Unit)
                runCurrent()
                assertEquals(1, unloads)
                assertTrue(controller.state.value.busy, "An old request's finally must not clear a pending unload's busy state.")

                // Return while unload still owns the mutex. These clicks must not queue a stream.
                controller.onForeground()
                runCurrent()
                controller.send()
                controller.load()
                controller.selectOutputLimit(512)
                runCurrent()
                assertTrue(controller.state.value.busy)
                assertEquals(128, controller.state.value.maxOutputTokens)
                assertEquals(1, loads)
                assertEquals(1, streams)

                unload.complete(Unit)
                runCurrent()
                assertEquals(2, loads, "Foreground return should reload after the pending unload finishes.")
                assertTrue(controller.state.value.busy, "The new load must retain its own busy state.")
                assertFalse(controller.state.value.modelReady)
                assertEquals(1, streams, "A click during release must not generate later when the mutex becomes free.")

                reload.complete(Unit)
                runCurrent()
                assertFalse(controller.state.value.busy)
                assertTrue(controller.state.value.modelReady)
                controller.updatePrompt("After foreground return")
                controller.send()
                runCurrent()
                assertEquals(2, streams)
                assertTrue(controller.state.value.busy, "The UI enables Stop from this state during generation.")
                assertEquals("Provisional response 2", controller.state.value.response)
                controller.stop()
                runCurrent()
                assertTrue(controller.state.value.busy)
                controller.send()
                runCurrent()
                assertEquals(2, streams)
                nextDrain.complete(Unit)
                runCurrent()
                assertFalse(controller.state.value.busy)
                assertTrue(
                    controller.state.value.response
                        .isEmpty(),
                )
            } finally {
                firstDrain.complete(Unit)
                unload.complete(Unit)
                reload.complete(Unit)
                nextDrain.complete(Unit)
                controller.onBackground()
                advanceUntilIdle()
            }
        }

    @Test
    fun stopRejectsSendUntilCollectionDrainsThenReusesTheLoadedModel() =
        runTest {
            val drain = CompletableDeferred<Unit>()
            val cleanupStarted = CompletableDeferred<Unit>()
            var loads = 0
            var unloads = 0
            var streams = 0
            val controller =
                QwenChatController(
                    scope = this,
                    loadModel = { loads++ },
                    unloadModel = { unloads++ },
                    stream = { _, _ ->
                        flow {
                            if (++streams == 1) {
                                try {
                                    emit(InferenceEvent.TextUpdated(ATTEMPT, "Partial fixture"))
                                    awaitCancellation()
                                } finally {
                                    cleanupStarted.complete(Unit)
                                    withContext(NonCancellable) { drain.await() }
                                }
                            } else {
                                emit(InferenceEvent.TextUpdated(ATTEMPT, "Complete fixture"))
                                emit(InferenceEvent.Completed(TextResponse("Complete fixture", ATTEMPT)))
                            }
                        }
                    },
                )
            try {
                controller.onForeground()
                runCurrent()
                controller.updatePrompt("First request")
                controller.send()
                runCurrent()
                assertEquals("Partial fixture", controller.state.value.response)
                controller.stop()
                runCurrent()
                assertTrue(cleanupStarted.isCompleted)
                assertTrue(controller.state.value.busy)
                controller.send()
                controller.load()
                runCurrent()
                assertEquals(1, streams)
                assertEquals(1, loads)
                assertEquals(0, unloads)

                drain.complete(Unit)
                advanceUntilIdle()
                assertFalse(controller.state.value.busy)
                assertTrue(controller.state.value.modelReady)
                assertTrue(
                    controller.state.value.response
                        .isEmpty(),
                )
                controller.updatePrompt("Second request")
                controller.send()
                advanceUntilIdle()
                assertEquals(2, streams)
                assertEquals(1, loads, "Stop drains one request without unnecessarily reloading the model.")
                assertEquals(0, unloads)
                assertEquals("Complete fixture", controller.state.value.response)
                assertEquals("Complete", controller.state.value.status)
                assertFalse(controller.state.value.busy)
            } finally {
                drain.complete(Unit)
                controller.onBackground()
                advanceUntilIdle()
            }
        }

    @Test
    fun failedBackgroundCleanupMustBeRetriedBeforeLoadingOrGeneratingAgain() =
        runTest {
            val retryCleanup = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            var loads = 0
            var unloads = 0
            var streams = 0
            val controller =
                QwenChatController(
                    scope = this,
                    loadModel = { events += "load-${++loads}" },
                    unloadModel = {
                        events += "unload-${++unloads}"
                        if (unloads == 1) throw QwenUiFailure("Injected cleanup failure")
                        if (unloads == 2) retryCleanup.await()
                    },
                    stream = { _, _ ->
                        flow {
                            streams++
                            events += "stream"
                            emit(InferenceEvent.Completed(TextResponse("Complete fixture", ATTEMPT)))
                        }
                    },
                )
            try {
                controller.onForeground()
                runCurrent()
                controller.updatePrompt("After cleanup retry")
                controller.onBackground()
                advanceUntilIdle()
                assertFalse(controller.state.value.modelReady)
                assertFalse(controller.state.value.busy)
                assertEquals("Cleanup needs attention", controller.state.value.status)

                controller.onForeground()
                runCurrent()
                assertEquals(listOf("load-1", "unload-1", "unload-2"), events)
                assertTrue(controller.state.value.busy)
                assertFalse(controller.state.value.modelReady)
                controller.send()
                controller.load()
                runCurrent()
                assertEquals(1, loads)
                assertEquals(0, streams)
                retryCleanup.complete(Unit)
                advanceUntilIdle()
                assertEquals(listOf("load-1", "unload-1", "unload-2", "load-2"), events)
                assertTrue(controller.state.value.modelReady)
                assertFalse(controller.state.value.busy)
                controller.send()
                advanceUntilIdle()
                assertEquals(1, streams)
                assertEquals("Complete fixture", controller.state.value.response)
            } finally {
                retryCleanup.complete(Unit)
                controller.onBackground()
                advanceUntilIdle()
            }
        }

    @Test
    fun requestCapturesChosenLimitAndRejectsChangesWhileBusyOrInBackground() =
        runTest {
            val requested = mutableListOf<Pair<String, Int>>()
            val controller =
                QwenChatController(
                    scope = this,
                    loadModel = {},
                    unloadModel = {},
                    stream = { prompt, limit ->
                        requested += prompt to limit
                        flow {
                            emit(InferenceEvent.TextUpdated(ATTEMPT, "Provisional fixture"))
                            awaitCancellation()
                        }
                    },
                )
            try {
                controller.selectOutputLimit(64)
                assertEquals(256, controller.state.value.maxOutputTokens)
                controller.onForeground()
                advanceUntilIdle()
                controller.selectOutputLimit(1024)
                assertEquals(256, controller.state.value.maxOutputTokens)
                controller.selectOutputLimit(512)
                controller.updatePrompt("A chosen-budget request")
                controller.send()
                controller.selectOutputLimit(64)
                runCurrent()
                assertEquals(listOf("A chosen-budget request" to 512), requested)
                assertEquals(512, controller.state.value.maxOutputTokens)
                assertTrue(controller.state.value.busy)
                controller.stop()
                advanceUntilIdle()
                controller.selectOutputLimit(64)
                assertEquals(64, controller.state.value.maxOutputTokens)
                controller.onBackground()
                advanceUntilIdle()
                controller.selectOutputLimit(128)
                assertEquals(64, controller.state.value.maxOutputTokens)
            } finally {
                controller.onBackground()
                advanceUntilIdle()
            }
        }

    @Test
    fun completionNoticeKeepsTheRequestsLimitWithoutInferringTruncation() =
        runTest {
            val responses =
                listOf(
                    TextResponse("A.", ATTEMPT, TokenUsage(outputTokens = 1)) to 128,
                    TextResponse("A fixture without final punctuation", ATTEMPT) to 512,
                )
            for ((response, limit) in responses) {
                val controller =
                    QwenChatController(
                        scope = this,
                        loadModel = {},
                        unloadModel = {},
                        stream = { _, requestedLimit ->
                            assertEquals(limit, requestedLimit)
                            flow { emit(InferenceEvent.Completed(response)) }
                        },
                    )
                try {
                    controller.onForeground()
                    advanceUntilIdle()
                    controller.selectOutputLimit(limit)
                    controller.updatePrompt("Complete a fixture response")
                    controller.send()
                    advanceUntilIdle()
                    val expectedNotice = "Reply limit: $limit tokens. The reply may end at this limit."
                    assertEquals("Complete", controller.state.value.status)
                    assertEquals(response.text, controller.state.value.response)
                    assertEquals(expectedNotice, controller.state.value.notice)
                    assertFalse(controller.state.value.busy)
                    controller.selectOutputLimit(64)
                    assertEquals(64, controller.state.value.maxOutputTokens)
                    assertEquals(expectedNotice, controller.state.value.notice)
                    assertEquals(response.text, controller.state.value.response)
                } finally {
                    controller.onBackground()
                    advanceUntilIdle()
                }
            }
        }

    private companion object {
        val ATTEMPT =
            InferenceAttempt(
                "qwen-controller-fixture",
                1,
                ProviderDescriptor(ProviderId("qwen-controller-fixture"), ExecutionLocation.ON_DEVICE),
            )
    }
}
