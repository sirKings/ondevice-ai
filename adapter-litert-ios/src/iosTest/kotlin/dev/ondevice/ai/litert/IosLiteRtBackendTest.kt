@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.litert

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusInvalidArgument
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusOutOfRange
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_optional_args_delete
import dev.ondevice.ai.resources.LocalInferenceResources
import kotlinx.cinterop.reinterpret
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString.Companion.toByteString
import platform.Foundation.NSLock
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IosLiteRtBackendTest {
    @Test
    fun originalNoticeAndSourceInformationBytesAreAvailableWithoutRuntimePreparation() {
        assertEquals("0.20.0", LiteRtIosRuntimeNotices.runtimeVersion)
        assertEquals("1.1.0", LiteRtIosRuntimeNotices.cApiVersion)
        assertEquals(132, LiteRtIosRuntimeNotices.paths.size)
        assertEquals("ced6e920c832cb17226196eaa179c390ddf6e860007fce5c801f3d1a9ceef0c1", LiteRtIosRuntimeNotices.sourceInformationSha256)
        LiteRtIosRuntimeNotices.paths.forEach { path ->
            val bytes = checkNotNull(LiteRtIosRuntimeNotices.bytes(path))
            assertEquals(LiteRtIosRuntimeNotices.sha256(path), bytes.toByteString().sha256().hex())
            assertEquals(LiteRtIosRuntimeNotices.text(path), bytes.decodeToString(throwOnInvalidSequence = true))
        }
        assertEquals(null, LiteRtIosRuntimeNotices.bytes("unknown"))
        assertTrue(LiteRtIosRuntimeNotices.sourceInformation.contains("enable_fst_constraints=false"))
    }

    @Test
    fun factoryDoesNotOpenAFileOrReserveMemoryBeforeExplicitLoad() =
        runBlocking {
            val resources = LocalInferenceResources(1_024)
            val provider = createIosLiteRtProvider(model, resources)
            assertEquals(LiteRtModelState.UNLOADED, provider.state.value)
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun realStaticSdkSupportsVersionAndBothNativeConstraintOptionsWithoutAModel() {
        iosLiteRtCheckApi()
        val config = iosLiteRtConversationConfig(SCHEMA)
        try {
            val args = iosLiteRtConversationArgs(12, SCHEMA)
            litert_lm_conversation_optional_args_delete(args.reinterpret())
        } finally {
            litert_lm_conversation_config_delete(config.reinterpret())
        }
        assertEquals(
            FailureReason.INVALID_REQUEST,
            assertFailsWith<IosLiteRtFailure> {
                iosLiteRtCheck(kLiteRtLmStatusInvalidArgument)
            }.reason,
        )
        assertEquals(
            FailureReason.CONTEXT_EXCEEDED,
            assertFailsWith<IosLiteRtFailure> {
                iosLiteRtCheck(kLiteRtLmStatusOutOfRange)
            }.reason,
        )
    }

    @Test
    fun cancelledBlockingInitializationCleansTheNewEngineBeforeTerminal() =
        runBlocking {
            val entered = Gate()
            val release = Gate()
            val engine = FakeEngine()
            val backend =
                IosLiteRtBackend(
                    FakeRuntime {
                        entered.signal()
                        check(release.await())
                        engine
                    },
                    Dispatchers.Default,
                )
            val done = CompletableDeferred<FailureReason?>()
            val operation = backend.load(model, completion(done))
            try {
                assertTrue(entered.await())
                operation.cancel()
                operation.cancel()
                assertFalse(done.isCompleted)
                assertEquals(0, engine.closes.value)
            } finally {
                release.signal()
            }
            assertEquals(FailureReason.UNAVAILABLE, await(done))
            assertEquals(1, engine.closes.value)
            assertEquals(null, unload(backend))
            assertEquals(1, engine.closes.value)
        }

    @Test
    fun eachStreamGetsAFreshConversationAndCleansBeforeTerminal() =
        runBlocking {
            val conversations = mutableListOf<FakeConversation>()
            val engine =
                FakeEngine {
                    FakeConversation().also { conversations += it }
                }
            val backend = backend(engine)
            assertEquals(null, load(backend))
            repeat(2) {
                val result = stream(backend)
                assertEquals(null, result.reason)
                assertEquals("hello", result.text)
                assertEquals(-1, result.inputTokens)
                assertEquals(-1, result.outputTokens)
                assertEquals(1, conversations[it].waits.value)
                assertEquals(1, conversations[it].closes.value)
            }
            assertEquals(2, conversations.size)
            assertEquals(null, unload(backend))
        }

    @Test
    fun cancellationDoesNotOverlapStartupOrDeleteBeforeStopAndDrain() =
        runBlocking {
            val startEntered = Gate()
            val startRelease = Gate()
            val cancelEntered = Gate()
            val cancelRelease = Gate()
            val conversation =
                FakeConversation(
                    send = {
                        startEntered.signal()
                        check(startRelease.await())
                    },
                    stop = {
                        cancelEntered.signal()
                        check(cancelRelease.await())
                    },
                )
            val backend = backend(FakeEngine { conversation })
            assertEquals(null, load(backend))
            val done = CompletableDeferred<Result>()
            val operation = backend.stream("hello", 12, streamCallback(done))
            try {
                assertTrue(startEntered.await())
                operation.cancel()
                operation.cancel()
                assertEquals(0, conversation.cancels.value)
                assertFalse(done.isCompleted)
                startRelease.signal()
                assertTrue(cancelEntered.await())
                assertEquals(0, conversation.waits.value)
                assertEquals(0, conversation.closes.value)
                assertFalse(done.isCompleted)
            } finally {
                startRelease.signal()
                cancelRelease.signal()
            }
            assertEquals(FailureReason.UNAVAILABLE, await(done).reason)
            assertEquals(1, conversation.cancels.value)
            assertEquals(1, conversation.waits.value)
            assertEquals(1, conversation.closes.value)
            operation.cancel()
            assertEquals(1, conversation.cancels.value)
            assertEquals(null, unload(backend))
        }

    @Test
    fun aFinalNativeChunkIsNotADrainAcknowledgment() =
        runBlocking {
            val waiting = Gate()
            val release = Gate()
            val conversation =
                FakeConversation(drain = {
                    waiting.signal()
                    check(release.await())
                })
            val backend = backend(FakeEngine { conversation })
            assertEquals(null, load(backend))
            val done = CompletableDeferred<Result>()
            backend.stream("hello", 12, streamCallback(done))
            try {
                assertTrue(waiting.await())
                assertFalse(done.isCompleted)
                assertEquals(0, conversation.closes.value)
            } finally {
                release.signal()
            }
            assertEquals(null, await(done).reason)
            assertEquals(1, conversation.closes.value)
            assertEquals(null, unload(backend))
        }

    @Test
    fun delayedNativeCallbacksAfterStartStayOwnedUntilCancelFinalAndDrainReturn() =
        runBlocking {
            val callbackEntered = Gate()
            val callbackRelease = Gate()
            val nativeStopped = Gate()
            val allowFinal = Gate()
            val finalReturned = Gate()
            val drainEntered = Gate()
            val drainRelease = Gate()
            val callbacksActive = Counter()
            val releasedContexts = Counter()
            val conversation =
                FakeConversation(
                    send = { receive ->
                        // A library-owned callback thread is independent of the Kotlin
                        // worker blocked in await, matching the C SDK threading model.
                        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) {
                            callbacksActive.increment()
                            receive(IosLiteRtChunk("""{"content":[{"type":"text","text":"hello"}]}"""))
                            check(allowFinal.await())
                            receive(IosLiteRtChunk(isFinal = true))
                            callbacksActive.decrement()
                            finalReturned.signal()
                        }
                    },
                    stop = { nativeStopped.signal() },
                    drain = {
                        drainEntered.signal()
                        check(finalReturned.await())
                        check(drainRelease.await())
                    },
                    deleted = {
                        check(callbacksActive.value == 0)
                        releasedContexts.increment()
                    },
                )
            val backend = backend(FakeEngine { conversation })
            assertEquals(null, load(backend))
            val done = CompletableDeferred<Result>()
            val operation =
                backend.stream(
                    "hello",
                    12,
                    object : LiteRtStreamCallback {
                        override fun onDelta(text: String) {
                            callbackEntered.signal()
                            check(callbackRelease.await())
                        }

                        override fun onCompleted(
                            inputTokens: Int,
                            outputTokens: Int,
                        ) {
                            done.complete(Result("", null))
                        }

                        override fun onFailure(reason: FailureReason) {
                            done.complete(Result("", reason))
                        }
                    },
                )
            try {
                assertTrue(callbackEntered.await())
                // cancel must return even while a callback is still on its stack.
                operation.cancel()
                assertTrue(nativeStopped.await())
                assertFalse(done.isCompleted)
                assertEquals(0, releasedContexts.value)
                callbackRelease.signal()
                assertTrue(drainEntered.await())
                assertFalse(done.isCompleted)
                assertEquals(1, callbacksActive.value)
                allowFinal.signal()
                // The drain consumes this signal; wait until the callback thread
                // has returned by observing the synchronized active count below.
                assertEquals(0, releasedContexts.value)
            } finally {
                callbackRelease.signal()
                allowFinal.signal()
                drainRelease.signal()
            }
            assertEquals(FailureReason.UNAVAILABLE, await(done).reason)
            assertEquals(0, callbacksActive.value)
            assertEquals(1, releasedContexts.value)
            assertEquals(1, conversation.closes.value)
            assertEquals(null, unload(backend))
        }

    @Test
    fun failedDrainQuarantinesConversationAndEngineUntilConfirmedUnload() =
        runBlocking {
            val attempts = Counter()
            val conversation =
                FakeConversation(drain = {
                    if (attempts.increment() < 3) iosLiteRtFail(FailureReason.UNAVAILABLE)
                })
            val engine = FakeEngine { conversation }
            val backend = backend(engine)
            assertEquals(null, load(backend))
            assertEquals(FailureReason.UNAVAILABLE, stream(backend).reason)
            assertEquals(0, conversation.closes.value)
            assertEquals(FailureReason.UNAVAILABLE, count(backend).second)
            assertEquals(FailureReason.UNAVAILABLE, unload(backend))
            assertEquals(0, engine.closes.value)
            assertEquals(null, unload(backend))
            assertEquals(1, conversation.closes.value)
            assertEquals(1, engine.closes.value)
        }

    @Test
    fun structuredCountingAndGenerationCarryTheOriginalSchemaAndNativeCap() =
        runBlocking {
            val schemas = mutableListOf<String?>()
            val conversations = mutableListOf<FakeConversation>()
            val engine =
                FakeEngine { schemaJson ->
                    schemas += schemaJson
                    FakeConversation().also { conversations += it }
                }
            val backend = backend(engine)
            assertEquals(null, load(backend))
            val counted = CompletableDeferred<Pair<Int, FailureReason?>>()
            backend.countStructuredTokens(
                "hello",
                SCHEMA,
                object : LiteRtTokenCountCallback {
                    override fun onCount(
                        tokens: Int,
                        exact: Boolean,
                    ) {
                        assertFalse(exact)
                        counted.complete(tokens to null)
                    }

                    override fun onFailure(reason: FailureReason) {
                        counted.complete(-1 to reason)
                    }
                },
            )
            assertEquals(7 + SCHEMA.encodeToByteArray().size + 64 to null, await(counted))
            val done = CompletableDeferred<Result>()
            backend.streamStructured("hello", SCHEMA, 12, streamCallback(done))
            assertEquals(null, await(done).reason)
            assertEquals(listOf<String?>(SCHEMA, SCHEMA), schemas)
            assertEquals(SCHEMA, conversations[1].lastSchema)
            assertEquals(12, conversations[1].lastMaximum)
            assertEquals(null, unload(backend))
        }

    @Test
    fun invalidPromptsSchemasAndLimitsFailBeforeNativeConversationCreation() =
        runBlocking {
            val calls = Counter()
            val backend =
                backend(
                    FakeEngine {
                        calls.increment()
                        FakeConversation()
                    },
                )
            assertEquals(null, load(backend))
            for (prompt in listOf(" ", "a\u0000b", "\uD800")) {
                assertEquals(FailureReason.INVALID_REQUEST, stream(backend, prompt = prompt).reason)
            }
            assertEquals(FailureReason.INVALID_REQUEST, stream(backend, maximum = 0).reason)
            assertEquals(FailureReason.INVALID_REQUEST, stream(backend, maximum = 33).reason)
            val done = CompletableDeferred<Result>()
            backend.streamStructured("hello", "[1]", 12, streamCallback(done))
            assertEquals(FailureReason.INVALID_REQUEST, await(done).reason)
            assertEquals(0, calls.value)
            assertEquals(null, unload(backend))
        }

    @Test
    fun unsupportedNativeContentStopsDrainsAndFailsWithoutLeakingAnalysis() =
        runBlocking {
            val conversation =
                FakeConversation(send = { receive ->
                    receive(IosLiteRtChunk("""{"channels":{"analysis":"private reasoning"}}"""))
                    receive(IosLiteRtChunk("""{"tool_calls":[{}],"content":[]}"""))
                })
            val backend = backend(FakeEngine { conversation })
            assertEquals(null, load(backend))
            val result = stream(backend)
            assertEquals(FailureReason.PROTOCOL_VIOLATION, result.reason)
            assertEquals("", result.text)
            assertEquals(1, conversation.cancels.value)
            assertEquals(1, conversation.waits.value)
            assertEquals(1, conversation.closes.value)
            assertEquals(null, unload(backend))
        }

    @Test
    fun oversizedOutputFailsAndDrainsRatherThanSilentlyTruncating() =
        runBlocking {
            val conversation =
                FakeConversation(send = { receive ->
                    receive(IosLiteRtChunk("""{"content":[{"type":"text","text":"${"x".repeat(262_144)}"}]}"""))
                    receive(IosLiteRtChunk("""{"content":[{"type":"text","text":"y"}]}"""))
                })
            val backend = backend(FakeEngine { conversation })
            assertEquals(null, load(backend))
            val result = stream(backend)
            assertEquals(FailureReason.INVALID_OUTPUT, result.reason)
            assertEquals(262_144, result.text.length)
            assertEquals(1, conversation.cancels.value)
            assertEquals(1, conversation.closes.value)
            assertEquals(null, unload(backend))
        }

    @Test
    fun aTerminalCallbackCanImmediatelyStartTheNextUnload() =
        runBlocking {
            val backend = backend(FakeEngine())
            assertEquals(null, load(backend))
            val unloaded = CompletableDeferred<FailureReason?>()
            backend.stream(
                "hello",
                12,
                object : LiteRtStreamCallback {
                    override fun onDelta(text: String) = Unit

                    override fun onCompleted(
                        inputTokens: Int,
                        outputTokens: Int,
                    ) {
                        backend.unload(completion(unloaded))
                    }

                    override fun onFailure(reason: FailureReason) {
                        unloaded.complete(reason)
                    }
                },
            )
            assertEquals(null, await(unloaded))
        }

    @Test
    fun boundedMessageParsingKeepsOnlyPlainAssistantText() {
        val visible =
            """{"role":"assistant","channels":{"analysis":"private"}""" +
                ""","content":[{"type":"text","text":"visible"}]}"""
        assertEquals(
            "visible",
            iosLiteRtTextDelta(visible),
        )
        assertEquals("", iosLiteRtTextDelta("""{"channels":{"analysis":"private"}}"""))
        for (json in listOf(
            "[]",
            "{",
            """{"role":"user","content":[]}""",
            """{"content":[{"type":"image","text":"secret"}]}""",
            """{"content":[{"type":"text","text":"\ud800"}]}""",
        )) {
            assertEquals(FailureReason.PROTOCOL_VIOLATION, assertFailsWith<IosLiteRtFailure> { iosLiteRtTextDelta(json) }.reason)
        }
        assertEquals(
            FailureReason.INVALID_REQUEST,
            assertFailsWith<IosLiteRtFailure> {
                iosLiteRtSchema("[".repeat(65) + "0" + "]".repeat(65))
            }.reason,
        )
        assertEquals(
            FailureReason.PROTOCOL_VIOLATION,
            assertFailsWith<IosLiteRtFailure> {
                iosLiteRtTextDelta("{\"content\":[" + "0,".repeat(8_192) + "0]}")
            }.reason,
        )
    }
}

