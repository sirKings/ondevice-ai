package dev.ondevice.ai.sample

import android.os.SystemClock
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.litert.AndroidLiteRtBackend
import dev.ondevice.ai.litert.LiteRtBackend
import dev.ondevice.ai.litert.LiteRtCompletionCallback
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtModelState
import dev.ondevice.ai.litert.LiteRtOperation
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.litert.LiteRtStreamCallback
import dev.ondevice.ai.litert.LiteRtTokenCountCallback
import dev.ondevice.ai.onnx.AndroidOnnxEmbeddingBackend
import dev.ondevice.ai.onnx.OnnxCompletionCallback
import dev.ondevice.ai.onnx.OnnxEmbeddingBackend
import dev.ondevice.ai.onnx.OnnxEmbeddingCallback
import dev.ondevice.ai.onnx.OnnxEmbeddingModel
import dev.ondevice.ai.onnx.OnnxEmbeddingProvider
import dev.ondevice.ai.onnx.OnnxModelState
import dev.ondevice.ai.onnx.OnnxOperation
import dev.ondevice.ai.onnx.OnnxTokenInput
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.retrieval.EmbeddingVector
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Opt-in real-model ownership acceptance. Native wrappers only observe and immediately forward;
 * they never synthesize inference, delay callbacks, or replace a cancelled request with success.
 */
@RunWith(AndroidJUnit4::class)
class SampleConcurrencyAcceptanceTest {
    @get:Rule
    val foregroundActivity = ActivityScenarioRule(AdvancedExamplesActivity::class.java)

