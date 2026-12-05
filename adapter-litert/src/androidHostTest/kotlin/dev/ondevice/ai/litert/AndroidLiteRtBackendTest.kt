@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.litert

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.LiteRtLmJniException
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.ToolCall
import dev.ondevice.ai.core.FailureReason
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidLiteRtBackendTest {
    @Test
    fun loadReturnsBeforeBlockingSdkWorkRuns() =
        runTest {
            val fixture = fixture()
            val callback = Completion()
            fixture.backend.load(model(), callback)
            assertTrue(fixture.calls.isEmpty())
            assertEquals(0, callback.terminals)
            runCurrent()
            assertEquals(listOf("create", "initialize"), fixture.calls)
            assertEquals(1, callback.successes)
        }

    @Test
    fun cancellationBeforeWorkerDispatchStillNotifiesWithoutAllocating() =
        runTest {
            val fixture = fixture()
            val callback = Completion()
            val operation = fixture.backend.load(model(), callback)
            operation.cancel()
            operation.cancel()
            runCurrent()
            assertTrue(fixture.calls.isEmpty())
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
        }

    @Test
    fun cancellationDuringInitializationClosesBeforeTerminal() =
        runTest {
            val fixture = fixture()
            lateinit var operation: LiteRtOperation
            fixture.engine.initializeAction = { operation.cancel() }
            val callback = Completion { fixture.calls += "terminal" }
            operation = fixture.backend.load(model(), callback)
            runCurrent()
            assertEquals(listOf("create", "initialize", "engine.close", "terminal"), fixture.calls)
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
            val retry = Completion()
            fixture.backend.unload(retry)
            runCurrent()
            assertEquals(1, fixture.calls.count { it == "engine.close" })
            assertEquals(1, retry.successes)
        }

    @Test
    fun cancellationAfterTerminalDoesNotDestroyLoadedEngine() =
        runTest {
            val fixture = fixture()
            val callback = Completion()
            val operation = fixture.backend.load(model(), callback)
            runCurrent()
            assertEquals(1, callback.successes)
            operation.cancel()
            runCurrent()
            assertEquals(0, fixture.calls.count { it == "engine.close" })
            fixture.backend.unload(Completion())
            runCurrent()
            assertEquals(1, fixture.calls.count { it == "engine.close" })
        }

    @Test
    fun loadFailuresUseSafeCategoriesAndCleanCreatedEngine() =
        runTest {
            val cases =
                listOf(
                    LiteRtLmJniException("secret/model/path") to FailureReason.INVALID_REQUEST,
                    IOException("private model path") to FailureReason.INVALID_REQUEST,
                    IllegalArgumentException("private native diagnostics") to FailureReason.INVALID_REQUEST,
                    UnsatisfiedLinkError("abi details") to FailureReason.UNAVAILABLE,
                    NoClassDefFoundError("private missing SDK class") to FailureReason.UNAVAILABLE,
                    ClassFormatError("private incompatible SDK class") to FailureReason.UNAVAILABLE,
                    SdkDefect("sensitive detail") to FailureReason.PROTOCOL_VIOLATION,
                )
            for ((error, expected) in cases) {
                val fixture = fixture()
                fixture.engine.initializeAction = { throw error }
                val callback = Completion()
                fixture.backend.load(model(), callback)
                runCurrent()
                assertEquals(listOf(expected), callback.failures)
                assertEquals(1, fixture.calls.count { it == "engine.close" })
            }
        }

    @Test
    fun failedLoadRetainsFailedCleanupUntilConfirmedUnload() =
        runTest {
            val fixture = fixture()
            fixture.engine.initializeAction = { throw IOException("private") }
            fixture.engine.closeFailures = 1
            val load = Completion()
            fixture.backend.load(model(), load)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), load.failures)
            val duplicate = Completion()
            fixture.backend.load(model(), duplicate)
            runCurrent()
            assertEquals(listOf(FailureReason.INVALID_REQUEST), duplicate.failures)
            assertEquals(1, fixture.calls.count { it == "create" })
            val quarantined = Count()
            fixture.backend.countTokens("prompt", quarantined)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), quarantined.failures)
            val unload = Completion()
            fixture.backend.unload(unload)
            runCurrent()
            assertEquals(1, unload.successes)
            assertEquals(2, fixture.calls.count { it == "engine.close" })
        }

    @Test
    fun duplicateLoadCannotReplaceNativeOwner() =
        runTest {
            val fixture = loadedFixture()
            val callback = Completion()
            fixture.backend.load(model(), callback)
            runCurrent()
            assertEquals(listOf(FailureReason.INVALID_REQUEST), callback.failures)
            assertEquals(1, fixture.calls.count { it == "create" })
        }

    @Test
    fun unloadIsIdempotentAndNotifiesAfterActualRelease() =
        runTest {
            val fixture = loadedFixture()
            val callback = Completion { fixture.calls += "terminal" }
            fixture.backend.unload(callback)
            runCurrent()
            fixture.backend.unload(callback)
            runCurrent()
            assertEquals(listOf("create", "initialize", "engine.close", "terminal", "terminal"), fixture.calls)
            assertEquals(2, callback.successes)
        }

    @Test
    fun failedUnloadKeepsEngineForAnotherAttempt() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.closeFailures = 1
            val first = Completion()
            fixture.backend.unload(first)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), first.failures)
            val quarantined = Count()
            fixture.backend.countTokens("prompt", quarantined)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), quarantined.failures)
            val retry = Completion()
            fixture.backend.unload(retry)
            runCurrent()
            assertEquals(1, retry.successes)
            assertEquals(2, fixture.calls.count { it == "engine.close" })
        }

    @Test
    fun cancellationRacingCompletedUnloadReportsActualRelease() =
        runTest {
            val fixture = loadedFixture()
            lateinit var operation: LiteRtOperation
            fixture.engine.closeAction = { operation.cancel() }
            val callback = Completion()
            operation = fixture.backend.unload(callback)
            runCurrent()
            assertEquals(1, callback.successes)
            assertTrue(callback.failures.isEmpty())
        }

    @Test
    fun countUsesRenderedTemplateUtf8AndClosesBeforeReportingEstimate() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.nextConversation.renderAction = { "<user>é🙂$it</user><model>" }
            val callback = Count { fixture.calls += "terminal" }
            fixture.backend.countTokens("prompt", callback)
            runCurrent()
            assertEquals(listOf("<user>é🙂prompt</user><model>".encodeToByteArray().size + 64 to false), callback.counts)
            assertEquals(listOf(256), fixture.engine.conversationCaps)
            assertEquals(listOf(false), fixture.engine.structuredConversations)
            assertEquals(listOf("conversation", "render:prompt", "conversation.close", "terminal"), fixture.calls.takeLast(4))
        }

    @Test
    fun renderingFailureStillClosesBeforeSafeFailure() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.nextConversation.renderAction = { throw LiteRtLmJniException("private prompt") }
            val callback = Count { fixture.calls += "terminal" }
            fixture.backend.countTokens("prompt", callback)
            runCurrent()
            assertEquals(listOf(FailureReason.INVALID_OUTPUT), callback.failures)
            assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
        }

    @Test
    fun cancelledRenderingStillClosesBeforeTerminal() =
        runTest {
            val fixture = loadedFixture()
            lateinit var operation: LiteRtOperation
            fixture.engine.nextConversation.renderAction = {
                operation.cancel()
                it
            }
            val callback = Count { fixture.calls += "terminal" }
            operation = fixture.backend.countTokens("prompt", callback)
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
            assertTrue(callback.counts.isEmpty())
            assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
        }

    @Test
    fun estimatedCountRejectsOverflowInsteadOfWrapping() {
        assertEquals(64, estimateRenderedTokens(0))
        assertEquals(Int.MAX_VALUE, estimateRenderedTokens(Int.MAX_VALUE.toLong() - 64))
        assertFails { estimateRenderedTokens(-1) }
        assertFails { estimateRenderedTokens(Int.MAX_VALUE.toLong() - 63) }
    }

    @Test
    fun streamPreservesOrderedDeltasAndClosesBeforeCompletion() =
        runTest {
            val fixture = loadedFixture()
            val callback = Stream { fixture.calls += "terminal" }
            fixture.backend.stream("prompt", 31, callback)
            runCurrent()
            val conversation = fixture.engine.nextConversation
            conversation.listener!!.onDelta("one")
            conversation.listener!!.onDelta("")
            conversation.listener!!.onDelta(" two")
            conversation.listener!!.onDone()
            assertEquals(0, callback.terminals)
            assertFalse(conversation.closed)
            runCurrent()
            assertEquals(listOf("one", " two"), callback.deltas)
            assertEquals(listOf(-1 to -1), callback.completions)
            assertEquals(listOf(31), fixture.engine.conversationCaps)
            assertEquals(31, conversation.requestCap)
            assertNull(conversation.requestSchema)
            assertEquals(listOf(false), fixture.engine.structuredConversations)
            assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
            conversation.listener!!.onDelta("late")
            conversation.listener!!.onDone()
            runCurrent()
            assertEquals(1, callback.terminals)
            assertEquals(listOf("one", " two"), callback.deltas)
        }

    @Test
    fun eachOperationOwnsAFreshConversation() =
        runTest {
            val fixture = loadedFixture()
            fixture.backend.countTokens("one", Count())
            runCurrent()
            val first = fixture.engine.nextConversation
            val second = FakeConversation(fixture.calls)
            fixture.engine.nextConversation = second
            fixture.backend.stream("two", 12, Stream())
            runCurrent()
            second.listener!!.onDone()
            runCurrent()
            assertTrue(first.closed)
            assertTrue(second.closed)
            assertEquals(2, fixture.calls.count { it == "conversation" })
        }

    @Test
    fun invalidOutputCapsFailBeforeNativeConversationCreation() =
        runTest {
            val fixture = loadedFixture()
            for (cap in listOf(-1, 0, 257)) {
                val callback = Stream()
                fixture.backend.stream("prompt", cap, callback)
                runCurrent()
                assertEquals(listOf(FailureReason.INVALID_REQUEST), callback.failures)
            }
            assertTrue(fixture.engine.conversationCaps.isEmpty())
        }

    @Test
    fun cancellationStopsNativeExactlyOnceAndWaitsForAcknowledgment() =
        runTest {
            val fixture = loadedFixture()
            val callback = Stream { fixture.calls += "terminal" }
            val operation = fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            operation.cancel()
            operation.cancel()
            assertEquals(0, fixture.engine.nextConversation.cancels)
            runCurrent()
            val conversation = fixture.engine.nextConversation
            assertEquals(1, conversation.cancels)
            assertFalse(conversation.closed)
            assertEquals(0, callback.terminals)
            conversation.listener!!.onDelta("ignored")
            conversation.listener!!.onError(FailureReason.UNAVAILABLE)
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
            assertTrue(callback.deltas.isEmpty())
            assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
            operation.cancel()
            runCurrent()
            assertEquals(1, conversation.cancels)
        }

    @Test
    fun cancellationDuringStartWaitsUntilNativeTasksAreRegistered() =
        runTest {
            val fixture = loadedFixture()
            val conversation = fixture.engine.nextConversation
            lateinit var operation: LiteRtOperation
            conversation.startAction = {
                operation.cancel()
                // Process separately scheduled stop work while native start is still
                // in progress. No native task has been registered at this point.
                testScheduler.runCurrent()
                assertEquals(0, conversation.cancels)
                fixture.calls += "registered"
            }
            val callback = Stream()
            operation = fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            assertEquals(1, conversation.cancels)
            assertTrue(fixture.calls.indexOf("registered") < fixture.calls.indexOf("cancel"))
            assertFalse(conversation.closed)
            assertEquals(0, callback.terminals)
            conversation.listener!!.onError(FailureReason.UNAVAILABLE)
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
            assertTrue(conversation.closed)
        }

    @Test
    fun invalidContentDuringStartRetainsStopUntilNativeTasksAreRegistered() =
        runTest {
            val fixture = loadedFixture()
            val conversation = fixture.engine.nextConversation
            conversation.startAction = {
                conversation.listener!!.onInvalidContent()
                testScheduler.runCurrent()
                assertEquals(0, conversation.cancels)
                fixture.calls += "registered"
            }
            val callback = Stream()
            fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            assertEquals(1, conversation.cancels)
            assertTrue(fixture.calls.indexOf("registered") < fixture.calls.indexOf("cancel"))
            assertFalse(conversation.closed)
            assertEquals(0, callback.terminals)
            conversation.listener!!.onDone()
            runCurrent()
            assertEquals(listOf(FailureReason.INVALID_OUTPUT), callback.failures)
            assertTrue(conversation.closed)
        }

    @Test
    fun cancellationRacingNativeDoneStillCleansBeforeFailure() =
        runTest {
            val fixture = loadedFixture()
            val callback = Stream()
            val operation = fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            fixture.engine.nextConversation.listener!!
                .onDone()
            operation.cancel()
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
            assertTrue(fixture.engine.nextConversation.closed)
            assertTrue(callback.completions.isEmpty())
        }

    @Test
    fun nativeErrorClosesBeforeFailureAndNeverCompletes() =
        runTest {
            val fixture = loadedFixture()
            val callback = Stream { fixture.calls += "terminal" }
            fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            fixture.engine.nextConversation.listener!!
                .onError(FailureReason.INVALID_OUTPUT)
            runCurrent()
            assertEquals(listOf(FailureReason.INVALID_OUTPUT), callback.failures)
            assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
            assertTrue(callback.completions.isEmpty())
        }

    @Test
    fun throwingDeltaConsumerCancelsDrainsAndNeverCompletes() =
        runTest {
            val fixture = loadedFixture()
            val callback = Stream().apply { deltaAction = { throw SdkDefect("application-private") } }
            fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            val conversation = fixture.engine.nextConversation
            conversation.listener!!.onDelta("first")
            runCurrent()
            assertEquals(1, conversation.cancels)
            assertEquals(0, callback.terminals)
            assertFalse(conversation.closed)
            conversation.listener!!.onDelta("ignored")
            conversation.listener!!.onDone()
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), callback.failures)
            assertEquals(listOf("first"), callback.deltas)
            assertTrue(callback.completions.isEmpty())
            assertTrue(conversation.closed)
        }

    @Test
    fun invalidNativeContentCancelsAndDrainsBeforeFailure() =
        runTest {
            val fixture = loadedFixture()
            val callback = Stream()
            fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            val conversation = fixture.engine.nextConversation
            conversation.listener!!.onInvalidContent()
            runCurrent()
            assertEquals(1, conversation.cancels)
            assertEquals(0, callback.terminals)
            conversation.listener!!.onDone()
            runCurrent()
            assertEquals(listOf(FailureReason.INVALID_OUTPUT), callback.failures)
            assertTrue(conversation.closed)
        }

    @Test
    fun cancellationFailureDoesNotThrowOrReleaseBeforeNativeAcknowledgment() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.nextConversation.cancelAction = { throw LiteRtLmJniException("private") }
            val callback = Stream()
            val operation = fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            operation.cancel()
            runCurrent()
            assertEquals(0, callback.terminals)
            assertFalse(fixture.engine.nextConversation.closed)
            fixture.engine.nextConversation.listener!!
                .onError(FailureReason.UNAVAILABLE)
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
        }

    @Test
    fun queuedOperationsAreSerializedAndCancelledQueueStillTerminates() =
        runTest {
            val fixture = loadedFixture()
            val streaming = Stream()
            fixture.backend.stream("prompt", 42, streaming)
            runCurrent()
            val count = Count()
            val queued = fixture.backend.countTokens("second", count)
            val unload = Completion()
            fixture.backend.unload(unload)
            runCurrent()
            assertEquals(1, fixture.calls.count { it == "conversation" })
            assertEquals(0, unload.terminals)
            queued.cancel()
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), count.failures)
            assertEquals(0, unload.terminals)
            fixture.engine.nextConversation.listener!!
                .onDone()
            runCurrent()
            assertEquals(1, unload.successes)
            assertTrue(fixture.calls.indexOf("conversation.close") < fixture.calls.indexOf("engine.close"))
        }

    @Test
    fun unloadedInferenceFailsWithoutNativeCalls() =
        runTest {
            val fixture = fixture()
            val count = Count()
            val stream = Stream()
            fixture.backend.countTokens("prompt", count)
            fixture.backend.stream("prompt", 42, stream)
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), count.failures)
            assertEquals(listOf(FailureReason.UNAVAILABLE), stream.failures)
            assertTrue(fixture.calls.isEmpty())
        }

    @Test
    fun synchronousStartFailureClosesAndMapsToSafeFailure() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.nextConversation.startAction = { throw SdkDefect("private native details") }
            val callback = Stream()
            fixture.backend.stream("prompt", 42, callback)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), callback.failures)
            assertTrue(fixture.engine.nextConversation.closed)
            assertEquals(0, fixture.engine.nextConversation.cancels)
        }

    @Test
    fun generationLinkageFailuresNotifyAfterCleanup() =
        runTest {
            for (error in listOf(NoClassDefFoundError("private"), ClassFormatError("private"))) {
                val fixture = loadedFixture()
                fixture.engine.nextConversation.startAction = { throw error }
                val callback = Stream { fixture.calls += "terminal" }
                fixture.backend.stream("prompt", 42, callback)
                runCurrent()
                assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
                assertTrue(callback.completions.isEmpty())
                assertTrue(fixture.engine.nextConversation.closed)
                assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
            }
        }

    @Test
    fun failingConversationCleanupQuarantinesUntilUnloadRetriesIt() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.nextConversation.closeFailures = 1
            val count = Count()
            fixture.backend.countTokens("prompt", count)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), count.failures)
            val rejected = Stream()
            fixture.backend.stream("prompt", 42, rejected)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), rejected.failures)
            assertEquals(1, fixture.calls.count { it == "conversation" })
            val unloaded = Completion()
            fixture.backend.unload(unloaded)
            runCurrent()
            assertEquals(1, unloaded.successes)
            assertEquals(listOf("conversation.close", "engine.close"), fixture.calls.takeLast(2))
        }

    @Test
    fun failedCleanupDuringUnloadDoesNotCloseEngine() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.nextConversation.closeFailures = 2
            fixture.backend.countTokens("prompt", Count())
            runCurrent()
            val first = Completion()
            fixture.backend.unload(first)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), first.failures)
            assertFalse("engine.close" in fixture.calls)
            val retry = Completion()
            fixture.backend.unload(retry)
            runCurrent()
            assertEquals(1, retry.successes)
            assertEquals(1, fixture.calls.count { it == "engine.close" })
        }

    @Test
    fun terminalCallbackExceptionIsContainedWithoutASecondTerminal() =
        runTest {
            val fixture = fixture()
            val callback = Completion { throw SdkDefect("application-private") }
            fixture.backend.load(model(), callback)
            runCurrent()
            assertEquals(1, callback.successes)
            assertTrue(callback.failures.isEmpty())
            fixture.backend.unload(Completion())
            runCurrent()
        }

    @Test
    fun structuredNativeConfigurationInstallsProviderAndPerRequestSchema() {
        val schema = """{"type":"object","properties":{"ok":{"type":"boolean"}},"required":["ok"],"additionalProperties":false}"""
        assertFalse(androidConversationConfig(37).enableResponseFormat)
        assertTrue(androidConversationConfig(37, structured = true).enableResponseFormat)
        val response = androidResponseFormat(schema)!!
        assertEquals(ResponseFormat.Type.JSON_OBJECT, response.type)
        assertEquals(schema, response.schemaOrPattern)
        assertNull(androidResponseFormat(null))
    }

    @Test
    fun structuredCountIncludesRenderedPromptSchemaAndFraming() =
        runTest {
            val fixture = loadedFixture()
            val schema = """{"type":"string","enum":["é🙂"]}"""
            fixture.engine.nextConversation.renderAction = { "<user>$it</user><model>" }
            val callback = Count { fixture.calls += "terminal" }
            fixture.backend.countStructuredTokens("prompt", schema, callback)
            runCurrent()
            val expected = "<user>prompt</user><model>".encodeToByteArray().size + schema.encodeToByteArray().size + 64
            assertEquals(listOf(expected to false), callback.counts)
            assertEquals(listOf(true), fixture.engine.structuredConversations)
            assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
        }

    @Test
    fun structuredStreamPassesSchemaCapAndOrderedDeltasThenCloses() =
        runTest {
            val fixture = loadedFixture()
            val schema = """{"type":"boolean"}"""
            val callback = Stream { fixture.calls += "terminal" }
            fixture.backend.streamStructured("prompt", schema, 31, callback)
            runCurrent()
            val conversation = fixture.engine.nextConversation
            assertEquals(schema, conversation.requestSchema)
            assertEquals(31, conversation.requestCap)
            assertEquals(listOf(true), fixture.engine.structuredConversations)
            conversation.listener!!.onDelta("tr")
            conversation.listener!!.onDelta("ue")
            conversation.listener!!.onDone()
            runCurrent()
            assertEquals(listOf("tr", "ue"), callback.deltas)
            assertEquals(listOf(-1 to -1), callback.completions)
            assertEquals(listOf("conversation.close", "terminal"), fixture.calls.takeLast(2))
        }

    @Test
    fun structuredStreamCancellationStillWaitsForNativeDrain() =
        runTest {
            val fixture = loadedFixture()
            val callback = Stream()
            val operation = fixture.backend.streamStructured("prompt", """{"type":"boolean"}""", 31, callback)
            runCurrent()
            operation.cancel()
            runCurrent()
            val conversation = fixture.engine.nextConversation
            assertEquals(1, conversation.cancels)
            assertFalse(conversation.closed)
            assertEquals(0, callback.terminals)
            conversation.listener!!.onError(FailureReason.UNAVAILABLE)
            runCurrent()
            assertEquals(listOf(FailureReason.UNAVAILABLE), callback.failures)
            assertTrue(conversation.closed)
        }

    @Test
    fun structuredCountCleanupFailureQuarantinesBeforeFurtherInference() =
        runTest {
            val fixture = loadedFixture()
            fixture.engine.nextConversation.closeFailures = 1
            val count = Count()
            fixture.backend.countStructuredTokens("prompt", """{"type":"boolean"}""", count)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), count.failures)
            val stream = Stream()
            fixture.backend.streamStructured("prompt", """{"type":"boolean"}""", 31, stream)
            runCurrent()
            assertEquals(listOf(FailureReason.PROTOCOL_VIOLATION), stream.failures)
            assertEquals(1, fixture.calls.count { it == "conversation" })
            val unload = Completion()
            fixture.backend.unload(unload)
            runCurrent()
            assertEquals(1, unload.successes)
        }

    @Test
    fun nativeConfigurationSetsCpuContextAndOutputCap() {
        val engine = model().androidEngineConfig()
        assertIs<Backend.CPU>(engine.backend)
        assertEquals("/private/model.litertlm", engine.modelPath)
        assertEquals(4_096, engine.maxNumTokens)
        val conversation = androidConversationConfig(37)
        assertEquals(37, conversation.maxOutputToken)
        assertFalse(conversation.automaticToolCalling)
        assertFalse(conversation.prefillPrefaceOnInit)
        assertEquals(false, conversation.thinkingConfig?.enableThinking)
        assertTrue(conversation.tools.isEmpty())
        assertTrue(conversation.channels!!.isEmpty())
        assertNull(conversation.systemInstruction)
        assertFalse(conversation.enableResponseFormat)
    }

    @Test
    fun nativeTextDeltasAreNotSnapshotDiffedOrSilentlyCoerced() {
        assertEquals("hello", androidTextChunk(Message.model("hello")))
        assertEquals("hello", androidTextChunk(Message.model(Contents.of(Content.Text("hel"), Content.Text("lo")))))
        assertEquals("", androidTextChunk(Message.model("")))
        assertNull(androidTextChunk(Message.user("unexpected role")))
        assertNull(androidTextChunk(Message.model(toolCalls = listOf(ToolCall("tool", emptyMap())))))
        assertNull(androidTextChunk(Message.model(channels = mapOf("analysis" to "hidden"))))
        assertNull(androidTextChunk(Message.model(Contents.of(Content.ImageFile("/private/image")))))
    }

    private fun TestScope.fixture(): Fixture {
        val calls = mutableListOf<String>()
        val engine = FakeEngine(calls)
        val backend =
            AndroidLiteRtBackend(
                StandardTestDispatcher(testScheduler),
                AndroidEngineFactory {
                    calls += "create"
                    engine
                },
            )
        return Fixture(backend, engine, calls)
    }

    private fun TestScope.loadedFixture(): Fixture =
        fixture().also {
            val callback = Completion()
            it.backend.load(model(), callback)
            runCurrent()
            assertEquals(1, callback.successes)
        }

    private fun model(): LiteRtModel = LiteRtModel("/private/model.litertlm", 4_096, 256, 1_024)
}

