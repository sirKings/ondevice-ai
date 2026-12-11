@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.onnx

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSLock
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.darwin.dispatch_time
import platform.posix.getenv
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IosOnnxEmbeddingBackendTest {
    @Test
    fun factoryDoesNotInitializeRuntimeOrReserveMemoryBeforeExplicitLoad() {
        val resources = LocalInferenceResources(1_024)
        val provider = createIosOnnxEmbeddingProvider(configuration("/missing/model.onnx"), tokenizer, resources)
        assertEquals(OnnxModelState.UNLOADED, provider.state.value)
        assertEquals(0L, resources.reservedBytes.value)
    }

    @Test
    fun missingModelFailsSafelyAndDoesNotPoisonNextLoad() =
        runBlocking {
            val backend = IosOnnxEmbeddingBackend()
            assertEquals(FailureReason.UNAVAILABLE, load(backend, configuration(fixture("missing.onnx"))))
            assertEquals(null, unload(backend))
            assertEquals(null, load(backend, configuration(fixture("tokens.onnx"))))
            assertEquals(null, unload(backend))
            assertEquals(null, unload(backend))
        }

    @Test
    fun realStaticRuntimeReturnsCompleteFloatTensor() =
        runBlocking {
            val backend = IosOnnxEmbeddingBackend()
            assertEquals(null, load(backend, configuration(fixture("tokens.onnx"))))
            try {
                val output = execute(backend, input())
                assertContentEquals(floatArrayOf(2f, 1f, 4f, 1f, 3f, 1f), output.values)
                assertEquals(3, output.sequence)
                assertEquals(2, output.dimensions)
            } finally {
                assertEquals(null, unload(backend))
            }
        }

    @Test
    fun factoryPoolsAndNormalizesRealOutputAndReleasesMemoryAfterUnload() =
        runBlocking {
            val resources = LocalInferenceResources(1_024)
            val provider = createIosOnnxEmbeddingProvider(configuration(fixture("tokens.onnx")), tokenizer, resources)
            assertIs<InferenceResult.Success<Unit>>(provider.load())
            assertEquals(1_024L, resources.reservedBytes.value)
            try {
                val output = provider.embed(EmbeddingRequest(EmbeddingPurpose.DOCUMENT, listOf("hello"))).single()
                assertEquals(3 / sqrt(10.0), output[0].toDouble(), 1e-6)
                assertEquals(1 / sqrt(10.0), output[1].toDouble(), 1e-6)
            } finally {
                assertIs<InferenceResult.Success<Unit>>(provider.unload())
            }
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun absentTokenTypeInputsRequireExplicitConfiguration() =
        runBlocking {
            val backend = IosOnnxEmbeddingBackend()
            val file = fixture("no-token-types.onnx")
            assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(file)))
            assertEquals(null, unload(backend))
            assertEquals(null, load(backend, configuration(file, tokenTypes = false)))
            try {
                assertContentEquals(floatArrayOf(2f, 1f, 4f, 1f, 3f, 1f), execute(backend, input()).values)
            } finally {
                assertEquals(null, unload(backend))
            }
        }

    @Test
    fun fixedShapeRequiresExplicitPaddingAndPreservesAllRows() =
        runBlocking {
            val backend = IosOnnxEmbeddingBackend()
            val file = fixture("fixed-tokens.onnx")
            assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(file)))
            assertEquals(null, unload(backend))
            assertEquals(null, load(backend, configuration(file, padded = true)))
            try {
                val padded = OnnxTokenInput(longArrayOf(2, 4, 3, 0), longArrayOf(1, 1, 1, 0), LongArray(4))
                val output = execute(backend, padded)
                assertContentEquals(floatArrayOf(2f, 1f, 4f, 1f, 3f, 1f, 0f, 0f), output.values)
                assertEquals(4, output.sequence)
            } finally {
                assertEquals(null, unload(backend))
            }
        }

    @Test
    fun wrongInputOutputTypesAndConfiguredDimensionsFailBeforeRun() =
        runBlocking {
            val backend = IosOnnxEmbeddingBackend()
            for (name in listOf("float-input.onnx", "integer-output.onnx")) {
                assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(fixture(name))))
                assertEquals(null, unload(backend))
            }
            assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(fixture("tokens.onnx"), dimensions = 3)))
            assertEquals(null, unload(backend))
            assertEquals(null, load(backend, configuration(fixture("tokens.onnx"))))
            assertEquals(null, unload(backend))
        }

    @Test
    fun zeroAndNonfiniteNativeOutputCannotBecomeEmbeddingVectors() =
        runBlocking {
            for (name in listOf("zero.onnx", "nan.onnx")) {
                val provider = createIosOnnxEmbeddingProvider(configuration(fixture(name)), tokenizer, LocalInferenceResources(1_024))
                assertIs<InferenceResult.Success<Unit>>(provider.load())
                try {
                    val failure =
                        assertFailsWith<ProviderException> {
                            provider.embed(EmbeddingRequest(EmbeddingPurpose.QUERY, listOf("hello")))
                        }
                    assertEquals(FailureReason.INVALID_OUTPUT, failure.failure.reason)
                } finally {
                    assertIs<InferenceResult.Success<Unit>>(provider.unload())
                }
            }
        }

    @Test
    fun cancellationWaitsForRunDrainAndIsIdempotent() =
        runBlocking {
            val entered = Gate()
            val release = Gate()
            val stops = Counter()
            val closes = Counter()
            val native =
                FakeRun(
                    execute = {
                        entered.signal()
                        assertTrue(release.await())
                        FloatArray(6) { 1f }
                    },
                    terminate = { stops.increment() },
                    close = { closes.increment() },
                )
            val runtime = FakeRuntime(native)
            val backend = IosOnnxEmbeddingBackend(runtime, Dispatchers.Default)
            assertEquals(null, load(backend, configuration("/fixture")))
            val done = CompletableDeferred<FailureReason?>()
            val operation = backend.embed(input(), terminal(done))
            try {
                assertTrue(entered.await())
                operation.cancel()
                operation.cancel()
                assertEquals(1, stops.value)
                assertFalse(done.isCompleted)
                assertEquals(0, closes.value)
                assertEquals(FailureReason.UNAVAILABLE, unload(backend))
            } finally {
                release.signal()
            }
            assertEquals(FailureReason.UNAVAILABLE, withTimeout(10_000) { done.await() })
            assertEquals(1, closes.value)
            operation.cancel()
            assertEquals(1, stops.value)
            assertEquals(null, unload(backend))
            assertEquals(1, runtime.sessionCloses.value)
        }

    @Test
    fun cancellationDoesNotTouchDetachedRunOptionsDuringCleanup() =
        runBlocking {
            val closing = Gate()
            val release = Gate()
            val stops = Counter()
            val runtime =
                FakeRuntime(
                    FakeRun(
                        terminate = { stops.increment() },
                        close = {
                            closing.signal()
                            assertTrue(release.await())
                        },
                    ),
                )
            val backend = IosOnnxEmbeddingBackend(runtime, Dispatchers.Default)
            assertEquals(null, load(backend, configuration("/fixture")))
            val done = CompletableDeferred<FailureReason?>()
            val operation = backend.embed(input(), terminal(done))
            try {
                assertTrue(closing.await())
                operation.cancel()
                assertEquals(0, stops.value)
                assertFalse(done.isCompleted)
            } finally {
                release.signal()
            }
            assertEquals(FailureReason.UNAVAILABLE, withTimeout(10_000) { done.await() })
            assertEquals(null, unload(backend))
        }

    @Test
    fun failedCleanupQuarantinesSessionUntilSuccessfulUnloadRetry() =
        runBlocking {
            val closeAttempts = Counter()
            val runtime = FakeRuntime(FakeRun(close = { if (closeAttempts.increment() <= 2) error("private native diagnostic") }))
            val backend = IosOnnxEmbeddingBackend(runtime, Dispatchers.Default)
            assertEquals(null, load(backend, configuration("/fixture")))
            val done = CompletableDeferred<FailureReason?>()
            backend.embed(input(), terminal(done))
            assertEquals(FailureReason.PROTOCOL_VIOLATION, withTimeout(10_000) { done.await() })
            assertEquals(FailureReason.UNAVAILABLE, unload(backend))
            assertEquals(0, runtime.sessionCloses.value)
            assertEquals(null, unload(backend))
            assertEquals(1, runtime.sessionCloses.value)
        }

    @Test
    fun cancelledInitializationDisposesNewSessionBeforeTerminalCallback() =
        runBlocking {
            val entered = Gate()
            val release = Gate()
            val runtime =
                FakeRuntime(beforeOpen = {
                    entered.signal()
                    assertTrue(release.await())
                })
            val backend = IosOnnxEmbeddingBackend(runtime, Dispatchers.Default)
            val done = CompletableDeferred<FailureReason?>()
            val operation = backend.load(configuration("/fixture"), completion(done))
            try {
                assertTrue(entered.await())
                operation.cancel()
                assertFalse(done.isCompleted)
            } finally {
                release.signal()
            }
            assertEquals(FailureReason.UNAVAILABLE, withTimeout(10_000) { done.await() })
            assertEquals(1, runtime.sessionCloses.value)
            assertEquals(null, unload(backend))
            assertEquals(1, runtime.sessionCloses.value)
        }

    @Test
    fun invalidInputsNeverReachNativePrepareAndCallbacksCanStartNextOperation() =
        runBlocking {
            val prepares = Counter()
            val backend = IosOnnxEmbeddingBackend(FakeRuntime(beforePrepare = { prepares.increment() }), Dispatchers.Default)
            assertEquals(null, load(backend, configuration("/fixture")))
            val done = CompletableDeferred<FailureReason?>()
            backend.embed(OnnxTokenInput(longArrayOf(2, 7, 3), longArrayOf(1, 1, 1), LongArray(3)), terminal(done))
            assertEquals(FailureReason.INVALID_REQUEST, withTimeout(10_000) { done.await() })
            assertEquals(0, prepares.value)
            val unloaded = CompletableDeferred<FailureReason?>()
            backend.embed(
                input(),
                object : OnnxEmbeddingCallback {
                    override fun onOutput(
                        values: FloatArray,
                        sequenceLength: Int,
                        dimensions: Int,
                    ) {
                        backend.unload(completion(unloaded))
                    }

                    override fun onFailure(reason: FailureReason) {
                        unloaded.complete(reason)
                    }
                },
            )
            assertEquals(null, withTimeout(10_000) { unloaded.await() })
        }
}