    @Test(timeout = 360_000)
    fun independentOwnersCancelQueueAndActiveTextWithoutLeakingResources() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(BuildConfig.TEST_HOST && context.packageName == TEST_PACKAGE) {
            "Concurrency acceptance requires the isolated automation application."
        }
        val metrics = linkedMapOf<String, JsonElement>()
        var status = "failed"
        var failureClass: String? = null
        val started = now()
        try {
            runBlocking(Dispatchers.Default) {
                withTimeout(300_000) {
                    val catalogBytes = context.assets.open("model-catalog.json").use { it.readBytes() }
                    val catalog = DemoModelCatalog.fromJson(catalogBytes.decodeToString())
                    metrics["catalogSha256"] = JsonPrimitive(sha256(catalogBytes))
                    metrics["modelAssetsSha256"] = buildJsonObject { catalog.assets.forEach { put(it.entry, it.sha256) } }
                    // Separate test-only files: neither the ordinary application nor its stores are touched.
                    val installer = ModelPackInstaller(File(context.filesDir, "sample-validation/concurrency-models"), catalog)
                    val importNeeded = catalog.assets.any { !installer.isInstalled(it.entry) }
                    if (importNeeded) installer.importPack { instrumentation.context.assets.open("demo-models-v1.zip") }
                    metrics["packImportRequired"] = JsonPrimitive(importNeeded)
                    val verified = catalog.assets.associate { it.entry to installer.verifyInstalled(it.entry) }
                    val resources = LocalInferenceResources(catalog.text.residentBytes + catalog.search.residentBytes, 1)
                    val trace = NativeTrace()
                    val text =
                        LiteRtProvider(
                            TracingTextBackend(AndroidLiteRtBackend(), trace),
                            LiteRtModel(
                                verified.getValue(catalog.text.asset).path,
                                catalog.text.contextTokens,
                                OUTPUT_TOKENS,
                                catalog.text.residentBytes,
                            ),
                            resources,
                            maximumResponseCharacters = 16_384,
                        )
                    val embedding =
                        OnnxEmbeddingProvider(
                            TracingEmbeddingBackend(AndroidOnnxEmbeddingBackend(), trace),
                            OnnxEmbeddingModel(
                                verified.getValue(catalog.search.graph).path,
                                "all-MiniLM-L6-v2",
                                catalog.assets.single { it.entry == catalog.search.graph }.sha256,
                                catalog.search.dimensions,
                                catalog.search.vocabularySize,
                                catalog.search.residentBytes,
                                maxSequenceTokens = catalog.search.maxTokens,
                            ),
                            BertWordPieceTokenizer(WordPieceVocabulary(verified.getValue(catalog.search.vocabulary).readLines())),
                            resources,
                        )
                    var primaryFailure: Throwable? = null
                    try {
                        assertIs<InferenceResult.Success<Unit>>(text.load())
                        assertIs<InferenceResult.Success<Unit>>(embedding.load())
                        assertEquals(LiteRtModelState.READY, text.state.value)
                        assertEquals(OnnxModelState.READY, embedding.state.value)
                        val reservation = catalog.text.residentBytes + catalog.search.residentBytes
                        assertEquals(reservation, resources.reservedBytes.value)
                        metrics["bothModelsReady"] = JsonPrimitive(true)
                        metrics["combinedReservedBytes"] = JsonPrimitive(reservation)
                        metrics["residentBudgetBytes"] = JsonPrimitive(resources.maxResidentBytes)
                        assertIs<InferenceResult.Success<Unit>>(text.load())
                        assertIs<InferenceResult.Success<Unit>>(embedding.load())
                        assertEquals(reservation, resources.reservedBytes.value)
                        metrics["idempotentLoadReservationUnchanged"] = JsonPrimitive(true)
                        metrics["requestedOutputTokens"] = JsonPrimitive(OUTPUT_TOKENS)
                        metrics["textRuntimeVersion"] = JsonPrimitive(catalog.text.runtimeVersion)
                        metrics["embeddingRuntimeVersion"] = JsonPrimitive(catalog.search.runtimeVersion)

                        rejectedOverloadPreservesOwners(text, embedding, resources, metrics)
                        withTimeout(90_000) { queuedCancellation(text, embedding, resources, trace, metrics) }
                        withTimeout(90_000) { activeCancellationAndReuse(text, embedding, trace, metrics) }
                        assertEquals(reservation, resources.reservedBytes.value)
                    } catch (failure: Throwable) {
                        primaryFailure = failure
                        throw failure
                    } finally {
                        // Both adapters must get their teardown attempt, even if one fails.
                        var cleanupFailure: Throwable? = null
                        withContext(NonCancellable) {
                            try {
                                assertIs<InferenceResult.Success<Unit>>(text.unload())
                            } catch (failure: Throwable) {
                                cleanupFailure = failure
                            }
                            try {
                                assertIs<InferenceResult.Success<Unit>>(embedding.unload())
                            } catch (failure: Throwable) {
                                cleanupFailure = cleanupFailure ?: failure
                            }
                            metrics["cleanupReservedBytes"] = JsonPrimitive(resources.reservedBytes.value)
                            if (cleanupFailure == null) {
                                assertEquals(0L, resources.reservedBytes.value)
                                assertEquals(LiteRtModelState.UNLOADED, text.state.value)
                                assertEquals(OnnxModelState.UNLOADED, embedding.state.value)
                                // Unload is idempotent, including shared resource accounting.
                                assertIs<InferenceResult.Success<Unit>>(text.unload())
                                assertIs<InferenceResult.Success<Unit>>(embedding.unload())
                                assertEquals(0L, resources.reservedBytes.value)
                            }
                        }
                        if (cleanupFailure != null && primaryFailure == null) throw cleanupFailure!!
                    }
                    trace.assertDrainedAndSerialized()
                    metrics["nativeMaximumConcurrentOperations"] = JsonPrimitive(trace.maximumActive())
                    metrics["safeSerializationObserved"] = JsonPrimitive(true)
                    metrics["actualParallelNativeExecutionObserved"] = JsonPrimitive(false)
                    metrics["generationNativeCalls"] = JsonPrimitive(trace.operations("text").size)
                    metrics["embeddingNativeCalls"] = JsonPrimitive(trace.operations("embedding").size)
                    metrics["lateNativeCallbacks"] = JsonPrimitive(trace.lateCallbacks())
                    metrics["independentRequestOwnersAssessed"] = JsonPrimitive(true)
                    metrics["uiLifecycleAssessed"] = JsonPrimitive(false)
                }
            }
            status = "passed"
        } catch (failure: Throwable) {
            failureClass = failure.javaClass.simpleName
            throw failure
        } finally {
            metrics["durationMillis"] = JsonPrimitive((now() - started) / 1_000_000)
            val report =
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("status", status)
                    put("metrics", JsonObject(metrics))
                    failureClass?.let { put("failureClass", it) }
                }
            val directory = File(context.filesDir, "sample-validation")
            check(directory.mkdirs() || directory.isDirectory)
            File(directory, "concurrency.json").writeText(report.toString())
        }
    }

    private suspend fun rejectedOverloadPreservesOwners(
        text: LiteRtProvider,
        embedding: OnnxEmbeddingProvider,
        resources: LocalInferenceResources,
        metrics: MutableMap<String, JsonElement>,
    ) {
        val reservation = resources.reservedBytes.value
        assertEquals(resources.maxResidentBytes, reservation)
        // A separate production backend is observed, never replaced by a scripted rejection.
        val backend = TracingTextBackend(AndroidLiteRtBackend(), NativeTrace())
        val rejected = LiteRtProvider(backend, text.model, resources)
        try {
            val failure = assertIs<InferenceResult.Failure>(rejected.load())
            val providerFailure = assertIs<InferenceFailure.Provider>(failure.error).failure
            // The public load result currently uses UNAVAILABLE for an exhausted reservation.
            assertEquals(FailureReason.UNAVAILABLE, providerFailure.reason)
            assertEquals(0, backend.loadCalls.get())
            assertEquals(LiteRtModelState.UNLOADED, rejected.state.value)
            assertEquals(reservation, resources.reservedBytes.value)
            assertEquals(LiteRtModelState.READY, text.state.value)
            assertEquals(OnnxModelState.READY, embedding.state.value)
            metrics["overloadRejectedWithoutNativeLoad"] = JsonPrimitive(true)
            metrics["rejectedProviderNativeLoadCalls"] = JsonPrimitive(backend.loadCalls.get())
            metrics["reservationsUnchangedAfterRejectedLoad"] = JsonPrimitive(true)
            metrics["overloadFailureReason"] = JsonPrimitive(providerFailure.reason.name)
        } finally {
            withContext(NonCancellable) {
                assertIs<InferenceResult.Success<Unit>>(rejected.unload())
                assertEquals(0, backend.loadCalls.get())
                assertEquals(reservation, resources.reservedBytes.value)
                assertEquals(LiteRtModelState.READY, text.state.value)
                assertEquals(OnnxModelState.READY, embedding.state.value)
                metrics["rejectedProviderUnloadPreservedOtherReservations"] = JsonPrimitive(true)
            }
        }
        // The following phases require actual generation and embeddings from the original owners.
    }

    private suspend fun queuedCancellation(
        text: LiteRtProvider,
        embedding: OnnxEmbeddingProvider,
        resources: LocalInferenceResources,
        trace: NativeTrace,
        metrics: MutableMap<String, JsonElement>,
    ) = coroutineScope {
        val admissionHeld = CompletableDeferred<Unit>()
        val releaseAdmission = CompletableDeferred<Unit>()
        val admission =
            launch(start = CoroutineStart.UNDISPATCHED) {
                resources.withExecution {
                    admissionHeld.complete(Unit)
                    releaseAdmission.await()
                }
            }
        admissionHeld.await()
        val nativeBefore = trace.operationCount()
        val cancelled =
            launch(start = CoroutineStart.UNDISPATCHED) {
                text.stream(GenerationRequest(QUEUED_CANCEL_PROMPT, OUTPUT_TOKENS)).collect {
                    error("An owner cancelled in admission must not receive an inference event.")
                }
            }
        val otherEmbedding = async(start = CoroutineStart.UNDISPATCHED) { validEmbedding(embedding) }
        val otherText = async(start = CoroutineStart.UNDISPATCHED) { completedText(text) }
        try {
            // The barrier is admission control only. No callback or generated result is held/faked.
            delay(100)
            assertTrue(cancelled.isActive && otherEmbedding.isActive && otherText.isActive)
            assertEquals(nativeBefore, trace.operationCount())
            cancelled.cancelAndJoin()
            assertTrue(cancelled.isCancelled)
            assertEquals(nativeBefore, trace.operationCount())
            metrics["concurrentQueuedOwnersObserved"] = JsonPrimitive(3)
            metrics["queuedOwnerCancelledBeforeNativeEntry"] = JsonPrimitive(true)
            metrics["queuedCancelledNativeCalls"] = JsonPrimitive(0)
        } finally {
            releaseAdmission.complete(Unit)
        }
        admission.join()
        otherEmbedding.await()
        val completed = otherText.await()
        metrics["unrelatedQueuedEmbeddingCompleted"] = JsonPrimitive(true)
        metrics["unrelatedQueuedTextCompleted"] = JsonPrimitive(true)
        metrics["queuedSurvivingTextCharacters"] = JsonPrimitive(completed)
    }

    private suspend fun activeCancellationAndReuse(
        text: LiteRtProvider,
        embedding: OnnxEmbeddingProvider,
        trace: NativeTrace,
        metrics: MutableMap<String, JsonElement>,
    ) = coroutineScope {
        val textCallsBefore = trace.operations("text").size
        val embeddingsBefore = trace.operations("embedding").size
        // A separate owner is started while the text owner is still collecting visible output.
        val unrelatedEmbedding = async(start = CoroutineStart.LAZY) { validEmbedding(embedding) }
        var visibleUpdates = 0
        var completedEvents = 0
        val textOwner =
            launch {
                text.stream(GenerationRequest(ACTIVE_CANCEL_PROMPT, OUTPUT_TOKENS)).collect { event ->
                    when (event) {
                        is ProviderEvent.TextDelta ->
                            if (event.text.isNotBlank()) {
                                visibleUpdates += 1
                                unrelatedEmbedding.start()
                                throw CancellationException("Explicit acceptance owner cancellation")
                            }
                        is ProviderEvent.Completed -> completedEvents += 1
                        is ProviderEvent.Failed -> error("Real text generation failed before visible cancellation.")
                        is ProviderEvent.TextSnapshot -> error("The Android LiteRT backend must emit deltas.")
                    }
                }
            }
        textOwner.join()
        val joinedNanos = now()
        assertTrue(textOwner.isCancelled, "The active text owner must accept cancellation, rather than finish first.")
        assertTrue(visibleUpdates > 0)
        assertEquals(0, completedEvents)
        val cancelled = trace.operations("text").drop(textCallsBefore).single()
        assertTrue(cancelled.visibleNanos > 0)
        assertEquals(1, cancelled.cancelCalls)
        assertTrue(cancelled.cancelNanos >= cancelled.visibleNanos)
        assertTrue(cancelled.terminalNanos >= cancelled.cancelNanos && cancelled.cancelNanos > 0)
        assertEquals(1, cancelled.terminalCallbacks)
        assertFalse(cancelled.completedNormally, "Native completion before cancellation is not active-cancel acceptance.")
        assertEquals(FailureReason.UNAVAILABLE, cancelled.failure)
        assertTrue(
            cancelled.terminalNanos in cancelled.cancelNanos..joinedNanos,
            "Joining cancellation must wait for native terminal acknowledgement.",
        )
        unrelatedEmbedding.await()
        val surviving = trace.operations("embedding").drop(embeddingsBefore).single()
        assertEquals(0, surviving.cancelCalls)
        assertTrue(surviving.completedNormally)
        assertTrue(surviving.startedNanos >= cancelled.terminalNanos)
        val nextCharacters = completedText(text)
        delay(100)
        assertEquals(1, cancelled.terminalCallbacks)
        assertEquals(0, cancelled.lateCallbacks)
        metrics["activeTextCancelledAfterVisibleOutput"] = JsonPrimitive(true)
        metrics["nativeCancellationAcknowledged"] = JsonPrimitive(true)
        metrics["activeTextTerminalCallbacks"] = JsonPrimitive(cancelled.terminalCallbacks)
        metrics["nativeCancelToAcknowledgementMillis"] = JsonPrimitive((cancelled.terminalNanos - cancelled.cancelNanos) / 1_000_000.0)
        metrics["unrelatedEmbeddingCompletedAfterActiveTextCancellation"] = JsonPrimitive(true)
        metrics["subsequentTextRequestCompleted"] = JsonPrimitive(true)
        metrics["subsequentTextCharacters"] = JsonPrimitive(nextCharacters)
    }

    private suspend fun completedText(provider: LiteRtProvider): Int {
        val text = StringBuilder()
        var completed = 0
        provider.stream(GenerationRequest(TEXT_PROMPT, OUTPUT_TOKENS)).collect { event ->
            when (event) {
                is ProviderEvent.TextDelta -> text.append(event.text)
                is ProviderEvent.TextSnapshot -> error("The Android LiteRT backend must emit deltas.")
                is ProviderEvent.Failed -> error("An unrelated real text request must complete successfully.")
                is ProviderEvent.Completed -> {
                    completed += 1
                    event.usage.outputTokens?.let { assertTrue(it <= OUTPUT_TOKENS) }
                }
            }
        }
        assertEquals(1, completed)
        assertTrue(text.isNotBlank() && text.length <= 16_384)
        return text.length
    }

    private suspend fun validEmbedding(provider: OnnxEmbeddingProvider) {
        val vector: EmbeddingVector = provider.embed(EmbeddingRequest(EmbeddingPurpose.QUERY, listOf(EMBEDDING_TEXT))).single()
        assertEquals(384, vector.size)
        var squaredNorm = 0.0
        for (index in 0 until vector.size) {
            assertTrue(vector[index].isFinite())
            squaredNorm += vector[index].toDouble() * vector[index]
        }
        assertTrue(abs(sqrt(squaredNorm) - 1.0) <= 1e-5)
    }

    private companion object {
        const val TEST_PACKAGE = "dev.ondevice.ai.sample.testhost"
        const val OUTPUT_TOKENS = 64
        const val TEXT_PROMPT = "Explain why leaves look green in one short sentence."
        const val QUEUED_CANCEL_PROMPT = "Name one ordinary vegetable."
        const val ACTIVE_CANCEL_PROMPT = "List twenty different vegetables with a short description of each."
        const val EMBEDDING_TEXT = "How can I repair a flat bicycle tire with a pump?"

        fun now(): Long = SystemClock.elapsedRealtimeNanos()

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}