private class Fixture(
    val backend: AndroidLiteRtBackend,
    val engine: FakeEngine,
    val calls: MutableList<String>,
)

private class FakeEngine(
    private val calls: MutableList<String>,
) : AndroidEngine {
    var initializeAction: () -> Unit = {}
    var closeAction: () -> Unit = {}
    var closeFailures = 0
    var nextConversation = FakeConversation(calls)
    val conversationCaps = mutableListOf<Int>()
    val structuredConversations = mutableListOf<Boolean>()

    override fun initialize() {
        calls += "initialize"
        initializeAction()
    }

    override fun conversation(
        maxOutputTokens: Int,
        structured: Boolean,
    ): AndroidConversation {
        calls += "conversation"
        conversationCaps += maxOutputTokens
        structuredConversations += structured
        return nextConversation
    }

    override fun close() {
        calls += "engine.close"
        if (closeFailures > 0) {
            closeFailures--
            throw SdkDefect("cleanup")
        }
        closeAction()
    }
}

private class FakeConversation(
    private val calls: MutableList<String>,
) : AndroidConversation {
    var renderAction: (String) -> String = { "<user>$it</user><model>" }
    var startAction: () -> Unit = {}
    var cancelAction: () -> Unit = {}
    var closeFailures = 0
    var listener: AndroidMessageListener? = null
    var requestCap: Int? = null
    var requestSchema: String? = null
    var cancels = 0
    var closed = false

    override fun render(prompt: String): String {
        calls += "render:$prompt"
        return renderAction(prompt)
    }

    override fun start(
        prompt: String,
        maxOutputTokens: Int,
        listener: AndroidMessageListener,
        schemaJson: String?,
    ) {
        calls += "start:$prompt"
        this.listener = listener
        requestCap = maxOutputTokens
        requestSchema = schemaJson
        startAction()
    }

    override fun cancel() {
        calls += "cancel"
        cancels++
        cancelAction()
    }

    override fun close() {
        calls += "conversation.close"
        if (closeFailures > 0) {
            closeFailures--
            throw SdkDefect("cleanup")
        }
        closed = true
    }
}