private fun fixture(name: String): String {
    val directory =
        checkNotNull(getenv("ONDEVICE_ONNX_FIXTURE_DIRECTORY")) {
            "Configure the authored ONNX fixture directory on the simulator test task"
        }.toKString()
    return "$directory/$name"
}

private suspend fun load(
    backend: OnnxEmbeddingBackend,
    model: OnnxEmbeddingModel,
): FailureReason? {
    val done = CompletableDeferred<FailureReason?>()
    backend.load(model, completion(done))
    // Cold native initialization is functional acceptance, not a latency benchmark.
    return withTimeout(30_000) { done.await() }
}

private suspend fun unload(backend: OnnxEmbeddingBackend): FailureReason? {
    val done = CompletableDeferred<FailureReason?>()
    backend.unload(completion(done))
    return withTimeout(10_000) { done.await() }
}

private suspend fun execute(
    backend: OnnxEmbeddingBackend,
    input: OnnxTokenInput,
): Output {
    val done = CompletableDeferred<Output>()
    backend.embed(
        input,
        object : OnnxEmbeddingCallback {
            override fun onOutput(
                values: FloatArray,
                sequenceLength: Int,
                dimensions: Int,
            ) {
                done.complete(Output(values, sequenceLength, dimensions))
            }

            override fun onFailure(reason: FailureReason) {
                done.completeExceptionally(AssertionError("Authored ONNX fixture failed: $reason"))
            }
        },
    )
    return withTimeout(10_000) { done.await() }
}

