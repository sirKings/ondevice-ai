package dev.ondevice.ai.sample

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.litert.AndroidLiteRtBackend
import dev.ondevice.ai.litert.LiteRtBackend
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtModelState
import dev.ondevice.ai.litert.LiteRtOperation
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.litert.LiteRtStreamCallback
import dev.ondevice.ai.resources.LocalInferenceResources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * One predeclared experiment on a release-derived, nondebuggable target. It measures real local
 * requests only; a passing provisional budget is not production energy, UI, RAG or matrix evidence.
 */
@RunWith(AndroidJUnit4::class)
class SampleQwenBenchmarkTest {
    @get:Rule
    val foregroundActivity = ActivityScenarioRule(AdvancedExamplesActivity::class.java)

    @Test(timeout = 420_000)
    fun sustainedRealQwenCpuMeetsProvisionalBudget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val transport = instrumentation.context
        val metrics = linkedMapOf<String, JsonElement>()
        val requests = mutableListOf<JsonArray>()
        val samples = mutableListOf<JsonArray>()
        val started = elapsed()
        var failureReason: BenchmarkFailureReason? = null
        val backend = BenchmarkObservedBackend(AndroidLiteRtBackend())
        var resources: LocalInferenceResources? = null
        var provider: LiteRtProvider? = null
        metrics["setupStage"] = JsonPrimitive("identity")
        metrics["assetPermissionReady"] = JsonPrimitive(false)
        metrics["assetPermissionProbeCount"] = JsonPrimitive(0)
        try {
            requireBenchmark(
                BuildConfig.TEST_HOST &&
                    context.packageName == BenchmarkProfile.HOST &&
                    transport.packageName == BenchmarkProfile.TEST,
                BenchmarkFailureReason.WRONG_TARGET,
            )
            val targetDebuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            val transportDebuggable = transport.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
            requireBenchmark(
                !targetDebuggable &&
                    transportDebuggable &&
                    context.packageManager.checkSignatures(context.packageName, transport.packageName) == PackageManager.SIGNATURE_MATCH,
                BenchmarkFailureReason.WRONG_BUILD,
            )
            metrics["targetDebuggable"] = JsonPrimitive(targetDebuggable)
            metrics["transportDebuggable"] = JsonPrimitive(transportDebuggable)
            metrics["modelId"] = JsonPrimitive(BenchmarkProfile.MODEL_ID)
            metrics["lockSha256"] = JsonPrimitive(BenchmarkProfile.LOCK_SHA256)
            metrics["runtimeVersion"] = JsonPrimitive("0.20.0")
            metrics["backend"] = JsonPrimitive("CPU")
            metrics["contextWindowTokens"] = JsonPrimitive(BenchmarkProfile.CONTEXT_TOKENS)
            metrics["requestedOutputTokens"] = JsonPrimitive(BenchmarkProfile.OUTPUT_TOKENS)
            metrics["resourceBudgetBytes"] = JsonPrimitive(BenchmarkProfile.RESIDENT_BYTES)
            metrics["thresholds"] = thresholds()
            metrics["warmupExcluded"] = JsonPrimitive(true)
            metrics["nativeUsageKnown"] = JsonPrimitive(false)
            metrics["pssScope"] = JsonPrimitive("sampled_process_snapshots_not_true_peak")
            metrics["rssScope"] = JsonPrimitive("process_lifetime_VmHWM_not_model_attributed")
            metrics["energyScope"] = JsonPrimitive("device_observations_not_model_attributed")
            for (field in listOf(
                "batteryEnergyQualified",
                "uiFrameTimingAssessed",
                "ragAssessed",
                "deviceMatrixAssessed",
                "productionPerformanceQualified",
            )) {
                metrics[field] = JsonPrimitive(false)
            }
            runBlocking(Dispatchers.Default) {
                // This 390-second limit is cooperative: native load/drain may outlive cancellation.
                // The host runner supplies a 480-second deadline and owned-target force-stop backstop.
                withTimeout(390_000) {
                    metrics["setupStage"] = JsonPrimitive("foreground")
                    awaitForeground()
                    metrics["setupStage"] = JsonPrimitive("asset_permission")
                    awaitAssetPermission(context, metrics)
                    val model =
                        withContext(Dispatchers.IO) {
                            try {
                                copyVerifiedAssets(context, transport, metrics)
                            } catch (_: SecurityException) {
                                throw BenchmarkFailure(BenchmarkFailureReason.ASSET_TRANSFER, BenchmarkFailureClass.SECURITY)
                            } catch (_: IOException) {
                                throw BenchmarkFailure(BenchmarkFailureReason.ASSET_TRANSFER, BenchmarkFailureClass.IO)
                            }
                        }
                    metrics["setupStage"] = JsonPrimitive("memory_preflight")
                    val memory = ActivityManager.MemoryInfo()
                    context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
                    metrics["memoryPreflight"] =
                        buildJsonObject {
                            put("availableBytes", memory.availMem)
                            put("totalBytes", memory.totalMem)
                            put("lowMemory", memory.lowMemory)
                            put("minimumAvailableBytes", BenchmarkProfile.MINIMUM_AVAILABLE_BYTES)
                        }
                    requireBenchmark(
                        !memory.lowMemory && memory.availMem >= BenchmarkProfile.MINIMUM_AVAILABLE_BYTES,
                        BenchmarkFailureReason.INSUFFICIENT_MEMORY,
                    )
                    requireBenchmark(thermalStatus(context) < THERMAL_ABORT_STATUS, BenchmarkFailureReason.THERMAL_LIMIT)
                    resources = LocalInferenceResources(BenchmarkProfile.RESIDENT_BYTES)
                    val loaded =
                        LiteRtProvider(
                            backend,
                            LiteRtModel(
                                model.path,
                                BenchmarkProfile.CONTEXT_TOKENS,
                                BenchmarkProfile.OUTPUT_TOKENS,
                                BenchmarkProfile.RESIDENT_BYTES,
                            ),
                            resources!!,
                            maximumResponseCharacters = 16_384,
                        )
                    provider = loaded
                    withThermalGuard(context) {
                        metrics["setupStage"] = JsonPrimitive("native_load")
                        requireBenchmark(
                            withTimeout(60_000) { loaded.load() } is InferenceResult.Success &&
                                loaded.state.value == LiteRtModelState.READY,
                            BenchmarkFailureReason.LOAD_FAILED,
                        )
                        metrics["setupStage"] = JsonPrimitive("warmup")
                        runRequest(loaded)
                        metrics["warmupRequests"] = JsonPrimitive(1)
                        metrics["setupStage"] = JsonPrimitive("measured")
                        measuredWork(context, loaded, requests, samples, metrics)
                        val firstVisible = requests.map { it[0].jsonPrimitive.long }
                        val completion = requests.map { it[1].jsonPrimitive.long }
                        metrics["firstVisibleP95Millis"] = JsonPrimitive(percentile95(firstVisible))
                        metrics["completionP95Millis"] = JsonPrimitive(percentile95(completion))
                        val rss = rssHighWaterBytes()
                        metrics["rssHighWaterBytes"] = JsonPrimitive(rss)
                        requireBenchmark(
                            percentile95(firstVisible) <= FIRST_VISIBLE_P95_MILLIS,
                            BenchmarkFailureReason.FIRST_VISIBLE_BUDGET,
                        )
                        requireBenchmark(
                            percentile95(completion) <= COMPLETION_P95_MILLIS,
                            BenchmarkFailureReason.COMPLETION_BUDGET,
                        )
                        requireBenchmark(rss <= RSS_HIGH_WATER_BYTES, BenchmarkFailureReason.RSS_BUDGET)
                    }
                }
            }
        } catch (failure: Throwable) {
            failureReason = safeReason(failure)
            metrics["failureClass"] = JsonPrimitive(safeFailureClass(failure))
        } finally {
            if (provider != null) {
                if (failureReason == null) metrics["setupStage"] = JsonPrimitive("cleanup")
                try {
                    runBlocking(Dispatchers.IO + NonCancellable) {
                        withTimeout(30_000) {
                            requireBenchmark(
                                provider!!.unload() is InferenceResult.Success &&
                                    provider!!.state.value == LiteRtModelState.UNLOADED &&
                                    resources!!.reservedBytes.value == 0L,
                                BenchmarkFailureReason.CLEANUP_FAILED,
                            )
                        }
                    }
                } catch (_: Throwable) {
                    failureReason = failureReason ?: BenchmarkFailureReason.CLEANUP_FAILED
                }
            }
            resources?.let { metrics["cleanupReservedBytes"] = JsonPrimitive(it.reservedBytes.value) }
            metrics["nativeStreamCalls"] = JsonPrimitive(backend.generations.size)
            metrics["lateNativeCallbacks"] = JsonPrimitive(backend.generations.sumOf { it.late.get() })
            metrics["nativeFailureCallbacks"] = JsonPrimitive(backend.generations.sumOf { it.failures.get() })
            if (backend.generations.any { it.terminals.get() != 1 || it.late.get() != 0 || it.failures.get() != 0 }) {
                failureReason = failureReason ?: BenchmarkFailureReason.NATIVE_PROTOCOL
            }
            if (failureReason == null && backend.generations.size != requests.size + 1) {
                failureReason = BenchmarkFailureReason.NATIVE_PROTOCOL
            }
            if (failureReason == null) {
                metrics["setupStage"] = JsonPrimitive("complete")
            } else if ("failureClass" !in metrics) {
                metrics["failureClass"] = JsonPrimitive("BENCHMARK_FAILURE")
            }
            metrics["requestColumns"] = strings("firstVisibleMillis", "completionMillis", "outputCharacters")
            metrics["requests"] = JsonArray(requests.toList())
            metrics["measuredRequestCount"] = JsonPrimitive(requests.size)
            metrics["sampleColumns"] =
                strings(
                    "elapsedMillis",
                    "thermalStatus",
                    "processPssKb",
                    "nativeHeapAllocatedBytes",
                    "batteryTemperatureTenthsC",
                    "batteryStatus",
                    "currentMicroamps",
                    "energyNanowattHours",
                )
            metrics["samples"] = JsonArray(samples.toList())
            metrics["maximumThermalStatus"] = JsonPrimitive(samples.maxOfOrNull { it[1].jsonPrimitive.int } ?: -1)
            metrics["durationMillis"] = JsonPrimitive(elapsed() - started)
            val receipt = report(metrics, failureReason)
            var encoded = receipt.toString()
            if (encoded.encodeToByteArray().size > MAX_RECEIPT_BYTES) {
                failureReason = BenchmarkFailureReason.RECEIPT_LIMIT
                encoded =
                    report(
                        mapOf(
                            "measuredRequestCount" to JsonPrimitive(requests.size),
                            "recordedSampleCount" to JsonPrimitive(samples.size),
                        ),
                        failureReason,
                    ).toString()
            }
            // A positive progress code is distinct from JUnit's one successful-test code (0).
            instrumentation.sendStatus(2, Bundle().apply { putString("qwenBenchmarkJson", encoded) })
        }
        failureReason?.let { throw BenchmarkFailure(it) }
    }

    private suspend fun awaitForeground() {
        withTimeout(20_000) {
            while (true) {
                var ready = false
                foregroundActivity.scenario.onActivity { activity ->
                    ready = !activity.isFinishing &&
                        activity.hasWindowFocus() &&
                        activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                }
                if (ready) return@withTimeout
                delay(25)
            }
        }
    }

    private suspend fun awaitAssetPermission(
        context: Context,
        metrics: MutableMap<String, JsonElement>,
    ) {
        // The TEST package declares this signature permission before HOST installation.
        // No transient URI grant or foreground Activity handoff is involved.
        val granted =
            withTimeoutOrNull(5_000) {
                var ready = false
                while (!ready) {
                    val probes = metrics.getValue("assetPermissionProbeCount").jsonPrimitive.int + 1
                    metrics["assetPermissionProbeCount"] = JsonPrimitive(probes)
                    ready = context.checkSelfPermission(BenchmarkProfile.READ_PERMISSION) == PackageManager.PERMISSION_GRANTED
                    if (!ready) delay(50)
                }
                true
            } ?: false
        metrics["assetPermissionReady"] = JsonPrimitive(granted)
        requireBenchmark(granted, BenchmarkFailureReason.ASSET_TRANSFER)
    }

    private fun assetUri(name: String): Uri =
        Uri
            .Builder()
            .scheme("content")
            .authority(BenchmarkProfile.AUTHORITY)
            .appendPath("weights")
            .appendPath(name)
            .build()

    private suspend fun <T> withThermalGuard(
        context: Context,
        block: suspend () -> T,
    ): T =
        coroutineScope {
            val guard =
                launch(Dispatchers.IO) {
                    while (isActive) {
                        requireBenchmark(thermalStatus(context) < THERMAL_ABORT_STATUS, BenchmarkFailureReason.THERMAL_LIMIT)
                        delay(1_000)
                    }
                }
            try {
                block()
            } finally {
                // This abort-only watcher spans load, warmup and measured work. Its checks do not
                // become measured samples, requests, or an additional latency/energy qualification.
                withContext(NonCancellable) { guard.cancelAndJoin() }
            }
        }

    private suspend fun measuredWork(
        context: Context,
        provider: LiteRtProvider,
        requests: MutableList<JsonArray>,
        samples: MutableList<JsonArray>,
        metrics: MutableMap<String, JsonElement>,
    ) = coroutineScope {
        val started = elapsed()
        val sampler =
            launch(Dispatchers.IO) {
                var next = started
                while (isActive) {
                    requireBenchmark(samples.size < MAX_SAMPLES, BenchmarkFailureReason.RECORD_LIMIT)
                    val sample = sample(context, elapsed() - started)
                    samples += sample
                    requireBenchmark(sample[1].jsonPrimitive.int < THERMAL_ABORT_STATUS, BenchmarkFailureReason.THERMAL_LIMIT)
                    next += 1_000
                    delay(maxOf(1, next - elapsed()))
                }
            }
        try {
            while (elapsed() - started < STEADY_MILLIS || requests.size < MINIMUM_REQUESTS) {
                requireBenchmark(requests.size < MAX_REQUESTS, BenchmarkFailureReason.RECORD_LIMIT)
                requests += runRequest(provider)
                val rss = rssHighWaterBytes()
                metrics["rssHighWaterBytes"] = JsonPrimitive(rss)
                requireBenchmark(rss <= RSS_HIGH_WATER_BYTES, BenchmarkFailureReason.RSS_BUDGET)
            }
        } finally {
            withContext(NonCancellable) {
                sampler.cancelAndJoin()
                metrics["measuredDurationMillis"] = JsonPrimitive(elapsed() - started)
            }
        }
        requireBenchmark(
            requests.size >= MINIMUM_REQUESTS && elapsed() - started >= STEADY_MILLIS,
            BenchmarkFailureReason.WORKLOAD_INCOMPLETE,
        )
    }

    private suspend fun runRequest(provider: LiteRtProvider): JsonArray =
        withTimeoutOrNull(PER_REQUEST_MILLIS) {
            val started = elapsed()
            var firstVisible = -1L
            var characters = 0
            var terminals = 0
            var visible = false
            provider.stream(GenerationRequest(PROMPT, BenchmarkProfile.OUTPUT_TOKENS)).collect { event ->
                when (event) {
                    is ProviderEvent.TextDelta -> {
                        characters += event.text.length
                        if (!visible && event.text.isNotBlank()) {
                            visible = true
                            firstVisible = elapsed() - started
                        }
                    }
                    is ProviderEvent.Completed -> {
                        terminals++
                        requireBenchmark(event.usage.outputTokens == null, BenchmarkFailureReason.NATIVE_PROTOCOL)
                    }
                    is ProviderEvent.Failed, is ProviderEvent.TextSnapshot -> throw BenchmarkFailure(BenchmarkFailureReason.REQUEST_FAILED)
                }
            }
            requireBenchmark(terminals == 1 && visible && characters in 1..16_384, BenchmarkFailureReason.REQUEST_FAILED)
            JsonArray(listOf(JsonPrimitive(firstVisible), JsonPrimitive(elapsed() - started), JsonPrimitive(characters)))
        } ?: throw BenchmarkFailure(BenchmarkFailureReason.REQUEST_TIMEOUT)

    private suspend fun copyVerifiedAssets(
        context: Context,
        transport: Context,
        metrics: MutableMap<String, JsonElement>,
    ): File {
        metrics["setupStage"] = JsonPrimitive("asset_lock")
        val bytes = transport.assets.open("larger-model.lock.json").use { readBounded(it, 16_384) }
        requireBenchmark(digest(bytes) == BenchmarkProfile.LOCK_SHA256, BenchmarkFailureReason.LOCK_MISMATCH)
        val lock = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        val runtime = lock.getValue("runtime").jsonObject
        requireBenchmark(
            runtime.getValue("contextWindowTokens").jsonPrimitive.int == BenchmarkProfile.CONTEXT_TOKENS &&
                runtime.getValue("maxOutputTokens").jsonPrimitive.int == BenchmarkProfile.OUTPUT_TOKENS &&
                runtime.getValue("resourceBudgetBytes").jsonPrimitive.long == BenchmarkProfile.RESIDENT_BYTES,
            BenchmarkFailureReason.LOCK_MISMATCH,
        )
        val assets = lock.getValue("assets").jsonArray.map { it.jsonObject }
        requireBenchmark(assets.size == 4, BenchmarkFailureReason.LOCK_MISMATCH)
        val root = File(context.filesDir, "benchmark-models/${BenchmarkProfile.MODEL_ID}")
        requireBenchmark(
            (root.mkdirs() || root.isDirectory) &&
                !Files.isSymbolicLink(root.toPath()) &&
                !Files.isSymbolicLink(root.parentFile!!.toPath()),
            BenchmarkFailureReason.ASSET_TRANSFER,
        )
        val hashes = linkedMapOf<String, JsonElement>()
        metrics["setupStage"] = JsonPrimitive("asset_copy")
        for ((name, role) in BenchmarkProfile.ASSET_KEYS) {
            currentCoroutineContext().ensureActive()
            val asset = assets.single { it.getValue("path").jsonPrimitive.content == name }
            val size = asset.getValue("sizeBytes").jsonPrimitive.long
            val expected = asset.getValue("sha256").jsonPrimitive.content
            val uri = assetUri(name)
            val temporary = Files.createTempFile(root.toPath(), ".copy-", ".partial").toFile()
            val destination = File(root, name)
            try {
                val input = context.contentResolver.openInputStream(uri) ?: throw BenchmarkFailure(BenchmarkFailureReason.ASSET_TRANSFER)
                val actual =
                    input.use { source ->
                        FileOutputStream(temporary).use { output ->
                            val sha = hashAsset(source, size) { buffer, count -> output.write(buffer, 0, count) }
                            output.fd.sync()
                            sha
                        }
                    }
                requireBenchmark(actual == expected, BenchmarkFailureReason.ASSET_MISMATCH)
                requireBenchmark(!Files.isSymbolicLink(destination.toPath()), BenchmarkFailureReason.ASSET_MISMATCH)
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                requireBenchmark(
                    destination.length() == size && destination.inputStream().use { hashAsset(it, size) } == expected,
                    BenchmarkFailureReason.ASSET_MISMATCH,
                )
                hashes[role] = JsonPrimitive(expected)
            } finally {
                temporary.delete()
            }
        }
        metrics["verifiedAssetSha256"] = JsonObject(hashes)
        metrics["verifiedAssetCount"] = JsonPrimitive(hashes.size)
        return File(root, "model.litertlm")
    }

    private fun sample(
        context: Context,
        elapsed: Long,
    ): JsonArray {
        val status = thermalStatus(context)
        val memory = Debug.MemoryInfo()
        Debug.getMemoryInfo(memory)
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val manager = context.getSystemService(BatteryManager::class.java)
        val temperature = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it in -500..1_500 }
        val charging = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)?.takeIf { it in 1..5 }
        val current = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).takeIf { it != Int.MIN_VALUE }
        val energy = manager.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER).takeIf { it >= 0 }
        return JsonArray(
            listOf(
                JsonPrimitive(elapsed),
                JsonPrimitive(status),
                JsonPrimitive(memory.totalPss),
                JsonPrimitive(Debug.getNativeHeapAllocatedSize()),
                temperature?.let(::JsonPrimitive) ?: JsonNull,
                charging?.let(::JsonPrimitive) ?: JsonNull,
                current?.let(::JsonPrimitive) ?: JsonNull,
                energy?.let(::JsonPrimitive) ?: JsonNull,
            ),
        )
    }

    private fun thermalStatus(context: Context): Int {
        val status = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java).currentThermalStatus else -1
        requireBenchmark(status in 0..6, BenchmarkFailureReason.THERMAL_UNAVAILABLE)
        return status
    }

    private fun rssHighWaterBytes(): Long {
        val text = File("/proc/self/status").inputStream().use { readBounded(it, 65_536).decodeToString() }
        val value =
            Regex("(?m)^VmHWM:\\s+([0-9]+)\\s+kB\\s*$")
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.toLongOrNull()
                ?: throw BenchmarkFailure(BenchmarkFailureReason.RSS_UNAVAILABLE)
        requireBenchmark(value > 0 && value <= Long.MAX_VALUE / 1_024, BenchmarkFailureReason.RSS_UNAVAILABLE)
        return value * 1_024
    }

    private fun thresholds(): JsonObject =
        buildJsonObject {
            put("steadyDurationMillis", STEADY_MILLIS)
            put("minimumRequests", MINIMUM_REQUESTS)
            put("perRequestTimeoutMillis", PER_REQUEST_MILLIS)
            put("firstVisibleP95Millis", FIRST_VISIBLE_P95_MILLIS)
            put("completionP95Millis", COMPLETION_P95_MILLIS)
            put("rssHighWaterBytes", RSS_HIGH_WATER_BYTES)
            put("thermalAbortStatus", THERMAL_ABORT_STATUS)
            put("overallDeadlineMillis", 420_000)
        }

    private fun report(
        metrics: Map<String, JsonElement>,
        reason: BenchmarkFailureReason?,
    ): JsonObject =
        buildJsonObject {
            put("schemaVersion", 1)
            put("status", if (reason == null) "passed" else "failed")
            reason?.let { put("failureReason", it.name) }
            put("metrics", JsonObject(metrics))
        }

    private fun safeReason(failure: Throwable): BenchmarkFailureReason =
        when (failure) {
            is BenchmarkFailure -> failure.reason
            is TimeoutCancellationException -> BenchmarkFailureReason.DEADLINE_EXCEEDED
            else -> BenchmarkFailureReason.HARNESS_FAILURE
        }

    private fun safeFailureClass(failure: Throwable): String =
        (
            when (failure) {
                is BenchmarkFailure -> failure.safeClass ?: BenchmarkFailureClass.BENCHMARK_FAILURE
                is ClassCastException -> BenchmarkFailureClass.CLASS_CAST
                is SecurityException -> BenchmarkFailureClass.SECURITY
                is IOException -> BenchmarkFailureClass.IO
                is TimeoutCancellationException -> BenchmarkFailureClass.TIMEOUT
                is AssertionError -> BenchmarkFailureClass.ASSERTION
                else -> BenchmarkFailureClass.OTHER
            }
        ).name

    private fun percentile95(values: List<Long>): Long {
        requireBenchmark(values.isNotEmpty(), BenchmarkFailureReason.WORKLOAD_INCOMPLETE)
        return values.sorted()[((values.size * 95 + 99) / 100) - 1]
    }

    private fun strings(vararg fields: String) = JsonArray(fields.map(::JsonPrimitive))

    private fun readBounded(
        input: InputStream,
        maximum: Int,
    ): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4_096)
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, maximum + 1 - output.size()))
            if (count < 0) return output.toByteArray()
            requireBenchmark(count > 0 && output.size() + count <= maximum, BenchmarkFailureReason.ASSET_MISMATCH)
            output.write(buffer, 0, count)
        }
    }

    private suspend fun hashAsset(
        input: InputStream,
        size: Long,
        write: ((ByteArray, Int) -> Unit)? = null,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(262_144)
        var remaining = size
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
            if (count < 0) break
            requireBenchmark(count > 0 && count <= remaining, BenchmarkFailureReason.ASSET_MISMATCH)
            digest.update(buffer, 0, count)
            write?.invoke(buffer, count)
            remaining -= count
        }
        requireBenchmark(remaining == 0L, BenchmarkFailureReason.ASSET_MISMATCH)
        return hex(digest.digest())
    }

    private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private companion object {
        const val STEADY_MILLIS = 300_000L
        const val MINIMUM_REQUESTS = 20
        const val PER_REQUEST_MILLIS = 30_000L
        const val FIRST_VISIBLE_P95_MILLIS = 5_000L
        const val COMPLETION_P95_MILLIS = 10_000L
        const val RSS_HIGH_WATER_BYTES = 3_221_225_472L
        const val THERMAL_ABORT_STATUS = 3
        const val MAX_REQUESTS = 4_096
        const val MAX_SAMPLES = 421
        const val MAX_RECEIPT_BYTES = 196_608
        const val PROMPT = "Explain why leaves look green in one short sentence."

        fun elapsed(): Long = SystemClock.elapsedRealtime()
    }
}