/** Synchronized observations contain no prompt, generated text, model path or native diagnostics. */
private class NativeTrace {
    private val operations = mutableListOf<NativeObservation>()
    private var active = 0
    private var maximum = 0

    @Synchronized
    fun start(kind: String): NativeObservation {
        val operation = NativeObservation(kind, SystemClock.elapsedRealtimeNanos())
        operations += operation
        active += 1
        maximum = maxOf(maximum, active)
        return operation
    }

    @Synchronized
    fun terminal(
        operation: NativeObservation,
        completed: Boolean,
        failure: FailureReason? = null,
    ) {
        operation.terminalCallbacks += 1
        if (operation.terminalCallbacks > 1) {
            operation.lateCallbacks += 1
            return
        }
        operation.terminalNanos = SystemClock.elapsedRealtimeNanos()
        operation.completedNormally = completed
        operation.failure = failure
        active -= 1
    }

    @Synchronized
    fun delta(
        operation: NativeObservation,
        text: String,
    ) {
        if (operation.terminalCallbacks > 0) operation.lateCallbacks += 1
        if (operation.visibleNanos == 0L && text.isNotBlank()) operation.visibleNanos = SystemClock.elapsedRealtimeNanos()
    }

    @Synchronized
    fun cancel(operation: NativeObservation) {
        operation.cancelCalls += 1
        if (operation.cancelNanos == 0L) operation.cancelNanos = SystemClock.elapsedRealtimeNanos()
    }

