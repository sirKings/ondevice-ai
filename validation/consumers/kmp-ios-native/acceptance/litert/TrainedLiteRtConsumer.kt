@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package consumer

import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaProperty
import dev.ondevice.ai.core.JsonSchemaValue
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.litert.LiteRtIosRuntimeNotices
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtModelState
import dev.ondevice.ai.litert.createIosLiteRtProvider
import dev.ondevice.ai.onnx.OnnxEmbeddingModel
import dev.ondevice.ai.onnx.OnnxModelState
import dev.ondevice.ai.onnx.createIosOnnxEmbeddingProvider
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.runtime.OnDeviceAi
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import kotlin.math.abs
import kotlin.math.sqrt

/** Opt-in CLI acceptance. The copied host runner verifies the full model SHA-256 before and after this call. */
public fun runTrainedLiteRtAcceptance(onnxModelPath: String, textModelPath: String): String =
    runBlocking {
        withTimeout(600_000) {
            verifyTrainedModel(textModelPath)
            val cache = TrainedCacheObservation(textModelPath)
            check(LiteRtIosRuntimeNotices.bundleManifestSha256 ==
                "c3eed0b04cfdd25ae353b63c775b35f5516f9bc83207ee2ee48db0c1a7463c5c")
            check(LiteRtIosRuntimeNotices.paths.size == 132)
            val residentBytes = 4_294_967_296L
            val resources = LocalInferenceResources(residentBytes + 1_024)
            val tokenizer = BertWordPieceTokenizer(
                WordPieceVocabulary(listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "hello", "query")),
            )
            val onnx = createIosOnnxEmbeddingProvider(
                OnnxEmbeddingModel(
                    path = onnxModelPath, id = "coexistence-authored-fixture", revision = "authored-v1",
                    dimensions = 2, vocabularySize = 6, estimatedResidentBytes = 1_024, maxSequenceTokens = 4,
                ),
                tokenizer,
                resources,
            )
            val litert = createIosLiteRtProvider(
                LiteRtModel(textModelPath, contextWindowTokens = 2_048, maxOutputTokens = 64,
                    estimatedResidentBytes = residentBytes),
                resources,
            )
            suspend fun verifyOnnx() {
                val vector = onnx.embed(EmbeddingRequest(EmbeddingPurpose.DOCUMENT, listOf("hello"))).single()
                check(vector.size == 2 && abs(vector[0] - 3 / sqrt(10.0)) < 1e-6 &&
                    abs(vector[1] - 1 / sqrt(10.0)) < 1e-6)
            }
            try {
                check(onnx.load() is InferenceResult.Success)
                verifyOnnx()
                check(litert.load() is InferenceResult.Success)
                cache.verifyLoaded()
                check(resources.reservedBytes.value == residentBytes + 1_024)
                initializeConsumerRuntime(litert)
                val normal = withTimeout(120_000) { OnDeviceAi.generate("Reply with the word Hello.", maxOutputTokens = 16) }
                check(normal is InferenceResult.Success && normal.value.text.isNotBlank())
                println("TRAINED_LITERT_NORMAL_PASS")
                val constraint = JsonOutputConstraint(
                    JsonSchemaValue.Object(listOf(JsonSchemaProperty("answer", JsonSchemaValue.String(listOf("ready"))))),
                )
                check(litert.checkConstraint(constraint) == ConstraintSupport.Supported)
                var text = ""
                var terminals = 0
                withTimeout(120_000) {
                    litert.stream(GenerationRequest("Respond with answer ready.", constraint, maxOutputTokens = 32)).collect { event ->
                        when (event) {
                            is ProviderEvent.TextDelta -> text += event.text
                            is ProviderEvent.TextSnapshot -> text = event.text
                            is ProviderEvent.Completed -> terminals++
                            is ProviderEvent.Failed -> error("Native JSON generation failed: ${event.failure.reason}")
                        }
                    }
                }
                val value = Json.parseToJsonElement(text).jsonObject
                check(terminals == 1 && value.keys == setOf("answer") && value.getValue("answer").jsonPrimitive.content == "ready")
                println("TRAINED_LITERT_NATIVE_JSON_PASS")
                coroutineScope {
                    val firstChunk = CompletableDeferred<Unit>()
                    val stream = launch {
                        litert.stream(GenerationRequest("Count from one to one hundred, writing every number.", maxOutputTokens = 64))
                            .collect { event ->
                                when (event) {
                                    is ProviderEvent.TextDelta -> if (event.text.isNotEmpty()) firstChunk.complete(Unit)
                                    is ProviderEvent.TextSnapshot -> if (event.text.isNotEmpty()) firstChunk.complete(Unit)
                                    is ProviderEvent.Failed -> error("Cancellation setup failed: ${event.failure.reason}")
                                    is ProviderEvent.Completed -> check(firstChunk.isCompleted)
                                }
                            }
                    }
                    try {
                        withTimeout(120_000) { firstChunk.await() }
                        check(stream.isActive) { "Generation ended before the cancellation check" }
                    } finally {
                        withContext(NonCancellable) { stream.cancelAndJoin() }
                    }
                }
                check(litert.state.value == LiteRtModelState.READY)
                check(resources.reservedBytes.value == residentBytes + 1_024)
                verifyOnnx()
                println("TRAINED_LITERT_CANCEL_DRAIN_ONNX_PASS")
                check(litert.unload() is InferenceResult.Success)
                check(resources.reservedBytes.value == 1_024L)
                check(litert.load() is InferenceResult.Success)
                cache.verifyLoaded(emitMarker = false)
                val reloaded = withTimeout(120_000) { OnDeviceAi.generate("Reply with Hello.", maxOutputTokens = 16) }
                check(reloaded is InferenceResult.Success && reloaded.value.text.isNotBlank())
                verifyOnnx()
                println("TRAINED_LITERT_RELOAD_PASS")
            } finally {
                withContext(NonCancellable) {
                    shutdownConsumerRuntime()
                    check(litert.unload() is InferenceResult.Success)
                    check(onnx.unload() is InferenceResult.Success)
                }
                cache.removeOwnedCacheAfterUnload()
            }
            check(litert.state.value == LiteRtModelState.UNLOADED && onnx.state.value == OnnxModelState.UNLOADED)
            check(resources.reservedBytes.value == 0L)
            "KMP_IOS_TRAINED_LITERT_ONNX_PASS"
        }
    }