private class Completion(
    private val terminalAction: () -> Unit = {},
) : LiteRtCompletionCallback {
    var successes = 0
    val failures = mutableListOf<FailureReason>()
    val terminals: Int get() = successes + failures.size

    override fun onSuccess() {
        successes++
        terminalAction()
    }

    override fun onFailure(reason: FailureReason) {
        failures += reason
        terminalAction()
    }
}

private class Count(
    private val terminalAction: () -> Unit = {},
) : LiteRtTokenCountCallback {
    val counts = mutableListOf<Pair<Int, Boolean>>()
    val failures = mutableListOf<FailureReason>()

    override fun onCount(
        tokens: Int,
        exact: Boolean,
    ) {
        counts += tokens to exact
        terminalAction()
    }

    override fun onFailure(reason: FailureReason) {
        failures += reason
        terminalAction()
    }
}

private class Stream(
    private val terminalAction: () -> Unit = {},
) : LiteRtStreamCallback {
    val deltas = mutableListOf<String>()
    val completions = mutableListOf<Pair<Int, Int>>()
    val failures = mutableListOf<FailureReason>()
    var deltaAction: () -> Unit = {}
    val terminals: Int get() = completions.size + failures.size

    override fun onDelta(text: String) {
        deltas += text
        deltaAction()
    }

    override fun onCompleted(
        inputTokens: Int,
        outputTokens: Int,
    ) {
        completions += inputTokens to outputTokens
        terminalAction()
    }

    override fun onFailure(reason: FailureReason) {
        failures += reason
        terminalAction()
    }
}

private class SdkDefect(
    val detail: String,
) : RuntimeException()