private enum class BenchmarkFailureReason {
    WRONG_TARGET,
    WRONG_BUILD,
    LOCK_MISMATCH,
    ASSET_TRANSFER,
    ASSET_MISMATCH,
    INSUFFICIENT_MEMORY,
    THERMAL_UNAVAILABLE,
    THERMAL_LIMIT,
    LOAD_FAILED,
    REQUEST_FAILED,
    REQUEST_TIMEOUT,
    NATIVE_PROTOCOL,
    FIRST_VISIBLE_BUDGET,
    COMPLETION_BUDGET,
    RSS_UNAVAILABLE,
    RSS_BUDGET,
    WORKLOAD_INCOMPLETE,
    RECORD_LIMIT,
    RECEIPT_LIMIT,
    CLEANUP_FAILED,
    DEADLINE_EXCEEDED,
    HARNESS_FAILURE,
}

private class BenchmarkFailure(
    val reason: BenchmarkFailureReason,
    val safeClass: BenchmarkFailureClass? = null,
) : Exception(reason.name)

private enum class BenchmarkFailureClass {
    CLASS_CAST,
    SECURITY,
    IO,
    TIMEOUT,
    ASSERTION,
    BENCHMARK_FAILURE,
    OTHER,
}

private fun requireBenchmark(
    condition: Boolean,
    reason: BenchmarkFailureReason,
) {
    if (!condition) throw BenchmarkFailure(reason)
}

