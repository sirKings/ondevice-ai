package dev.ondevice.ai.experiment.vision

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VisionConversationTest {
    @Test
    fun stopWinningBeforeCancellationPreventsConcurrentFinalResponseCommit() =
        runTest {
            val engine = FakeEngine()
            val controller = VisionConversation(this, UnconfinedTestDispatcher(testScheduler), VisionEngineFactory { _, _ -> engine })
            controller.load("/private/model.litertlm")
            runCurrent()
            controller.selectImage("/private/image.jpg")
            runCurrent()
            controller.send("describe")
            runCurrent()
            val native = engine.sessions.single()
            var injected = false
            val observedTurns = mutableListOf<List<VisionTurn>>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                controller.state.collect {
                    observedTurns += it.turns
                    if (!injected && it.phase == VisionPhase.STOPPING) {
                        injected = true
                        // Complete on the Stop publication, before Job.cancel executes.
                        // The unconfined worker runs the final commit in this window.
                        native.complete("Must not be committed")
                    }
                }
            }
            controller.stop()
            runCurrent()
            assertTrue(injected)
            assertTrue(observedTurns.all { it.isEmpty() })
            assertTrue(
                controller.state.value.turns
                    .isEmpty(),
            )
            assertEquals("", controller.state.value.preview)
            assertEquals(VisionPhase.READY, controller.state.value.phase)
            assertTrue(native.closed)
            controller.close()
            runCurrent()
        }

    @Test
    fun stopPhaseSuppressesCallbackBeforeJobCancellationIsDispatched() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.listener.delta("preview")
            var injected = false
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                setup.controller.state.collect {
                    if (!injected && it.phase == VisionPhase.STOPPING) {
                        injected = true
                        // Executes synchronously from stop's StateFlow publication, before
                        // stop has reached Job.cancel(). This models a racing native callback.
                        native.listener.delta("late callback")
                    }
                }
            }
            setup.controller.stop()
            assertTrue(injected)
            assertEquals("", setup.controller.state.value.preview)
            runCurrent()
            native.listener.error()
            runCurrent()
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun imageAndTwoFollowUpsUseOneConversationAndOnlyCompletedTurnsCommit() =
        runTest {
            val setup = ready()
            val controller = setup.controller
            controller.send("Describe the picture")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.listener.delta("A red ")
            native.listener.delta("bowl.")
            assertEquals("A red bowl.", controller.state.value.preview)
            assertTrue(
                controller.state.value.turns
                    .isEmpty(),
            )
            native.listener.done()
            runCurrent()
            assertEquals(listOf(VisionTurn("Describe the picture", "A red bowl.")), controller.state.value.turns)

            controller.send("What colour is it?")
            runCurrent()
            native.complete("Red.")
            runCurrent()
            controller.send("What is beside it?")
            runCurrent()
            native.complete("A spoon.")
            runCurrent()

            assertEquals(listOf("/private/image.jpg", null, null), native.messages.map { it.second })
            assertEquals(1, setup.engine.sessions.size)
            assertEquals(3, controller.state.value.turns.size)
            assertFalse(controller.state.value.canSend)
            assertNull(controller.send("A fourth question"))
            assertEquals(3, native.messages.size)
            controller.close()
            runCurrent()
        }

    @Test
    fun stopSuppressesLateTextAndWaitsForNativeAcknowledgmentBeforeResetOrReuse() =
        runTest {
            val setup = ready()
            setup.controller.send("Describe")
            runCurrent()
            val first = setup.engine.sessions.single()
            first.listener.delta("preview")
            setup.controller.stop()
            runCurrent()

            assertEquals(VisionPhase.STOPPING, setup.controller.state.value.phase)
            assertTrue(first.cancelled)
            assertFalse(first.closed)
            assertNull(setup.controller.send("hidden work"))
            assertNull(setup.controller.selectImage("/private/other.jpg"))
            first.listener.delta("late private output")
            assertEquals("", setup.controller.state.value.preview)
            first.listener.error()
            runCurrent()

            assertTrue(first.closed)
            assertEquals(VisionPhase.READY, setup.controller.state.value.phase)
            assertTrue(
                setup.controller.state.value.turns
                    .isEmpty(),
            )
            assertEquals("/private/image.jpg", setup.controller.state.value.imagePath)
            setup.controller.send("Start again")
            runCurrent()
            val second = setup.engine.sessions.last()
            assertEquals(2, setup.engine.sessions.size)
            assertEquals("/private/image.jpg", second.messages.single().second)
            second.complete("New answer")
            runCurrent()
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun stopBeforeWorkerStartsDoesNotStrandBusyStateOrSubmitNativeWork() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            setup.controller.stop()
            runCurrent()
            assertTrue(setup.engine.sessions.isEmpty())
            assertEquals(VisionPhase.READY, setup.controller.state.value.phase)
            assertFalse(setup.controller.state.value.busy)
            assertTrue(setup.controller.state.value.canSend)
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun throwingCancellationStillRetainsSessionAndImageUntilTerminalAcknowledgment() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.failCancel = true
            setup.controller.stop()
            runCurrent()
            assertEquals(VisionPhase.STOPPING, setup.controller.state.value.phase)
            assertFalse(native.closed)
            assertEquals("/private/image.jpg", setup.controller.state.value.imagePath)
            assertNull(setup.controller.reset())
            native.listener.error()
            runCurrent()
            assertTrue(native.closed)
            assertEquals(VisionPhase.READY, setup.controller.state.value.phase)
            assertFalse(
                setup.controller.state.value.notice
                    .contains("PRIVATE"),
            )
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun synchronousStartRejectionClosesWithoutWaitingForUnregisteredCallbacks() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.complete("answer")
            runCurrent()
            native.failSend = true
            setup.controller.send("follow-up")
            runCurrent()
            assertTrue(native.closed)
            assertFalse(native.cancelled)
            assertEquals(1, native.messages.size)
            assertEquals(VisionPhase.READY, setup.controller.state.value.phase)
            assertTrue(
                setup.controller.state.value.turns
                    .isEmpty(),
            )
            assertFalse(
                setup.controller.state.value.notice
                    .contains("PRIVATE"),
            )
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun nativeFailureClearsEarlierHistoryAndDoesNotExposeDiagnosticText() =
        runTest {
            val setup = ready()
            setup.controller.send("first")
            runCurrent()
            val first = setup.engine.sessions.single()
            first.complete("answer")
            runCurrent()
            setup.controller.send("follow-up")
            runCurrent()
            first.listener.delta("partial")
            first.listener.error()
            runCurrent()

            assertTrue(first.closed)
            assertTrue(
                setup.controller.state.value.turns
                    .isEmpty(),
            )
            assertEquals("", setup.controller.state.value.preview)
            assertTrue(setup.controller.state.value.canSend)
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun outputOverflowCancelsAndDrainsWithoutRetainingUnboundedPreview() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.listener.delta("x".repeat(VisionConversation.MAX_RESPONSE_CHARACTERS))
            assertEquals(VisionConversation.MAX_RESPONSE_CHARACTERS, setup.controller.state.value.preview.length)
            native.listener.delta("overflow")
            runCurrent()
            assertTrue(native.cancelled)
            assertFalse(native.closed)
            native.listener.delta("ignored")
            assertEquals(VisionConversation.MAX_RESPONSE_CHARACTERS, setup.controller.state.value.preview.length)
            native.listener.done()
            runCurrent()

            assertTrue(native.closed)
            assertEquals("", setup.controller.state.value.preview)
            assertTrue(
                setup.controller.state.value.turns
                    .isEmpty(),
            )
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun invalidNonTextResponseCancelsAndDiscardsNativeHistory() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.listener.invalidContent()
            runCurrent()
            assertTrue(native.cancelled)
            native.listener.done()
            runCurrent()
            assertTrue(native.closed)
            assertTrue(
                setup.controller.state.value.turns
                    .isEmpty(),
            )
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun closeWaitsForActiveRequestAndDeletesSessionBeforeEngine() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            val closing = setup.controller.close()
            runCurrent()
            assertFalse(closing.isCompleted)
            assertFalse(native.closed)
            assertFalse(setup.engine.closed)
            assertEquals("/private/image.jpg", setup.controller.state.value.imagePath)
            assertEquals(closing, setup.controller.close())

            native.listener.done()
            runCurrent()
            assertTrue(closing.isCompleted)
            assertTrue(native.closed)
            assertTrue(setup.engine.closed)
            assertEquals(listOf("session", "engine"), setup.engine.closeOrder)
            assertEquals(VisionPhase.CLOSED, setup.controller.state.value.phase)
            assertNull(setup.controller.state.value.imagePath)
            assertNull(setup.controller.load("/private/model.litertlm"))
        }

    @Test
    fun failedSessionCleanupQuarantinesHandlesUntilCloseRetrySucceeds() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.complete("answer")
            runCurrent()
            native.failClose = true
            setup.controller.reset()
            runCurrent()
            assertEquals(VisionPhase.CLEANUP_REQUIRED, setup.controller.state.value.phase)
            assertFalse(native.closed)
            assertNull(setup.controller.send("new"))
            assertNull(setup.controller.selectImage("/private/replacement.jpg"))
            assertNull(setup.controller.load("/private/another.litertlm"))
            assertNull(setup.controller.reset())
            setup.controller.close()
            runCurrent()
            assertFalse(setup.engine.closed)
            assertEquals(VisionPhase.CLEANUP_REQUIRED, setup.controller.state.value.phase)

            native.failClose = false
            setup.controller.close()
            runCurrent()
            assertTrue(native.closed)
            assertTrue(setup.engine.closed)
            assertEquals(VisionPhase.CLOSED, setup.controller.state.value.phase)
        }

    @Test
    fun failedEngineCleanupCannotBecomeReadyThroughReset() =
        runTest {
            val setup = ready()
            setup.engine.failClose = true
            setup.controller.load("/private/replacement.litertlm")
            runCurrent()
            assertEquals(VisionPhase.CLEANUP_REQUIRED, setup.controller.state.value.phase)
            assertNull(setup.controller.reset())
            assertFalse(setup.controller.state.value.canSend)
            setup.engine.failClose = false
            setup.controller.close()
            runCurrent()
            assertTrue(setup.engine.closed)
        }

    @Test
    fun modelInitializationFailureReleasesEngineAndCanRetry() =
        runTest {
            val engine = FakeEngine().apply { failInitialize = true }
            val controller = VisionConversation(this, StandardTestDispatcher(testScheduler), VisionEngineFactory { _, _ -> engine })
            controller.load("/private/model.litertlm")
            runCurrent()
            assertTrue(engine.closed)
            assertEquals(VisionPhase.EMPTY, controller.state.value.phase)
            assertFalse(
                controller.state.value.notice
                    .contains("PRIVATE"),
            )
            engine.failInitialize = false
            controller.load("/private/model.litertlm")
            runCurrent()
            assertTrue(controller.state.value.modelLoaded)
            controller.close()
            runCurrent()
        }

    @Test
    fun replacingImageClosesNativeVisualContextBeforeChangingItsReference() =
        runTest {
            val setup = ready()
            setup.controller.send("describe")
            runCurrent()
            val native = setup.engine.sessions.single()
            native.complete("answer")
            runCurrent()
            setup.controller.selectImage("/private/new.jpg")
            runCurrent()
            assertTrue(native.closed)
            assertEquals("/private/new.jpg", setup.controller.state.value.imagePath)
            assertTrue(
                setup.controller.state.value.turns
                    .isEmpty(),
            )
            setup.controller.send("new picture")
            runCurrent()
            val next = setup.engine.sessions.last()
            assertEquals("/private/new.jpg", next.messages.single().second)
            next.complete("new")
            runCurrent()
            setup.controller.close()
            runCurrent()
        }

    @Test
    fun invalidQuestionAndOverlappingActionsNeverReachNative() =
        runTest {
            val setup = ready()
            assertNull(setup.controller.send(" "))
            assertNull(setup.controller.send("x".repeat(VisionConversation.MAX_QUESTION_CHARACTERS + 1)))
            assertTrue(setup.engine.sessions.isEmpty())
            assertNotNull(setup.controller.send("question"))
            assertNull(setup.controller.send("second tap"))
            assertNull(setup.controller.reset())
            runCurrent()
            val native = setup.engine.sessions.single()
            native.complete("answer")
            native.listener.delta("after done")
            runCurrent()
            assertEquals(
                "answer",
                setup.controller.state.value.turns
                    .single()
                    .answer,
            )
            setup.controller.close()
            runCurrent()
        }

    private fun TestScope.ready(): Setup {
        val engine = FakeEngine()
        val controller = VisionConversation(this, StandardTestDispatcher(testScheduler), VisionEngineFactory { _, _ -> engine })
        controller.load("/private/model.litertlm", "/private/cache")
        runCurrent()
        controller.selectImage("/private/image.jpg")
        runCurrent()
        assertTrue(controller.state.value.canSend)
        return Setup(controller, engine)
    }

    private data class Setup(
        val controller: VisionConversation,
        val engine: FakeEngine,
    )

    private class FakeEngine : VisionEngine {
        val sessions = mutableListOf<FakeConversation>()
        val closeOrder = mutableListOf<String>()
        var failInitialize = false
        var failClose = false
        var closed = false

        override fun initialize() {
            check(!failInitialize) { "PRIVATE model diagnostic" }
            closed = false
        }

        override fun conversation(): VisionNativeConversation = FakeConversation(closeOrder).also { sessions += it }

        override fun close() {
            check(!failClose) { "PRIVATE engine cleanup diagnostic" }
            closed = true
            closeOrder += "engine"
        }
    }

    private class FakeConversation(
        private val closeOrder: MutableList<String>,
    ) : VisionNativeConversation {
        val messages = mutableListOf<Pair<String, String?>>()
        lateinit var listener: VisionListener
        var cancelled = false
        var closed = false
        var failClose = false
        var failCancel = false
        var failSend = false

        override fun send(
            question: String,
            imagePath: String?,
            listener: VisionListener,
        ) {
            check(!failSend) { "PRIVATE start rejection" }
            messages += question to imagePath
            this.listener = listener
        }

        fun complete(answer: String) {
            listener.delta(answer)
            listener.done()
        }

        override fun cancel() {
            cancelled = true
            check(!failCancel) { "PRIVATE cancellation diagnostic" }
        }

        override fun close() {
            check(!failClose) { "PRIVATE session cleanup diagnostic" }
            closed = true
            closeOrder += "session"
        }
    }
}