private val model = LiteRtModel("/missing/installed-test-model.litertlm", 128, 32, 1_024)
private const val SCHEMA =
    """{"type":"object","properties":{"label":{"type":"string"}}""" +
        ""","required":["label"],"additionalProperties":false}"""

private fun backend(engine: FakeEngine): IosLiteRtBackend = IosLiteRtBackend(FakeRuntime { engine }, Dispatchers.Default)

private suspend fun load(backend: IosLiteRtBackend): FailureReason? {
    val done = CompletableDeferred<FailureReason?>()
    backend.load(model, completion(done))
    return await(done)
}

private suspend fun unload(backend: IosLiteRtBackend): FailureReason? {
    val done = CompletableDeferred<FailureReason?>()
    backend.unload(completion(done))
    return await(done)
}

private fun completion(done: CompletableDeferred<FailureReason?>): LiteRtCompletionCallback =
    object : LiteRtCompletionCallback {
        override fun onSuccess() {
            done.complete(null)
        }

        override fun onFailure(reason: FailureReason) {
            done.complete(reason)
        }
    }

private suspend fun count(backend: IosLiteRtBackend): Pair<Int, FailureReason?> {
    val done = CompletableDeferred<Pair<Int, FailureReason?>>()
    backend.countTokens(
        "hello",
        object : LiteRtTokenCountCallback {
            override fun onCount(
                tokens: Int,
                exact: Boolean,
            ) {
                done.complete(tokens to null)
            }

            override fun onFailure(reason: FailureReason) {
                done.complete(-1 to reason)
            }
        },
    )
    return await(done)
}