private fun completion(done: CompletableDeferred<FailureReason?>): OnnxCompletionCallback =
    object : OnnxCompletionCallback {
        override fun onSuccess() {
            done.complete(null)
        }

        override fun onFailure(reason: FailureReason) {
            done.complete(reason)
        }
    }

private fun terminal(done: CompletableDeferred<FailureReason?>): OnnxEmbeddingCallback =
    object : OnnxEmbeddingCallback {
        override fun onOutput(
            values: FloatArray,
            sequenceLength: Int,
            dimensions: Int,
        ) {
            done.complete(null)
        }

        override fun onFailure(reason: FailureReason) {
            done.complete(reason)
        }
    }

private class Output(
    val values: FloatArray,
    val sequence: Int,
    val dimensions: Int,
)

private class FakeRuntime(
    private val run: IosOnnxCpuRun = FakeRun(),
    private val beforeOpen: () -> Unit = {},
    private val beforePrepare: () -> Unit = {},
) : IosOnnxCpuRuntime {
    val sessionCloses = Counter()
    override val needsCleanup: Boolean get() = false

    override fun cleanup() = Unit

    override fun open(model: OnnxEmbeddingModel): IosOnnxCpuSession {
        beforeOpen()
        return object : IosOnnxCpuSession {
            override fun prepare(input: OnnxTokenInput): IosOnnxCpuRun {
                beforePrepare()
                return run
            }

            override fun close() {
                sessionCloses.increment()
            }
        }
    }
}

private class FakeRun(
    private val execute: () -> FloatArray = { FloatArray(6) { 1f } },
    private val terminate: () -> Unit = {},
    private val close: () -> Unit = {},
) : IosOnnxCpuRun {
    override fun execute(): FloatArray = execute.invoke()

    override fun terminate(): Unit = terminate.invoke()

    override fun close(): Unit = close.invoke()
}

private class Gate {
    private val semaphore = dispatch_semaphore_create(0)

    fun signal() {
        dispatch_semaphore_signal(semaphore)
    }

    fun await(): Boolean = dispatch_semaphore_wait(semaphore, dispatch_time(DISPATCH_TIME_NOW, 5_000_000_000)) == 0L
}

private class Counter {
    private val lock = NSLock()
    private var count = 0
    val value: Int get() {
        lock.lock()
        try {
            return count
        } finally {
            lock.unlock()
        }
    }

    fun increment(): Int {
        lock.lock()
        try {
            return ++count
        } finally {
            lock.unlock()
        }
    }
}

private fun input(): OnnxTokenInput = OnnxTokenInput(longArrayOf(2, 4, 3), longArrayOf(1, 1, 1), LongArray(3))

private val tokenizer = BertWordPieceTokenizer(WordPieceVocabulary(listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "hello", "query")))

private fun configuration(
    path: String,
    padded: Boolean = false,
    dimensions: Int = 2,
    tokenTypes: Boolean = true,
): OnnxEmbeddingModel =
    OnnxEmbeddingModel(
        path,
        "fixture",
        "authored-v1",
        dimensions,
        6,
        1_024,
        maxSequenceTokens = 4,
        padToMaximum = padded,
        tokenTypeIdsName = if (tokenTypes) "token_type_ids" else null,
    )