/** Observes actual callbacks without retaining their text or changing result/cancellation timing. */
private class BenchmarkObservedBackend(
    private val delegate: LiteRtBackend,
) : LiteRtBackend by delegate {
    val generations = CopyOnWriteArrayList<BenchmarkNativeGeneration>()

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation {
        val observed = BenchmarkNativeGeneration()
        generations += observed
        return delegate.stream(
            prompt,
            maxOutputTokens,
            object : LiteRtStreamCallback {
                override fun onDelta(text: String) {
                    if (observed.terminals.get() > 0) observed.late.incrementAndGet()
                    callback.onDelta(text)
                }

                override fun onCompleted(
                    inputTokens: Int,
                    outputTokens: Int,
                ) {
                    if (observed.terminals.incrementAndGet() > 1) observed.late.incrementAndGet()
                    callback.onCompleted(inputTokens, outputTokens)
                }

                override fun onFailure(reason: FailureReason) {
                    observed.failures.incrementAndGet()
                    if (observed.terminals.incrementAndGet() > 1) observed.late.incrementAndGet()
                    callback.onFailure(reason)
                }
            },
        )
    }
}

private class BenchmarkNativeGeneration {
    val terminals = AtomicInteger(0)
    val late = AtomicInteger(0)
    val failures = AtomicInteger(0)
}