    @Synchronized
    fun operations(kind: String): List<NativeObservation> = operations.filter { it.kind == kind }

    @Synchronized
    fun operationCount(): Int = operations.size

    @Synchronized
    fun maximumActive(): Int = maximum

    @Synchronized
    fun lateCallbacks(): Int = operations.sumOf { it.lateCallbacks }

    @Synchronized
    fun assertDrainedAndSerialized() {
        assertEquals(0, active)
        assertEquals(1, maximum)
        assertEquals(0, operations.sumOf { it.lateCallbacks })
        assertTrue(operations.isNotEmpty())
        operations.forEach { assertEquals(1, it.terminalCallbacks) }
    }
}

private class NativeObservation(
    val kind: String,
    val startedNanos: Long,
) {
    @Volatile var visibleNanos = 0L

    @Volatile var cancelNanos = 0L

    @Volatile var terminalNanos = 0L

    @Volatile var cancelCalls = 0

    @Volatile var terminalCallbacks = 0

    @Volatile var lateCallbacks = 0

    @Volatile var completedNormally = false

    @Volatile var failure: FailureReason? = null
}

private class TracingTextBackend(
    private val delegate: LiteRtBackend,
    private val trace: NativeTrace,
) : LiteRtBackend {
    val loadCalls = AtomicInteger(0)

    override fun load(
        model: LiteRtModel,
        callback: LiteRtCompletionCallback,
    ): LiteRtOperation {
        loadCalls.incrementAndGet()
        return delegate.load(model, callback)
    }

    override fun unload(callback: LiteRtCompletionCallback): LiteRtOperation = delegate.unload(callback)

    override fun countTokens(
        prompt: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation = delegate.countTokens(prompt, callback)

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation {
        val observed = trace.start("text")
        val operation =
            delegate.stream(
                prompt,
                maxOutputTokens,
                object : LiteRtStreamCallback {
                    override fun onDelta(text: String) {
                        trace.delta(observed, text)
                        callback.onDelta(text)
                    }

                    override fun onCompleted(
                        inputTokens: Int,
                        outputTokens: Int,
                    ) {
                        trace.terminal(observed, true)
                        callback.onCompleted(inputTokens, outputTokens)
                    }

                    override fun onFailure(reason: FailureReason) {
                        trace.terminal(observed, false, reason)
                        callback.onFailure(reason)
                    }
                },
            )
        return object : LiteRtOperation {
            override fun cancel() {
                trace.cancel(observed)
                operation.cancel()
            }
        }
    }
}

private class TracingEmbeddingBackend(
    private val delegate: OnnxEmbeddingBackend,
    private val trace: NativeTrace,
) : OnnxEmbeddingBackend {
    override fun load(
        model: OnnxEmbeddingModel,
        completion: OnnxCompletionCallback,
    ): OnnxOperation = delegate.load(model, completion)

    override fun unload(completion: OnnxCompletionCallback): OnnxOperation = delegate.unload(completion)

    override fun embed(
        input: OnnxTokenInput,
        callback: OnnxEmbeddingCallback,
    ): OnnxOperation {
        val observed = trace.start("embedding")
        val operation =
            delegate.embed(
                input,
                object : OnnxEmbeddingCallback {
                    override fun onOutput(
                        values: FloatArray,
                        sequenceLength: Int,
                        dimensions: Int,
                    ) {
                        trace.terminal(observed, true)
                        callback.onOutput(values, sequenceLength, dimensions)
                    }

                    override fun onFailure(reason: FailureReason) {
                        trace.terminal(observed, false, reason)
                        callback.onFailure(reason)
                    }
                },
            )
        return object : OnnxOperation {
            override fun cancel() {
                trace.cancel(observed)
                operation.cancel()
            }
        }
    }
}
