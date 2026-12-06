package dev.ondevice.ai.onnx

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AndroidOnnxEmbeddingBackendTest {
    @Test
    fun missingModelIsUnavailableAndDoesNotPoisonLaterInitialization() =
        runBlocking {
            val backend = AndroidOnnxEmbeddingBackend()
            val absent = Files.createTempFile("onnx-absent", ".onnx")
            Files.delete(absent)
            assertEquals(FailureReason.UNAVAILABLE, load(backend, configuration(absent.toString())))
            assertEquals(null, unload(backend))
            fixture("tokens.onnx") { path ->
                assertEquals(null, load(backend, configuration(path)))
                assertEquals(null, unload(backend))
            }
        }

    @Test
    fun realSdkRunsAuthoredGraphAndSharedProviderPoolsAndNormalizes() =
        runBlocking {
            fixture("tokens.onnx") { path ->
                val provider =
                    OnnxEmbeddingProvider(AndroidOnnxEmbeddingBackend(), configuration(path), tokenizer, LocalInferenceResources(1_024))
                assertIs<InferenceResult.Success<Unit>>(provider.load())
                try {
                    val output = provider.embed(EmbeddingRequest(EmbeddingPurpose.DOCUMENT, listOf("hello"))).single()
                    assertEquals(3 / sqrt(10.0), output[0].toDouble(), 1e-6)
                    assertEquals(1 / sqrt(10.0), output[1].toDouble(), 1e-6)
                } finally {
                    assertIs<InferenceResult.Success<Unit>>(provider.unload())
                }
            }
        }

    @Test
    fun realSdkSupportsModelsWithoutTokenTypeInputsOnlyWhenExplicitlyConfigured() =
        runBlocking {
            fixture("no-token-types.onnx") { path ->
                val backend = AndroidOnnxEmbeddingBackend()
                assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(path)))
                assertEquals(null, unload(backend))
                assertEquals(null, load(backend, configuration(path, tokenTypes = false)))
                assertContentEquals(floatArrayOf(2f, 1f, 4f, 1f, 3f, 1f), run(backend, input()).values)
                assertEquals(null, unload(backend))
            }
        }

    @Test
    fun realSdkFixedInputsRequireExplicitPaddingAndReturnTheCompleteTensor() =
        runBlocking {
            fixture("fixed-tokens.onnx") { path ->
                val backend = AndroidOnnxEmbeddingBackend()
                assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(path)))
                assertEquals(null, unload(backend))
                assertEquals(null, load(backend, configuration(path, padded = true)))
                val result = run(backend, OnnxTokenInput(longArrayOf(2, 4, 3, 0), longArrayOf(1, 1, 1, 0), LongArray(4)))
                assertContentEquals(floatArrayOf(2f, 1f, 4f, 1f, 3f, 1f, 0f, 0f), result.values)
                assertEquals(4, result.sequence)
                assertEquals(2, result.dimensions)
                assertEquals(null, unload(backend))
            }
        }

    @Test
    fun realSdkRejectsWrongInputOutputAndConfiguredDimensionsBeforeExecution() =
        runBlocking {
            for (name in listOf("float-input.onnx", "integer-output.onnx")) {
                fixture(name) { path ->
                    val backend = AndroidOnnxEmbeddingBackend()
                    assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(path)))
                    assertEquals(null, unload(backend))
                }
            }
            fixture("tokens.onnx") { path ->
                val backend = AndroidOnnxEmbeddingBackend()
                assertEquals(FailureReason.INVALID_REQUEST, load(backend, configuration(path, dimensions = 3)))
                assertEquals(null, unload(backend))
                assertEquals(null, load(backend, configuration(path)))
                assertEquals(null, unload(backend))
            }
        }

    @Test
    fun realSdkNonfiniteAndZeroOutputCannotBecomeAnEmbedding() =
        runBlocking {
            for (name in listOf("zero.onnx", "nan.onnx")) {
                fixture(name) { path ->
                    val provider =
                        OnnxEmbeddingProvider(AndroidOnnxEmbeddingBackend(), configuration(path), tokenizer, LocalInferenceResources(1_024))
                    assertIs<InferenceResult.Success<Unit>>(provider.load())
                    try {
                        val failure =
                            kotlin.test.assertFailsWith<dev.ondevice.ai.core.ProviderException> {
                                provider.embed(EmbeddingRequest(EmbeddingPurpose.QUERY, listOf("hello")))
                            }
                        assertEquals(FailureReason.INVALID_OUTPUT, failure.failure.reason)
                    } finally {
                        provider.unload()
                    }
                }
            }
        }

    @Test
    fun cancellationWaitsForBlockingRunBeforeTensorCleanupOrAnotherOperation() =
        runBlocking {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val closes = AtomicInteger()
            val stops = AtomicInteger()
            val fake =
                object : OnnxCpuRun {
                    override fun execute(): FloatArray {
                        started.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        return FloatArray(6) { 1f }
                    }

                    override fun terminate() {
                        stops.incrementAndGet()
                    }

                    override fun close() {
                        assertEquals(0L, release.count)
                        closes.incrementAndGet()
                    }
                }
            val runtime = FakeRuntime(fake)
            val backend = AndroidOnnxEmbeddingBackend(runtime, Dispatchers.IO)
            assertEquals(null, load(backend, configuration("/fixture")))
            val done = CompletableDeferred<FailureReason?>()
            val operation = backend.embed(input(), callback(done))
            try {
                withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
                operation.cancel()
                assertEquals(1, stops.get())
                assertFalse(done.isCompleted)
                assertEquals(0, closes.get())
                assertEquals(FailureReason.UNAVAILABLE, unload(backend))
            } finally {
                release.countDown()
            }
            assertEquals(FailureReason.UNAVAILABLE, withTimeout(10_000) { done.await() })
            assertEquals(1, closes.get())
            operation.cancel()
            assertEquals(1, stops.get())
            assertEquals(null, unload(backend))
            assertEquals(1, runtime.sessionCloses)
        }

    @Test
    fun cancellationCannotTouchRetiredRunOptionsWhileCleanupIsStillInProgress() =
        runBlocking {
            val closing = CountDownLatch(1)
            val release = CountDownLatch(1)
            val stops = AtomicInteger()
            val fake =
                object : OnnxCpuRun {
                    override fun execute(): FloatArray = FloatArray(6) { 1f }

                    override fun terminate() {
                        stops.incrementAndGet()
                    }

                    override fun close() {
                        closing.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
            val backend = AndroidOnnxEmbeddingBackend(FakeRuntime(fake), Dispatchers.IO)
            load(backend, configuration("/fixture"))
            val done = CompletableDeferred<FailureReason?>()
            val operation = backend.embed(input(), callback(done))
            try {
                withContext(Dispatchers.IO) { assertTrue(closing.await(5, TimeUnit.SECONDS)) }
                operation.cancel()
                assertEquals(0, stops.get())
                assertFalse(done.isCompleted)
            } finally {
                release.countDown()
            }
            withTimeout(10_000) { done.await() }
            assertEquals(null, unload(backend))
        }

    @Test
    fun failedRunCleanupQuarantinesTheSessionUntilSuccessfulUnloadRetry() =
        runBlocking {
            var failClose = true
            val fake =
                object : OnnxCpuRun {
                    override fun execute(): FloatArray = FloatArray(6) { 1f }

                    override fun terminate() = Unit

                    override fun close() {
                        if (failClose) throw IllegalStateException("fixture close")
                    }
                }
            val runtime = FakeRuntime(fake)
            val backend = AndroidOnnxEmbeddingBackend(runtime, Dispatchers.IO)
            load(backend, configuration("/fixture"))
            val done = CompletableDeferred<FailureReason?>()
            backend.embed(input(), callback(done))
            assertEquals(FailureReason.PROTOCOL_VIOLATION, withTimeout(10_000) { done.await() })
            assertEquals(FailureReason.UNAVAILABLE, unload(backend))
            assertEquals(0, runtime.sessionCloses)
            failClose = false
            assertEquals(null, unload(backend))
            assertEquals(1, runtime.sessionCloses)
        }

    private suspend fun load(
        backend: OnnxEmbeddingBackend,
        model: OnnxEmbeddingModel,
    ): FailureReason? {
        val done = CompletableDeferred<FailureReason?>()
        backend.load(model, completion(done))
        return withTimeout(10_000) { done.await() }
    }

    private suspend fun unload(backend: OnnxEmbeddingBackend): FailureReason? {
        val done = CompletableDeferred<FailureReason?>()
        backend.unload(completion(done))
        return withTimeout(10_000) { done.await() }
    }

    private suspend fun run(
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
                    done.completeExceptionally(AssertionError("Native fixture failed: $reason"))
                }
            },
        )
        return withTimeout(10_000) { done.await() }
    }

    private suspend fun fixture(
        name: String,
        block: suspend (String) -> Unit,
    ) {
        val path = Files.createTempFile("onnx-sdk-fixture", ".onnx")
        try {
            val bytes = checkNotNull(javaClass.classLoader!!.getResourceAsStream(name)).use { it.readBytes() }
            Files.write(path, bytes)
            block(path.toString())
        } finally {
            Files.deleteIfExists(path)
        }
    }
}

private class Output(
    val values: FloatArray,
    val sequence: Int,
    val dimensions: Int,
)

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

private fun completion(done: CompletableDeferred<FailureReason?>): OnnxCompletionCallback =
    object : OnnxCompletionCallback {
        override fun onSuccess() {
            done.complete(null)
        }

        override fun onFailure(reason: FailureReason) {
            done.complete(reason)
        }
    }

private fun callback(done: CompletableDeferred<FailureReason?>): OnnxEmbeddingCallback =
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

private class FakeRuntime(
    private val run: OnnxCpuRun,
) : OnnxCpuRuntime {
    var sessionCloses = 0
    override val needsCleanup = false

    override fun cleanup() = Unit

    override fun open(model: OnnxEmbeddingModel): OnnxCpuSession =
        object : OnnxCpuSession {
            override fun prepare(input: OnnxTokenInput): OnnxCpuRun = run

            override fun close() {
                sessionCloses++
            }
        }
}
