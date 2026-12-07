package dev.ondevice.ai.sample

import android.app.ActivityManager
import android.os.Debug
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.litert.AndroidLiteRtBackend
import dev.ondevice.ai.litert.LiteRtCompletionCallback
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtModelState
import dev.ondevice.ai.litert.LiteRtOperation
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.litert.LiteRtStreamCallback
import dev.ondevice.ai.litert.LiteRtStructuredBackend
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.structured.StructuredAi
import dev.ondevice.ai.structured.StructuredGenerationMode
import dev.ondevice.ai.structured.StructuredGenerationOptions
import dev.ondevice.ai.structured.StructuredResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** A separate, fixed-profile experiment; it does not broaden the ordinary demo catalog. */
@RunWith(AndroidJUnit4::class)
class SampleLargerModelAcceptanceTest {
    @get:Rule
    val foregroundActivity = ActivityScenarioRule(AdvancedExamplesActivity::class.java)

    @Test(timeout = 720_000)
    fun realQwenModelStreamsConstrainsCancelsReloadsAndReleases() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val metrics = linkedMapOf<String, JsonElement>()
        val snapshots = linkedMapOf<String, JsonElement>()
        val started = now()
        var failureReason: LargerFailureReason? = null
        try {
            requireLarger(BuildConfig.TEST_HOST && context.packageName == TEST_HOST, LargerFailureReason.TEST_HOST_REQUIRED)
            runBlocking(Dispatchers.Default) {
                withTimeout(660_000) {
                    val app = context.applicationContext as SampleApplication
                    withTimeout(20_000) {
                        while (!app.foreground.isActive) delay(25)
                    }
                    requireLarger(app.foreground.isActive, LargerFailureReason.FOREGROUND_REQUIRED)
                    val lockBytes =
                        instrumentation.context.assets
                            .open("larger-model.lock.json")
                            .use(::readLock)
                    requireLarger(sha256(lockBytes) == LOCK_SHA256, LargerFailureReason.LOCK_MISMATCH)
                    val lock = Json.parseToJsonElement(lockBytes.decodeToString()).jsonObject
                    val runtime = lock.getValue("runtime").jsonObject
                    requireLarger(
                        lock.getValue("schemaVersion").jsonPrimitive.int == 1 &&
                            lock.getValue("id").jsonPrimitive.content == MODEL_ID &&
                            runtime.getValue("version").jsonPrimitive.content == "0.20.0" &&
                            runtime.getValue("backend").jsonPrimitive.content == "CPU" &&
                            runtime.getValue("contextWindowTokens").jsonPrimitive.int == CONTEXT_TOKENS &&
                            runtime.getValue("maxOutputTokens").jsonPrimitive.int == OUTPUT_TOKENS &&
                            runtime.getValue("estimatedResidentBytes").jsonPrimitive.long == RESIDENT_BYTES &&
                            runtime.getValue("resourceBudgetBytes").jsonPrimitive.long == RESIDENT_BYTES,
                        LargerFailureReason.LOCK_MISMATCH,
                    )
                    val directory = File(context.filesDir, "larger-model-validation/$MODEL_ID")
                    requireLarger(
                        directory.isDirectory &&
                            !Files.isSymbolicLink(directory.toPath()) &&
                            !Files.isSymbolicLink(directory.parentFile!!.toPath()),
                        LargerFailureReason.ASSET_MISMATCH,
                    )
                    val assets = lock.getValue("assets").jsonArray.map { it.jsonObject }
                    requireLarger(assets.size == ASSET_KEYS.size, LargerFailureReason.LOCK_MISMATCH)
                    val verified = linkedMapOf<String, JsonElement>()
                    for ((path, key) in ASSET_KEYS) {
                        val asset = assets.single { it.getValue("path").jsonPrimitive.content == path }
                        val file = File(directory, path)
                        val size = asset.getValue("sizeBytes").jsonPrimitive.long
                        val expected = asset.getValue("sha256").jsonPrimitive.content
                        requireLarger(
                            file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == size,
                            LargerFailureReason.ASSET_MISMATCH,
                        )
                        val actual = file.inputStream().use { hashAsset(it, size) }
                        requireLarger(actual == expected, LargerFailureReason.ASSET_MISMATCH)
                        verified[key] = JsonPrimitive(actual)
                    }
                    metrics["lockSha256"] = JsonPrimitive(LOCK_SHA256)
                    metrics["modelId"] = JsonPrimitive(MODEL_ID)
                    metrics["modelSha256"] = verified.getValue("model")
                    metrics["verifiedAssetSha256"] = JsonObject(verified)
                    metrics["verifiedAssetCount"] = JsonPrimitive(verified.size)
                    metrics["runtimeVersion"] = JsonPrimitive("0.20.0")
                    metrics["backend"] = JsonPrimitive("CPU")
                    metrics["contextWindowTokens"] = JsonPrimitive(CONTEXT_TOKENS)
                    metrics["requestedOutputTokens"] = JsonPrimitive(OUTPUT_TOKENS)
                    metrics["estimatedResidentBytes"] = JsonPrimitive(RESIDENT_BYTES)
                    metrics["resourceBudgetBytes"] = JsonPrimitive(RESIDENT_BYTES)
                    val memory = ActivityManager.MemoryInfo()
                    context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
                    metrics["memoryPreflight"] =
                        buildJsonObject {
                            put("availableBytes", memory.availMem)
                            put("totalBytes", memory.totalMem)
                            put("lowMemory", memory.lowMemory)
                            put("minimumAvailableBytes", MINIMUM_AVAILABLE_BYTES)
                        }
                    // The declared model reservation is admission accounting, not measured RAM.
                    // This prerequisite does not guarantee protection from an OS low-memory kill.
                    requireLarger(
                        !memory.lowMemory && memory.availMem >= MINIMUM_AVAILABLE_BYTES,
                        LargerFailureReason.INSUFFICIENT_MEMORY,
                    )
                    val resources = LocalInferenceResources(RESIDENT_BYTES)
                    val backend = ObservedLargerBackend(AndroidLiteRtBackend())
                    val provider =
                        LiteRtProvider(
                            backend,
                            LiteRtModel(File(directory, "model.litertlm").path, CONTEXT_TOKENS, OUTPUT_TOKENS, RESIDENT_BYTES),
                            resources,
                            maximumResponseCharacters = 16_384,
                        )

                    fun snapshot(name: String) {
                        snapshots[name] = memorySnapshot()
                        metrics["memorySnapshots"] = JsonObject(snapshots.toMap())
                    }
                    var primaryFailure: Throwable? = null
                    snapshot("beforeLoad")
                    try {
                        val loadStarted = now()
                        withTimeout(180_000) { requireLoad(provider.load()) }
                        metrics["loadMillis"] = JsonPrimitive(milliseconds(now() - loadStarted))
                        requireLarger(
                            provider.state.value == LiteRtModelState.READY &&
                                resources.reservedBytes.value == RESIDENT_BYTES,
                            LargerFailureReason.MODEL_LOAD_FAILED,
                        )
                        snapshot("afterLoad")
                        requireLoad(provider.load())
                        requireLarger(
                            backend.loadCalls.get() == 1 && resources.reservedBytes.value == RESIDENT_BYTES,
                            LargerFailureReason.MODEL_LOAD_FAILED,
                        )
                        metrics["idempotentLoadReservationUnchanged"] = JsonPrimitive(true)
                        val count = withTimeout(60_000) { provider.countTokens(GenerationRequest(TEXT_PROMPT, OUTPUT_TOKENS)) }
                        requireLarger(
                            count.tokens > 0 &&
                                count.tokens + OUTPUT_TOKENS < CONTEXT_TOKENS &&
                                count.accuracy == TokenAccuracy.ESTIMATED,
                            LargerFailureReason.TOKEN_COUNT_INVALID,
                        )
                        metrics["inputTokenCount"] = JsonPrimitive(count.tokens)
                        metrics["inputCountAccuracy"] = JsonPrimitive(count.accuracy.name)
                        val completed = withTimeout(120_000) { completeText(provider) }
                        metrics["completed"] = JsonPrimitive(true)
                        metrics["firstVisibleMillis"] = JsonPrimitive(completed.firstVisibleMillis)
                        metrics["generationMillis"] = JsonPrimitive(completed.durationMillis)
                        metrics["outputCharacters"] = JsonPrimitive(completed.characters)
                        metrics["nativeUsageKnown"] = JsonPrimitive(completed.outputTokens != null)
                        completed.outputTokens?.let { metrics["nativeOutputTokens"] = JsonPrimitive(it) }
                        snapshot("afterGeneration")
                        val result =
                            withTimeout(120_000) {
                                StructuredAi(listOf(provider)).generate<LargerReady>(
                                    "Return an object with a boolean field named ready.",
                                    options =
                                        StructuredGenerationOptions(
                                            mode = StructuredGenerationMode.NATIVE_REQUIRED,
                                            maxOutputTokens = OUTPUT_TOKENS,
                                            maxCorrectionAttempts = 0,
                                        ),
                                )
                            }
                        requireLarger(result is StructuredResult.Success, LargerFailureReason.STRUCTURED_VALIDATION_FAILED)
                        val response = (result as StructuredResult.Success).response
                        requireLarger(
                            !response.repaired &&
                                response.correctionAttempts == 0 &&
                                backend.generations.count { it.structured } == 1,
                            LargerFailureReason.STRUCTURED_VALIDATION_FAILED,
                        )
                        metrics["nativeRequiredTypedObjectValidated"] = JsonPrimitive(true)
                        metrics["structuredCorrections"] = JsonPrimitive(response.correctionAttempts)
                        metrics["structuredRepaired"] = JsonPrimitive(response.repaired)
                        metrics["nativeStructuredCalls"] = JsonPrimitive(backend.generations.count { it.structured })
                        withTimeout(120_000) { cancelVisibleAndJoin(provider, backend, metrics) }
                        withTimeout(120_000) { completeText(provider) }
                        metrics["realReuseCompleted"] = JsonPrimitive(true)
                        withTimeout(90_000) { requireUnload(provider.unload(), resources) }
                        withTimeout(180_000) { requireLoad(provider.load()) }
                        requireLarger(
                            provider.state.value == LiteRtModelState.READY &&
                                resources.reservedBytes.value == RESIDENT_BYTES,
                            LargerFailureReason.MODEL_LOAD_FAILED,
                        )
                        withTimeout(120_000) { completeText(provider) }
                        metrics["reloadCompleted"] = JsonPrimitive(true)
                    } catch (failure: Throwable) {
                        primaryFailure = failure
                        throw failure
                    } finally {
                        try {
                            withContext(NonCancellable) {
                                withTimeout(90_000) { requireUnload(provider.unload(), resources) }
                                metrics["cleanupReservedBytes"] = JsonPrimitive(resources.reservedBytes.value)
                                snapshot("afterUnload")
                            }
                        } catch (cleanup: Throwable) {
                            if (primaryFailure == null) throw LargerAcceptanceFailure(LargerFailureReason.CLEANUP_FAILED)
                        }
                    }
                    requireLarger(
                        backend.loadCalls.get() == 2 &&
                            backend.generations.all {
                                it.terminalCallbacks.get() == 1 && it.lateCallbacks.get() == 0
                            },
                        LargerFailureReason.GENERATION_FAILED,
                    )
                    metrics["nativeLoadCalls"] = JsonPrimitive(backend.loadCalls.get())
                    metrics["lateNativeCallbacks"] = JsonPrimitive(backend.generations.sumOf { it.lateCallbacks.get() })
                }
            }
        } catch (failure: Throwable) {
            failureReason =
                when (failure) {
                    is LargerAcceptanceFailure -> failure.reason
                    is TimeoutCancellationException -> LargerFailureReason.TIMEOUT
                    else -> LargerFailureReason.UNEXPECTED_HARNESS_FAILURE
                }
            throw LargerAcceptanceFailure(failureReason)
        } finally {
            metrics["durationMillis"] = JsonPrimitive(milliseconds(now() - started))
            val report =
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("status", if (failureReason == null) "passed" else "failed")
                    put("metrics", JsonObject(metrics))
                    failureReason?.let { put("failureReason", it.name) }
                }
            // Never write a receipt into an ordinary user application if this guard fails.
            if (BuildConfig.TEST_HOST && context.packageName == TEST_HOST) {
                val directory = File(context.filesDir, "sample-validation")
                requireLarger(directory.mkdirs() || directory.isDirectory, LargerFailureReason.UNEXPECTED_HARNESS_FAILURE)
                val target = AtomicFile(File(directory, "larger-model.json"))
                val output = target.startWrite()
                try {
                    output.write(report.toString().encodeToByteArray())
                    target.finishWrite(output)
                } catch (failure: Throwable) {
                    target.failWrite(output)
                    throw LargerAcceptanceFailure(LargerFailureReason.UNEXPECTED_HARNESS_FAILURE)
                }
            }
        }
    }

    private suspend fun completeText(provider: LiteRtProvider): CompletedLargerText {
        val started = now()
        var firstVisible = 0L
        val text = StringBuilder()
        var completed = 0
        var outputTokens: Int? = null
        provider.stream(GenerationRequest(TEXT_PROMPT, OUTPUT_TOKENS)).collect { event ->
            when (event) {
                is ProviderEvent.TextDelta -> {
                    text.append(event.text)
                    if (firstVisible == 0L && text.isNotBlank()) firstVisible = now()
                }
                is ProviderEvent.Completed -> {
                    completed++
                    outputTokens = event.usage.outputTokens
                }
                is ProviderEvent.TextSnapshot, is ProviderEvent.Failed -> throw LargerAcceptanceFailure(
                    LargerFailureReason.GENERATION_FAILED,
                )
            }
        }
        requireLarger(
            completed == 1 &&
                firstVisible > 0 &&
                text.isNotBlank() &&
                text.length <= 16_384 &&
                (outputTokens == null || outputTokens!! in 1..OUTPUT_TOKENS),
            LargerFailureReason.GENERATION_FAILED,
        )
        return CompletedLargerText(text.length, milliseconds(firstVisible - started), milliseconds(now() - started), outputTokens)
    }

    private suspend fun cancelVisibleAndJoin(
        provider: LiteRtProvider,
        backend: ObservedLargerBackend,
        metrics: MutableMap<String, JsonElement>,
    ) = coroutineScope {
        val before = backend.generations.size
        var visible = false
        var completed = false
        val owner =
            launch {
                provider.stream(GenerationRequest(CANCEL_PROMPT, OUTPUT_TOKENS)).collect { event ->
                    when (event) {
                        is ProviderEvent.TextDelta ->
                            if (event.text.isNotBlank()) {
                                visible = true
                                throw CancellationException("Explicit acceptance owner cancellation")
                            }
                        is ProviderEvent.Completed -> completed = true
                        is ProviderEvent.Failed, is ProviderEvent.TextSnapshot -> throw LargerAcceptanceFailure(
                            LargerFailureReason.CANCELLATION_NOT_ACKNOWLEDGED,
                        )
                    }
                }
            }
        owner.join()
        val joined = now()
        requireLarger(owner.isCancelled && visible && !completed, LargerFailureReason.CANCELLATION_NOT_ACKNOWLEDGED)
        val operation = backend.generations.drop(before).single()
        requireLarger(
            operation.visibleNanos > 0 &&
                operation.cancelCalls.get() == 1 &&
                operation.cancelNanos >= operation.visibleNanos &&
                operation.terminalNanos >= operation.cancelNanos &&
                operation.cancelNanos > 0 &&
                operation.terminalNanos <= joined &&
                operation.terminalCallbacks.get() == 1 &&
                !operation.completedNormally &&
                operation.failure == FailureReason.UNAVAILABLE,
            LargerFailureReason.CANCELLATION_NOT_ACKNOWLEDGED,
        )
        delay(100)
        requireLarger(
            operation.terminalCallbacks.get() == 1 && operation.lateCallbacks.get() == 0,
            LargerFailureReason.CANCELLATION_NOT_ACKNOWLEDGED,
        )
        metrics["activeVisibleCancellationAcknowledged"] = JsonPrimitive(true)
        metrics["nativeTerminalBeforeCollectorJoin"] = JsonPrimitive(true)
        metrics["nativeCancelToAcknowledgementMillis"] = JsonPrimitive((operation.terminalNanos - operation.cancelNanos) / 1_000_000.0)
    }

    private fun requireLoad(result: InferenceResult<Unit>) =
        requireLarger(result is InferenceResult.Success, LargerFailureReason.MODEL_LOAD_FAILED)

    private fun requireUnload(
        result: InferenceResult<Unit>,
        resources: LocalInferenceResources,
    ) = requireLarger(result is InferenceResult.Success && resources.reservedBytes.value == 0L, LargerFailureReason.CLEANUP_FAILED)

    private fun memorySnapshot(): JsonObject {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        return buildJsonObject {
            put("processPssKb", info.totalPss)
            put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
            put("scope", "process_snapshot_not_peak")
        }
    }

    private companion object {
        const val TEST_HOST = "dev.ondevice.ai.sample.testhost"
        const val MODEL_ID = "qwen2.5-1.5b-int8"
        const val LOCK_SHA256 = "cf599114d924655a4692272b5870fdf3706cb94a48697bcdac519bfd54f0c457"
        const val RESIDENT_BYTES = 4_294_967_296L
        const val MINIMUM_AVAILABLE_BYTES = 3_221_225_472L
        const val CONTEXT_TOKENS = 2048
        const val OUTPUT_TOKENS = 64
        const val TEXT_PROMPT = "Explain why leaves look green in one short sentence."
        const val CANCEL_PROMPT = "List twenty different vegetables with a short description of each."
        val ASSET_KEYS =
            linkedMapOf(
                "model.litertlm" to "model",
                "conversion-card.md" to "conversionCard",
                "upstream-card.md" to "upstreamCard",
                "LICENSE" to "license",
            )

        fun now(): Long = SystemClock.elapsedRealtimeNanos()

        fun milliseconds(nanos: Long): Long = nanos / 1_000_000

        fun readLock(input: InputStream): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4_096)
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size, 16_385 - output.size()))
                if (count < 0) return output.toByteArray()
                requireLarger(count > 0 && output.size() + count <= 16_384, LargerFailureReason.LOCK_MISMATCH)
                output.write(buffer, 0, count)
            }
        }

        fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun hashAsset(
            input: InputStream,
            size: Long,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(262_144)
            var remaining = size
            while (true) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
                if (count < 0) break
                requireLarger(count > 0 && count <= remaining, LargerFailureReason.ASSET_MISMATCH)
                digest.update(buffer, 0, count)
                remaining -= count
            }
            requireLarger(remaining == 0L, LargerFailureReason.ASSET_MISMATCH)
            return hex(digest.digest())
        }

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}

