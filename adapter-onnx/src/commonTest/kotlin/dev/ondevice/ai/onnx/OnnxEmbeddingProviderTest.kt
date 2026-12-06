package dev.ondevice.ai.onnx

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class OnnxEmbeddingProviderTest {
    @Test
    fun explicitLifecycleIsLocalIdempotentAndReservesOnlyUntilSuccessfulUnload() =
        runTest {
            val backend = FakeBackend()
            val resources = LocalInferenceResources(10)
            val provider = provider(backend, resources, StandardTestDispatcher(testScheduler))
            assertEquals(ExecutionLocation.ON_DEVICE, provider.descriptor.location)
            assertIs<ProviderAvailability.Unavailable>(provider.status().availability)
            assertEquals(0, backend.loads)
            assertEquals(0L, resources.reservedBytes.value)
            assertIs<InferenceResult.Success<Unit>>(provider.load())
            provider.load()
            assertEquals(1, backend.loads)
            assertEquals(10L, resources.reservedBytes.value)
            assertEquals(OnnxModelState.READY, provider.state.value)
            assertEquals(ProviderAvailability.Available, provider.status().availability)
            provider.unload()
            provider.unload()
            assertEquals(1, backend.unloads)
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun maskedDoubleMeanIncludesSpecialTokensAndExcludesPaddingBeforeL2() =
        runTest {
            val backend = FakeBackend()
            val provider = provider(backend, LocalInferenceResources(10), StandardTestDispatcher(testScheduler), model(padded = true))
            provider.load()
            backend.output = floatArrayOf(2f, 1f, 4f, 1f, 3f, 1f, 99f, 99f)
            val vector = provider.embed(request("hello")).single()
            assertEquals(3.0 / sqrt(10.0), vector[0].toDouble(), 1e-6)
            assertEquals(1.0 / sqrt(10.0), vector[1].toDouble(), 1e-6)
            assertContentEquals(longArrayOf(2, 4, 3, 0), backend.inputs.single().ids())
            assertContentEquals(longArrayOf(1, 1, 1, 0), backend.inputs.single().mask())
            assertContentEquals(LongArray(4), backend.inputs.single().types())
        }

    @Test
    fun exactSequenceBudgetIncludesTaskPrefixAndBothSpecialTokensWithoutTruncation() =
        runTest {
            val backend = FakeBackend()
            val provider = provider(backend, LocalInferenceResources(10), StandardTestDispatcher(testScheduler), model(prefix = "query "))
            provider.load()
            provider.embed(request("hello", EmbeddingPurpose.DOCUMENT))
            assertContentEquals(longArrayOf(2, 4, 3), backend.inputs.single().ids())
            provider.embed(request("hello", EmbeddingPurpose.QUERY))
            assertContentEquals(longArrayOf(2, 5, 4, 3), backend.inputs.last().ids())
            val count = backend.inputs.size
            val failure = assertFailsWith<ProviderException> { provider.embed(request("hello hello", EmbeddingPurpose.QUERY)) }
            assertEquals(FailureReason.CONTEXT_EXCEEDED, failure.failure.reason)
            assertEquals(count, backend.inputs.size)
        }

    @Test
    fun unsupportedUnicodeAndBatchSizesFailBeforeNativeCalls() =
        runTest {
            val backend = FakeBackend()
            val provider = provider(backend, LocalInferenceResources(10), StandardTestDispatcher(testScheduler))
            assertEquals(FailureReason.UNAVAILABLE, assertFailsWith<ProviderException> { provider.embed(request("hello")) }.failure.reason)
            provider.load()
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> { provider.embed(request("café")) }.failure.reason,
            )
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> {
                    provider.embed(EmbeddingRequest(EmbeddingPurpose.DOCUMENT, listOf("hello", "hello")))
                }.failure.reason,
            )
            assertTrue(backend.inputs.isEmpty())
        }

    @Test
    fun rawCodePointCapacityFailsBeforeTokenizationOrNativeWork() =
        runTest {
            val backend = FakeBackend()
            val provider = provider(backend, LocalInferenceResources(10), StandardTestDispatcher(testScheduler), model(rawLimit = 3))
            provider.load()
            assertEquals(3, provider.status().maxInputCodePoints)
            assertEquals(
                FailureReason.CONTEXT_EXCEEDED,
                assertFailsWith<ProviderException> { provider.embed(request("hello")) }.failure.reason,
            )
            assertTrue(backend.inputs.isEmpty())
        }

    @Test
    fun profileBindsTokenOrderFormattingRuntimePoolingAndPadding() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val plain = provider(FakeBackend(), LocalInferenceResources(10), dispatcher)
            val prefixed = provider(FakeBackend(), LocalInferenceResources(10), dispatcher, model(prefix = "query "))
            val padded = provider(FakeBackend(), LocalInferenceResources(10), dispatcher, model(padded = true))
            assertNotEquals(plain.profile.queryFormatVersion, prefixed.profile.queryFormatVersion)
            assertEquals(plain.profile.documentFormatVersion, prefixed.profile.documentFormatVersion)
            assertNotEquals(plain.profile.preprocessingVersion, padded.profile.preprocessingVersion)
            assertEquals(64, plain.profile.preprocessingVersion.length)
            assertEquals("revision", plain.profile.modelRevision)
            assertFailsWith<IllegalArgumentException> {
                OnnxEmbeddingProvider(FakeBackend(), model(vocabularySize = 7), tokenizer, LocalInferenceResources(10))
            }
        }

    @Test
    fun memoryAdmissionFailureDoesNotInitializeBackend() =
        runTest {
            val backend = FakeBackend()
            val provider = provider(backend, LocalInferenceResources(9), StandardTestDispatcher(testScheduler))
            assertIs<InferenceResult.Failure>(provider.load())
            assertEquals(0, backend.loads)
            assertEquals(OnnxModelState.UNLOADED, provider.state.value)
        }

    @Test
    fun cancellingLoadBeforeExecutionAdmissionDoesNotWaitForAnUnrelatedModel() =
        runTest {
            val resources = LocalInferenceResources(10)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val occupied =
                launch {
                    resources.withExecution {
                        entered.complete(Unit)
                        release.await()
                    }
                }
            entered.await()
            val backend = FakeBackend()
            val provider = provider(backend, resources, StandardTestDispatcher(testScheduler))
            val loading = launch { provider.load() }
            runCurrent()
            try {
                assertEquals(0, backend.loads)
                loading.cancel()
                runCurrent()
                assertTrue(loading.isCompleted)
                assertEquals(0, backend.unloads)
                assertEquals(0L, resources.reservedBytes.value)
                assertEquals(OnnxModelState.UNLOADED, provider.state.value)
            } finally {
                release.complete(Unit)
                occupied.join()
                loading.cancelAndJoin()
            }
        }

    @Test
    fun failedLoadCleansUpAndFailedCleanupKeepsItsLeaseForAnExplicitRetry() =
        runTest {
            val backend =
                FakeBackend().apply {
                    loadFailure = FailureReason.INVALID_REQUEST
                    unloadFailure = FailureReason.UNAVAILABLE
                }
            val resources = LocalInferenceResources(10)
            val provider = provider(backend, resources, StandardTestDispatcher(testScheduler))
            assertIs<InferenceResult.Failure>(provider.load())
            assertEquals(OnnxModelState.CLEANUP_REQUIRED, provider.state.value)
            assertEquals(10L, resources.reservedBytes.value)
            assertIs<InferenceResult.Failure>(provider.load())
            assertEquals(1, backend.loads)
            backend.unloadFailure = null
            assertIs<InferenceResult.Success<Unit>>(provider.unload())
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun malformedNativeShapeRequiresCleanupWithoutPublishingAResult() =
        runTest {
            val backend = FakeBackend().apply { wrongShape = true }
            val provider = provider(backend, LocalInferenceResources(10), StandardTestDispatcher(testScheduler))
            provider.load()
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> { provider.embed(request("hello")) }.failure.reason,
            )
            assertEquals(OnnxModelState.CLEANUP_REQUIRED, provider.state.value)
            assertIs<ProviderAvailability.Unavailable>(provider.status().availability)
            provider.unload()
            assertEquals(OnnxModelState.UNLOADED, provider.state.value)
        }

    @Test
    fun zeroAndNonfiniteTensorsAreInvalidOutputEvenAtMaskedPositions() =
        runTest {
            val backend = FakeBackend()
            val provider = provider(backend, LocalInferenceResources(10), StandardTestDispatcher(testScheduler), model(padded = true))
            provider.load()
            for (values in listOf(
                FloatArray(8),
                FloatArray(8) { Float.NaN },
                floatArrayOf(1f, 1f, 1f, 1f, 1f, 1f, Float.POSITIVE_INFINITY, 0f),
            )) {
                backend.output = values
                assertEquals(
                    FailureReason.INVALID_OUTPUT,
                    assertFailsWith<ProviderException> { provider.embed(request("hello")) }.failure.reason,
                )
                assertEquals(OnnxModelState.READY, provider.state.value)
            }
        }

    @Test
    fun finiteFloatExtremesAreNormalizedWithoutFloatProductOverflowOrUnderflow() =
        runTest {
            val backend = FakeBackend()
            val provider = provider(backend, LocalInferenceResources(10), StandardTestDispatcher(testScheduler))
            provider.load()
            for (component in listOf(Float.MAX_VALUE, Float.MIN_VALUE)) {
                backend.output = floatArrayOf(component, 0f, component, 0f, component, 0f)
                val result = provider.embed(request("hello")).single()
                assertEquals(1f, result[0])
                assertEquals(0f, result[1])
            }
        }

    @Test
    fun cancellationWaitsForNativeDrainAndSerializesUnloadBehindIt() =
        runTest {
            val backend = FakeBackend().apply { holdRun = true }
            val resources = LocalInferenceResources(10)
            val provider = provider(backend, resources, StandardTestDispatcher(testScheduler))
            provider.load()
            var result: Any? = null
            val job = launch { result = provider.embed(request("hello")) }
            runCurrent()
            job.cancel()
            runCurrent()
            assertEquals(1, backend.cancels)
            assertFalse(job.isCompleted)
            val unloading = async { provider.unload() }
            runCurrent()
            assertEquals(0, backend.unloads)
            assertEquals(10L, resources.reservedBytes.value)
            backend.pending!!.onFailure(FailureReason.UNAVAILABLE)
            job.join()
            assertTrue(job.isCancelled)
            assertNull(result)
            assertIs<InferenceResult.Success<Unit>>(unloading.await())
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun cancelledLoadDrainsSuccessfulNativeInitializationThenUnloadsBeforeReleasingMemory() =
        runTest {
            val backend = FakeBackend().apply { holdLoad = true }
            val resources = LocalInferenceResources(10)
            val provider = provider(backend, resources, StandardTestDispatcher(testScheduler))
            val job = launch { provider.load() }
            runCurrent()
            job.cancel()
            runCurrent()
            assertFalse(job.isCompleted)
            backend.pendingLoad!!.onSuccess()
            job.join()
            assertEquals(1, backend.unloads)
            assertEquals(OnnxModelState.UNLOADED, provider.state.value)
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun unloadFailureRetainsReservationUntilExplicitRetry() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeBackend()
            val resources = LocalInferenceResources(10)
            val provider = provider(backend, resources, dispatcher)
            provider.load()
            provider.embed(request("hello"))
            backend.unloadFailure = FailureReason.UNAVAILABLE
            assertIs<InferenceResult.Failure>(provider.unload())
            assertEquals(10L, resources.reservedBytes.value)
            backend.unloadFailure = null
            provider.unload()
            assertEquals(0L, resources.reservedBytes.value)
        }

    @Test
    fun tokenInputsAreBoundedImmutableAndRequireContiguousAttentionAndOneSentence() {
        val ids = longArrayOf(2, 4, 3, 0)
        val input = OnnxTokenInput(ids, longArrayOf(1, 1, 1, 0), LongArray(4))
        ids[0] = 99
        input.ids()[0] = 88
        assertEquals(2L, input.ids()[0])
        assertEquals(3, input.activeTokenCount)
        assertFailsWith<IllegalArgumentException> { OnnxTokenInput(longArrayOf(1), longArrayOf(1), longArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> { OnnxTokenInput(longArrayOf(1, 2, 3), longArrayOf(1, 0, 1), LongArray(3)) }
        assertFailsWith<IllegalArgumentException> { OnnxTokenInput(longArrayOf(-1, 2), longArrayOf(1, 1), LongArray(2)) }
        assertFailsWith<IllegalArgumentException> { OnnxTokenInput(longArrayOf(1, 2), longArrayOf(1, 1), longArrayOf(0, 1)) }
        assertFailsWith<IllegalArgumentException> { model(path = "bad\u0000path") }
    }

    private fun provider(
        backend: FakeBackend,
        resources: LocalInferenceResources,
        dispatcher: CoroutineDispatcher,
        model: OnnxEmbeddingModel = model(),
    ): OnnxEmbeddingProvider = OnnxEmbeddingProvider(backend, model, tokenizer, resources, processingDispatcher = dispatcher)
}

private val tokenizer = BertWordPieceTokenizer(WordPieceVocabulary(listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "hello", "query")))

private fun request(
    text: String,
    purpose: EmbeddingPurpose = EmbeddingPurpose.DOCUMENT,
): EmbeddingRequest = EmbeddingRequest(purpose, listOf(text))

private fun model(
    padded: Boolean = false,
    prefix: String = "",
    rawLimit: Int = 8_192,
    vocabularySize: Int = 6,
    path: String = "/trusted/model.onnx",
): OnnxEmbeddingModel =
    OnnxEmbeddingModel(
        path,
        "fixture",
        "revision",
        2,
        vocabularySize,
        10,
        maxSequenceTokens = 4,
        padToMaximum = padded,
        queryPrefix = prefix,
        maxInputCodePoints = rawLimit,
    )

private class FakeBackend : OnnxEmbeddingBackend {
    var loads = 0
    var unloads = 0
    var cancels = 0
    var loadFailure: FailureReason? = null
    var unloadFailure: FailureReason? = null
    var holdRun = false
    var holdLoad = false
    var wrongShape = false
    var output: FloatArray? = null
    var pending: OnnxEmbeddingCallback? = null
    var pendingLoad: OnnxCompletionCallback? = null
    val inputs = mutableListOf<OnnxTokenInput>()

    override fun load(
        model: OnnxEmbeddingModel,
        completion: OnnxCompletionCallback,
    ): OnnxOperation {
        val callback = completion
        loads++
        pendingLoad = callback
        if (!holdLoad) {
            loadFailure?.let(callback::onFailure) ?: callback.onSuccess()
        }
        return operation()
    }

    override fun unload(completion: OnnxCompletionCallback): OnnxOperation {
        val callback = completion
        unloads++
        unloadFailure?.let(callback::onFailure) ?: callback.onSuccess()
        return operation()
    }

    override fun embed(
        input: OnnxTokenInput,
        callback: OnnxEmbeddingCallback,
    ): OnnxOperation {
        inputs += input
        pending = callback
        if (!holdRun) {
            callback.onOutput(
                output ?: FloatArray(input.sequenceLength * 2) {
                    if (it % 2 ==
                        0
                    ) {
                        input.ids()[it / 2].toFloat()
                    } else {
                        1f
                    }
                },
                input.sequenceLength,
                if (wrongShape) 3 else 2,
            )
        }
        return operation()
    }

    private fun operation(): OnnxOperation =
        object : OnnxOperation {
            override fun cancel() {
                cancels++
            }
        }
}