private fun verifyTrainedModel(path: String) {
    check(FileSystem.SYSTEM.metadata(path.toPath()).size == 1_597_922_856L) { "Select the pinned external Qwen model" }
    println("TRAINED_QWEN_SIZE_PASS")
}

private class TrainedCacheObservation(modelPath: String) {
    private val model = modelPath.toPath()
    private val files = FileSystem.SYSTEM
    private val base = ((NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String)
        .toPath() / "OnDeviceAI" / "LiteRT")
    private val priorDirectories = directories()
    private val adjacentBefore = adjacentCaches()

    fun verifyLoaded(emitMarker: Boolean = true) {
        check(adjacentCaches() == adjacentBefore) { "The runtime changed a cache beside the installed model" }
        val owned = directories() - priorDirectories
        check(owned.size == 1) { "Expected one newly owned cache bucket under the app's Caches directory" }
        val directory = owned.single()
        check(directory.name.length == 64 && directory.name.all { it in "0123456789abcdef" })
        val cached = files.list(directory).filter { it.name.endsWith(".xnnpack_cache") }
        check(cached.isNotEmpty() && cached.all { files.metadata(it).isRegularFile && (files.metadata(it).size ?: 0) > 0 })
        if (emitMarker) println("TRAINED_LITERT_OWNED_CACHE_PASS")
    }

    fun removeOwnedCacheAfterUnload() {
        check(adjacentCaches() == adjacentBefore) { "The runtime changed a cache beside the installed model" }
        (directories() - priorDirectories).forEach { directory ->
            check(directory.parent == base && directory.name.length == 64)
            files.deleteRecursively(directory)
        }
        check(directories() == priorDirectories)
        println("TRAINED_LITERT_OWNED_CACHE_CLEANUP_PASS")
    }

    private fun directories(): Set<Path> = if (files.exists(base)) files.list(base).toSet() else emptySet()

    private fun adjacentCaches(): Map<String, Pair<Long?, Long?>> =
        files.list(checkNotNull(model.parent)).filter { it.name.startsWith(model.name) && it.name.endsWith(".xnnpack_cache") }
            .associate { path -> files.metadata(path).let { path.name to (it.size to it.lastModifiedAtMillis) } }
}