@Serializable
private data class LargerReady(
    val ready: Boolean,
)

private data class CompletedLargerText(
    val characters: Int,
    val firstVisibleMillis: Long,
    val durationMillis: Long,
    val outputTokens: Int?,
)

private enum class LargerFailureReason {
    TEST_HOST_REQUIRED,
    FOREGROUND_REQUIRED,
    LOCK_MISMATCH,
    ASSET_MISMATCH,
    INSUFFICIENT_MEMORY,
    MODEL_LOAD_FAILED,
    TOKEN_COUNT_INVALID,
    GENERATION_FAILED,
    STRUCTURED_VALIDATION_FAILED,
    CANCELLATION_NOT_ACKNOWLEDGED,
    CLEANUP_FAILED,
    TIMEOUT,
    UNEXPECTED_HARNESS_FAILURE,
}

private class LargerAcceptanceFailure(
    val reason: LargerFailureReason,
) : Exception(reason.name)

private fun requireLarger(
    condition: Boolean,
    reason: LargerFailureReason,
) {
    if (!condition) throw LargerAcceptanceFailure(reason)
}

/** Production native methods and callbacks are forwarded immediately without manufactured output. */
private class ObservedLargerBackend(
    private val delegate: LiteRtStructuredBackend,
) : LiteRtStructuredBackend by delegate {
    val loadCalls = AtomicInteger(0)
    val generations = CopyOnWriteArrayList<LargerNativeGeneration>()

    override fun load(
        model: LiteRtModel,
        callback: LiteRtCompletionCallback,
    ): LiteRtOperation {
        loadCalls.incrementAndGet()
        return delegate.load(model, callback)
    }

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation = observe(false, callback) { delegate.stream(prompt, maxOutputTokens, it) }

    override fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation = observe(true, callback) { delegate.streamStructured(prompt, schemaJson, maxOutputTokens, it) }

    private fun observe(
        structured: Boolean,
        callback: LiteRtStreamCallback,
        start: (LiteRtStreamCallback) -> LiteRtOperation,
    ): LiteRtOperation {
        val observed = LargerNativeGeneration(structured)
        generations += observed
        val operation =
            start(
                object : LiteRtStreamCallback {
                    override fun onDelta(text: String) {
                        if (observed.terminalCallbacks.get() > 0) observed.lateCallbacks.incrementAndGet()
                        if (observed.visibleNanos == 0L && text.isNotBlank()) observed.visibleNanos = SystemClock.elapsedRealtimeNanos()
                        callback.onDelta(text)
                    }

                    override fun onCompleted(
                        inputTokens: Int,
                        outputTokens: Int,
                    ) {
                        observed.completedNormally = true
                        terminal()
                        callback.onCompleted(inputTokens, outputTokens)
                    }

                    override fun onFailure(reason: FailureReason) {
                        observed.failure = reason
                        terminal()
                        callback.onFailure(reason)
                    }

                    private fun terminal() {
                        if (observed.terminalCallbacks.incrementAndGet() > 1) observed.lateCallbacks.incrementAndGet()
                        observed.terminalNanos = SystemClock.elapsedRealtimeNanos()
                    }
                },
            )
        return object : LiteRtOperation {
            override fun cancel() {
                observed.cancelCalls.incrementAndGet()
                observed.cancelNanos = SystemClock.elapsedRealtimeNanos()
                operation.cancel()
            }
        }
    }
}

private class LargerNativeGeneration(
    val structured: Boolean,
) {
    val terminalCallbacks = AtomicInteger(0)
    val lateCallbacks = AtomicInteger(0)
    val cancelCalls = AtomicInteger(0)

    @Volatile var visibleNanos = 0L

    @Volatile var cancelNanos = 0L

    @Volatile var terminalNanos = 0L

    @Volatile var completedNormally = false

    @Volatile var failure: FailureReason? = null
}