private suspend fun stream(
    backend: IosLiteRtBackend,
    prompt: String = "hello",
    maximum: Int = 12,
): Result {
    val done = CompletableDeferred<Result>()
    backend.stream(prompt, maximum, streamCallback(done))
    return await(done)
}

private fun streamCallback(done: CompletableDeferred<Result>): LiteRtStreamCallback =
    object : LiteRtStreamCallback {
        private val text = StringBuilder()

        override fun onDelta(text: String) {
            this.text.append(text)
        }

        override fun onCompleted(
            inputTokens: Int,
            outputTokens: Int,
        ) {
            done.complete(Result(text.toString(), null, inputTokens, outputTokens))
        }

        override fun onFailure(reason: FailureReason) {
            done.complete(Result(text.toString(), reason))
        }
    }

private suspend fun <T> await(done: CompletableDeferred<T>): T = withTimeout(10_000) { done.await() }

private data class Result(
    val text: String,
    val reason: FailureReason?,
    val inputTokens: Int = -1,
    val outputTokens: Int = -1,
)

private class FakeRuntime(
    private val create: () -> IosLiteRtEngine,
) : IosLiteRtRuntime {
    override fun createEngine(model: LiteRtModel): IosLiteRtEngine = create()
}

private class FakeEngine(
    private val create: (String?) -> FakeConversation = { FakeConversation() },
) : IosLiteRtEngine {
    val closes = Counter()

    override fun conversation(schemaJson: String?): IosLiteRtConversation = create(schemaJson)

    override fun tokenize(text: String): Int = 7

    override fun close() {
        closes.increment()
    }
}

private class FakeConversation(
    private val send: ((IosLiteRtChunk) -> Unit) -> Unit = { receive ->
        receive(IosLiteRtChunk("""{"content":[{"type":"text","text":"hello"}]}""", isFinal = true))
    },
    private val stop: () -> Unit = {},
    private val drain: () -> Unit = {},
    private val deleted: () -> Unit = {},
) : IosLiteRtConversation {
    val cancels = Counter()
    val waits = Counter()
    val closes = Counter()
    var lastSchema: String? = null
    var lastMaximum: Int = 0

    override fun renderInput(message: String): String = "framed:$message"

    override fun start(
        message: String,
        maxOutputTokens: Int,
        schemaJson: String?,
        receive: (IosLiteRtChunk) -> Unit,
    ) {
        lastSchema = schemaJson
        lastMaximum = maxOutputTokens
        send(receive)
    }

    override fun cancel() {
        cancels.increment()
        stop()
    }

    override fun waitUntilDone() {
        waits.increment()
        drain()
    }

    override fun close() {
        deleted()
        closes.increment()
    }
}

private class Counter {
    private val lock = NSLock()
    private var count = 0
    val value: Int get() {
        lock.lock()
        return try {
            count
        } finally {
            lock.unlock()
        }
    }

    fun increment(): Int {
        lock.lock()
        return try {
            ++count
        } finally {
            lock.unlock()
        }
    }

    fun decrement(): Int {
        lock.lock()
        return try {
            --count
        } finally {
            lock.unlock()
        }
    }
}

private class Gate {
    private val semaphore = dispatch_semaphore_create(0)

    fun signal() {
        dispatch_semaphore_signal(semaphore)
    }

    fun await(): Boolean = dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, 10_000_000_000)) == 0L
}
