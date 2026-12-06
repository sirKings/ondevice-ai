package dev.ondevice.ai.validation.embeddings

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderException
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
import dev.ondevice.ai.retrieval.ChunkingProfile
import dev.ondevice.ai.retrieval.DocumentId
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.retrieval.EmbeddingVector
import dev.ondevice.ai.retrieval.IndexId
import dev.ondevice.ai.retrieval.IndexSnapshot
import dev.ondevice.ai.retrieval.IndexingReport
import dev.ondevice.ai.retrieval.MemoryVectorStore
import dev.ondevice.ai.retrieval.OfflineRetriever
import dev.ondevice.ai.retrieval.RetrievalMatches
import dev.ondevice.ai.retrieval.RetrievalResult
import dev.ondevice.ai.retrieval.SourceDocument
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.WordPieceVocabulary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Explicit physical-device validation; inputs are only the pinned authored test corpus. */
@RunWith(AndroidJUnit4::class)
class DeviceEmbeddingAcceptanceTest {
    @Test(timeout = 180_000)
    fun goldenTokensAndNativeVectors() =
        phase("golden") { fixture, metrics ->
            var maximumError = 0.0
            var minimumCosine = Double.POSITIVE_INFINITY
            var maximumPaddingError = 0.0
            val unpadded = mutableMapOf<String, DoubleArray>()
            for (padded in listOf(false, true)) {
                withProvider(fixture, padded) { provider, _ ->
                    for (sample in fixture.cases) {
                        val actual = provider.embed(sample.request()).single()
                        val comparison = compareVector(sample, actual)
                        if (padded) {
                            val baseline = unpadded.getValue(sample.id)
                            val paddingError = baseline.indices.maxOf { abs(baseline[it] - actual[it].toDouble()) }
                            assertTrue(paddingError <= 1e-4, "Padding changes the vector for fixture ${sample.id}")
                            maximumPaddingError = maxOf(maximumPaddingError, paddingError)
                        } else {
                            unpadded[sample.id] = DoubleArray(DIMENSIONS) { actual[it].toDouble() }
                        }
                        maximumError = maxOf(maximumError, comparison.first)
                        minimumCosine = minOf(minimumCosine, comparison.second)
                    }
                    val overflow =
                        assertFailsWith<ProviderException> {
                            provider.embed(EmbeddingRequest(EmbeddingPurpose.QUERY, listOf(List(255) { "hello" }.joinToString(" "))))
                        }
                    assertEquals(FailureReason.CONTEXT_EXCEEDED, overflow.failure.reason)
                    val unicode =
                        assertFailsWith<ProviderException> {
                            provider.embed(EmbeddingRequest(EmbeddingPurpose.QUERY, listOf("caf\u00e9")))
                        }
                    assertEquals(FailureReason.INVALID_REQUEST, unicode.failure.reason)
                    assertEquals(OnnxModelState.READY, provider.state.value)
                    compareVector(fixture.cases.first(), provider.embed(fixture.cases.first().request()).single())
                }
            }
            metrics["casesPerPaddingMode"] = JsonPrimitive(fixture.cases.size)
            metrics["paddingModes"] = JsonArray(listOf(JsonPrimitive(false), JsonPrimitive(true)))
            metrics["maximumAbsoluteError"] = JsonPrimitive(maximumError)
            metrics["maximumPaddingAbsoluteError"] = JsonPrimitive(maximumPaddingError)
            metrics["minimumCosine"] = JsonPrimitive(minimumCosine)
            metrics["exactTokenIdsVerified"] = JsonPrimitive(true)
        }

    @Test(timeout = 180_000)
    fun realIndexingAndSemanticRetrieval() =
        phase("retrieval") { fixture, metrics ->
            val documents = fixture.cases.filter { it.role == "document" }
            val queries = fixture.cases.filter { it.role == "query" }
            withProvider(fixture) { provider, _ ->
                val retriever =
                    OfflineRetriever(
                        IndexId("physical-minilm-acceptance"),
                        MemoryVectorStore(),
                        provider,
                        ChunkingProfile(maxCodePoints = 256, overlapCodePoints = 0),
                    )
                assertIs<RetrievalResult.Success<IndexSnapshot>>(retriever.create())
                for (sample in documents) {
                    val source = SourceDocument(DocumentId(sample.id), "authored-v1", sample.text)
                    val indexed = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(source)).value
                    assertEquals(1, indexed.chunkCount)
                    assertEquals(1, indexed.embeddedChunkCount)
                    val repeated = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(source)).value
                    assertTrue(repeated.unchanged)
                    assertEquals(0, repeated.embeddedChunkCount)
                    assertEquals(indexed.snapshot.version, repeated.snapshot.version)
                }
                val matched =
                    queries.map { sample ->
                        val result = assertIs<RetrievalResult.Success<RetrievalMatches>>(retriever.retrieve(sample.text, limit = 4)).value
                        assertEquals(4, result.matches.size)
                        assertEquals(
                            sample.expectedDocumentId,
                            result.matches
                                .first()
                                .documentId.value,
                            sample.id,
                        )
                        JsonPrimitive(sample.id)
                    }
                metrics["matchedQueryIds"] = JsonArray(matched)
                metrics["documentCount"] = JsonPrimitive(documents.size)
                metrics["queryCount"] = JsonPrimitive(queries.size)
                metrics["unchangedDocumentsReused"] = JsonPrimitive(true)
                assertIs<RetrievalResult.Success<Unit>>(retriever.delete())
            }
        }

    @Test(timeout = 180_000)
    fun lifecycleRepeatabilityAndCancellationDrain() =
        phase("lifecycle") { fixture, metrics ->
            val resources = LocalInferenceResources(RESIDENT_BYTES)
            val backend = TracingBackend(AndroidOnnxEmbeddingBackend())
            val provider = newProvider(fixture, resources, backend, padded = false)
            try {
                repeat(3) {
                    assertIs<InferenceResult.Success<Unit>>(provider.load())
                    assertIs<InferenceResult.Success<Unit>>(provider.load())
                    compareVector(fixture.cases.first(), provider.embed(fixture.cases.first().request()).single())
                    confirmedUnload(provider, resources)
                }
                assertIs<InferenceResult.Success<Unit>>(provider.load())
                metrics["completedReloadCycles"] = JsonPrimitive(3)
                coroutineScope {
                    val held = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val holder =
                        launch(Dispatchers.Default) {
                            resources.withExecution {
                                held.complete(Unit)
                                release.await()
                            }
                        }
                    held.await()
                    val callsBefore = backend.embedCalls.get()
                    val started = CompletableDeferred<Unit>()
                    val queued =
                        launch(Dispatchers.Default) {
                            started.complete(Unit)
                            provider.embed(fixture.cases.first().request())
                        }
                    try {
                        started.await()
                        delay(20)
                        val cancellationStart = now()
                        withTimeout(5_000) { queued.cancelAndJoin() }
                        assertEquals(callsBefore, backend.embedCalls.get())
                        metrics["queuedCancellationJoinMs"] = JsonPrimitive(milliseconds(now() - cancellationStart))
                        metrics["queuedCancellationReachedBackend"] = JsonPrimitive(false)
                    } finally {
                        queued.cancel()
                        release.complete(Unit)
                        holder.join()
                    }
                }
                val capacity = fixture.cases.single { it.inputIds.size == MAX_TOKENS }
                val attempts = mutableListOf<JsonElement>()
                var observed = false
                for (attempt in 1..3) {
                    val probe = backend.arm()
                    coroutineScope {
                        val work = async(Dispatchers.Default) { provider.embed(capacity.request()) }
                        withTimeout(10_000) { probe.handleReturned.await() }
                        val cancellationStart = now()
                        withTimeout(10_000) { work.cancelAndJoin() }
                        val joined = now()
                        val stopped = probe.cancelNanos.get()
                        val terminal = probe.terminalNanos.get()
                        assertTrue(probe.terminal.isCompleted, "Native terminal acknowledgement must precede joined cancellation")
                        assertTrue(terminal > 0 && terminal <= joined)
                        observed = stopped > 0 && stopped < terminal
                        attempts +=
                            buildJsonObject {
                                put("attempt", attempt)
                                put("outcome", if (observed) "cancel-before-terminal-drained" else "inconclusive-completed-first")
                                put("cancelJoinMs", milliseconds(joined - cancellationStart))
                                if (observed) put("requestToTerminalMs", milliseconds(terminal - stopped))
                            }
                    }
                    assertEquals(OnnxModelState.READY, provider.state.value)
                    compareVector(fixture.cases.first(), provider.embed(fixture.cases.first().request()).single())
                    if (observed) break
                }
                metrics["nativeCancellationAttempts"] = JsonArray(attempts)
                metrics["cancelBeforeTerminalObserved"] = JsonPrimitive(observed)
                metrics["kernelEntryObserved"] = JsonPrimitive(false)
            } finally {
                withContext(NonCancellable) { confirmedUnload(provider, resources) }
            }
            metrics["reservedBytesAfterUnload"] = JsonPrimitive(resources.reservedBytes.value)
        }

    @Test(timeout = 180_000)
    fun observationalTimingAndProcessMemory() =
        phase("observations") { fixture, metrics ->
            val context = targetContext()
            metrics["measurementScope"] =
                JsonPrimitive(
                    "debug instrumentation observations; process snapshots; " +
                        "no peak or energy attribution",
                )
            metrics["residencyAdmissionEstimateBytes"] = JsonPrimitive(RESIDENT_BYTES)
            metrics["sessionLoadCacheState"] = JsonPrimitive("not controlled; prior phases and asset verification may warm SDK/file caches")
            metrics["environmentBefore"] = environment(context)
            val resources = LocalInferenceResources(RESIDENT_BYTES)
            val provider = newProvider(fixture, resources, AndroidOnnxEmbeddingBackend(), padded = false)
            metrics["beforeLoad"] = memory()
            try {
                val loadStart = now()
                assertIs<InferenceResult.Success<Unit>>(provider.load())
                metrics["loadMs"] = JsonPrimitive(milliseconds(now() - loadStart))
                metrics["afterLoad"] = memory()
                val query = fixture.cases.first { it.role == "query" }
                val capacity = fixture.cases.single { it.inputIds.size == MAX_TOKENS }
                for ((name, sample) in listOf("shortQuery" to query, "capacity256" to capacity)) {
                    repeat(2) { compareVector(sample, provider.embed(sample.request()).single()) }
                    val times =
                        List(10) {
                            val start = now()
                            val vector = provider.embed(sample.request()).single()
                            val elapsed = milliseconds(now() - start)
                            compareVector(sample, vector)
                            elapsed
                        }
                    metrics[name] =
                        buildJsonObject {
                            put("warmupCount", 2)
                            put("sequenceTokens", sample.inputIds.size)
                            put("samplesMs", JsonArray(times.map { JsonPrimitive(it) }))
                            put("minimumMs", times.min())
                            put("medianMs", times.sorted().let { (it[4] + it[5]) / 2 })
                            put("maximumMs", times.max())
                        }
                }
                metrics["afterEmbeddings"] = memory()
            } finally {
                val unloadStart = now()
                withContext(NonCancellable) { confirmedUnload(provider, resources) }
                metrics["unloadMs"] = JsonPrimitive(milliseconds(now() - unloadStart))
                metrics["afterUnload"] = memory()
                metrics["environmentAfter"] = environment(context)
            }
        }

    private fun phase(
        name: String,
        body: suspend (Fixture, MutableMap<String, JsonElement>) -> Unit,
    ) {
        val metrics = linkedMapOf<String, JsonElement>()
        var failure: Throwable? = null
        var corpusSha256: String? = null
        var referenceSha256: String? = null
        try {
            corpusSha256 = digest(assetBytes("corpus.json"))
            referenceSha256 = digest(assetBytes("reference.json"))
            runBlocking { withTimeout(165_000) { body(loadFixture(), metrics) } }
        } catch (problem: Throwable) {
            failure = problem
            throw problem
        } finally {
            val report =
                buildJsonObject {
                    put("schemaVersion", 1)
                    put("phase", name)
                    put("status", if (failure == null) "passed" else "failed")
                    put("device", device())
                    put("modelSha256", GRAPH_SHA)
                    put("runtimeVersion", "1.24.3")
                    put("corpusSha256", corpusSha256?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("referenceSha256", referenceSha256?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("metrics", JsonObject(metrics))
                    failure?.let { put("failureClass", it.javaClass.name) }
                }
            try {
                val directory = File(targetContext().filesDir, "embedding-validation")
                check(directory.isDirectory || directory.mkdirs())
                val target = AtomicFile(File(directory, "$name.json"))
                val stream = target.startWrite()
                try {
                    stream.write(report.toString().toByteArray(Charsets.UTF_8))
                    target.finishWrite(stream)
                } catch (problem: Throwable) {
                    target.failWrite(stream)
                    throw problem
                }
            } catch (reportFailure: Throwable) {
                if (failure != null) failure.addSuppressed(reportFailure) else throw reportFailure
            }
        }
    }
}

private const val DIMENSIONS = 384
private const val MAX_TOKENS = 256
private const val RESIDENT_BYTES = 268_435_456L
private const val REVISION = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41"
private const val GRAPH_SHA = "6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452"
private const val VOCAB_SHA = "07eced375cec144d27c900241f3e339478dec958f92fddbc551f295c992038a3"
private val expectedAssets =
    setOf(
        "README.md",
        "config.json",
        "sentence_bert_config.json",
        "1_Pooling/config.json",
        "tokenizer_config.json",
        "special_tokens_map.json",
        "vocab.txt",
        "tokenizer.json",
        "onnx/model.onnx",
    )

private class Fixture(
    val graph: File,
    val tokenizer: BertWordPieceTokenizer,
    val cases: List<Sample>,
)

private class Sample(
    val id: String,
    val role: String,
    val text: String,
    val inputIds: LongArray,
    val embedding: DoubleArray,
    val expectedDocumentId: String?,
) {
    fun request() = EmbeddingRequest(if (role == "document") EmbeddingPurpose.DOCUMENT else EmbeddingPurpose.QUERY, listOf(text))
}

private fun targetContext(): Context = InstrumentationRegistry.getInstrumentation().targetContext

private fun assetBytes(
    name: String,
    maximum: Int = 2_097_152,
): ByteArray =
    InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { source ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(65_536)
        var count = 0
        while (true) {
            val read = source.read(buffer)
            if (read < 0) break
            count += read
            check(count <= maximum) { "Fixture metadata exceeds bound" }
            output.write(buffer, 0, read)
        }
        output.toByteArray()
    }

private fun assetJson(name: String): JsonObject =
    Json.parseToJsonElement(assetBytes(name).decodeToString(throwOnInvalidSequence = true)).jsonObject

private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

private fun loadFixture(): Fixture {
    val lock = assetJson("assets.lock.json")
    val reference = assetJson("reference.json")
    val corpus = assetJson("corpus.json")
    assertEquals(1, lock.getValue("schemaVersion").jsonPrimitive.int)
    assertEquals(1, reference.getValue("schemaVersion").jsonPrimitive.int)
    assertEquals(1, corpus.getValue("schemaVersion").jsonPrimitive.int)
    assertEquals("sentence-transformers/all-MiniLM-L6-v2", lock.string("repository"))
    assertEquals(REVISION, lock.string("revision"))
    assertEquals("Apache-2.0", lock.string("license"))
    val entries = lock.getValue("files").jsonArray.map { it.jsonObject }
    assertEquals(expectedAssets.size, entries.size)
    assertEquals(expectedAssets, entries.map { it.string("path") }.toSet())
    val model = reference.getValue("model").jsonObject
    assertEquals(lock.string("repository"), model.string("repository"))
    assertEquals(REVISION, model.string("revision"))
    assertEquals(GRAPH_SHA, model.string("graphSha256"))
    assertEquals(VOCAB_SHA, model.string("vocabularySha256"))
    assertEquals(DIMENSIONS, model.getValue("dimensions").jsonPrimitive.int)
    assertEquals(MAX_TOKENS, model.getValue("maxSequenceTokens").jsonPrimitive.int)
    val oracle = reference.getValue("reference").jsonObject
    for ((key, value) in mapOf(
        "onnxRuntime" to "1.24.3",
        "tokenizers" to "0.23.3",
        "numpy" to "2.2.6",
        "pooling" to "masked-mean-double-l2-v1",
        "executionProvider" to "CPUExecutionProvider",
    )) {
        assertEquals(value, oracle.string(key))
    }
    assertEquals(1, oracle.getValue("intraOpThreads").jsonPrimitive.int)
    assertEquals(1, oracle.getValue("interOpThreads").jsonPrimitive.int)
    assertEquals(reference.string("corpusSha256"), digest(assetBytes("corpus.json")))
    val directory = File(targetContext().filesDir, "embedding-model")
    check(directory.isDirectory || directory.mkdirs())
    val graph = File(directory, "model.onnx")
    val cached = graph.isFile && graph.length() == 90_405_214L && graph.inputStream().use { digest(it) } == GRAPH_SHA
    var graphTemporary: File? = null
    try {
        for (entry in entries) {
            val name = entry.string("path")
            val size = entry.getValue("sizeBytes").jsonPrimitive.long
            val expected = entry.string("sha256")
            assertTrue(size in 1..104_857_600L)
            if (name == "onnx/model.onnx") {
                assertEquals(90_405_214L, size)
                assertEquals(GRAPH_SHA, expected)
            }
            if (name == "vocab.txt") {
                assertEquals(231_508L, size)
                assertEquals(VOCAB_SHA, expected)
            }
            val temporary =
                if (name == "onnx/model.onnx" &&
                    !cached
                ) {
                    File.createTempFile("verified-model-", ".tmp", directory).also { graphTemporary = it }
                } else {
                    null
                }
            InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { source ->
                val output = temporary?.let { FileOutputStream(it) }
                try {
                    val hash = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(65_536)
                    var total = 0L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        total += count
                        assertTrue(total <= size, "Asset exceeds pinned size: $name")
                        hash.update(buffer, 0, count)
                        output?.write(buffer, 0, count)
                    }
                    assertEquals(size, total, "Asset size differs: $name")
                    assertEquals(expected, hex(hash.digest()), "Asset hash differs: $name")
                    output?.fd?.sync()
                } finally {
                    output?.close()
                }
            }
        }
        graphTemporary?.let {
            check(it.renameTo(graph)) { "Could not atomically install verified model" }
            graphTemporary = null
        }
    } finally {
        graphTemporary?.delete()
    }
    val config = assetJson("sentence_bert_config.json")
    val pooling = assetJson("1_Pooling/config.json")
    assertEquals(MAX_TOKENS, config.getValue("max_seq_length").jsonPrimitive.int)
    assertEquals("true", pooling.getValue("pooling_mode_mean_tokens").jsonPrimitive.content)
    val rows =
        assetBytes("vocab.txt").decodeToString(throwOnInvalidSequence = true).split('\n').let {
            if (it.last().isEmpty()) it.dropLast(1) else it
        }
    val tokenizer = BertWordPieceTokenizer(WordPieceVocabulary(rows))
    assertEquals(30_522, tokenizer.vocabulary.tokenCount)
    val sources = corpus.getValue("cases").jsonArray.map { it.jsonObject }
    val cases =
        reference.getValue("cases").jsonArray.map { raw ->
            val sample = raw.jsonObject
            Sample(
                sample.string("id"),
                sample.string("role"),
                sample.string("text"),
                sample
                    .getValue("inputIds")
                    .jsonArray
                    .map {
                        it.jsonPrimitive.long
                    }.toLongArray(),
                sample
                    .getValue("embedding")
                    .jsonArray
                    .map {
                        it.jsonPrimitive.double
                    }.toDoubleArray(),
                sample["expectedDocumentId"]?.jsonPrimitive?.content,
            )
        }
    assertEquals(14, cases.size)
    assertEquals(cases.size, cases.map { it.id }.distinct().size)
    assertEquals(sources.size, cases.size)
    for ((source, sample) in sources.zip(cases)) {
        assertEquals(source.string("id"), sample.id)
        assertEquals(source.string("role"), sample.role)
        assertEquals(source.string("text"), sample.text)
        assertEquals(source["expectedDocumentId"]?.jsonPrimitive?.content, sample.expectedDocumentId)
        assertTrue(sample.role in setOf("document", "query", "probe"))
        assertTrue(sample.text.length in 1..8192 && sample.text.all { it == '\t' || it == '\r' || it == '\n' || it in ' '..'~' })
        assertTrue(tokenizer.encode(sample.text, MAX_TOKENS).contentEquals(sample.inputIds), "Token IDs differ for fixture ${sample.id}")
        assertEquals(DIMENSIONS, sample.embedding.size)
        assertTrue(sample.embedding.all { it.isFinite() })
    }
    val documents = cases.filter { it.role == "document" }.map { it.id }.toSet()
    assertEquals(4, documents.size)
    assertEquals(4, cases.count { it.role == "query" })
    assertTrue(cases.filter { it.role == "query" }.all { it.expectedDocumentId in documents })
    return Fixture(graph, tokenizer, cases)
}

private fun newProvider(
    fixture: Fixture,
    resources: LocalInferenceResources,
    backend: OnnxEmbeddingBackend,
    padded: Boolean,
) = OnnxEmbeddingProvider(
    backend,
    OnnxEmbeddingModel(
        fixture.graph.absolutePath,
        "all-MiniLM-L6-v2",
        GRAPH_SHA,
        DIMENSIONS,
        30_522,
        RESIDENT_BYTES,
        maxSequenceTokens = MAX_TOKENS,
        padToMaximum = padded,
    ),
    fixture.tokenizer,
    resources,
)

private suspend fun confirmedUnload(
    provider: OnnxEmbeddingProvider,
    resources: LocalInferenceResources,
) {
    assertIs<InferenceResult.Success<Unit>>(provider.unload())
    assertEquals(0L, resources.reservedBytes.value)
    assertEquals(OnnxModelState.UNLOADED, provider.state.value)
}

private suspend fun withProvider(
    fixture: Fixture,
    padded: Boolean = false,
    body: suspend (OnnxEmbeddingProvider, LocalInferenceResources) -> Unit,
) {
    val resources = LocalInferenceResources(RESIDENT_BYTES)
    val provider = newProvider(fixture, resources, AndroidOnnxEmbeddingBackend(), padded)
    try {
        assertIs<InferenceResult.Success<Unit>>(provider.load())
        assertEquals(RESIDENT_BYTES, resources.reservedBytes.value)
        body(provider, resources)
    } finally {
        withContext(NonCancellable) { confirmedUnload(provider, resources) }
    }
}

private fun compareVector(
    sample: Sample,
    vector: EmbeddingVector,
): Pair<Double, Double> {
    assertEquals(DIMENSIONS, vector.size)
    var maximum = 0.0
    var dot = 0.0
    var actualNorm = 0.0
    var expectedNorm = 0.0
    for (index in 0 until DIMENSIONS) {
        val actual = vector[index].toDouble()
        val expected = sample.embedding[index]
        assertTrue(actual.isFinite() && expected.isFinite(), sample.id)
        maximum = maxOf(maximum, abs(actual - expected))
        dot += actual * expected
        actualNorm += actual * actual
        expectedNorm += expected * expected
    }
    val cosine = dot / sqrt(actualNorm * expectedNorm)
    assertTrue(maximum <= 1e-4, "Vector component differs for fixture ${sample.id}")
    assertTrue(cosine >= 0.99999, "Vector cosine differs for fixture ${sample.id}")
    assertTrue(abs(sqrt(actualNorm) - 1) <= 1e-5 && abs(sqrt(expectedNorm) - 1) <= 1e-5, "Vector norm differs for fixture ${sample.id}")
    return maximum to cosine
}

private fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

private fun digest(source: InputStream): String {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65_536)
    while (true) {
        val read = source.read(buffer)
        if (read < 0) break
        hash.update(buffer, 0, read)
    }
    return hex(hash.digest())
}

private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

private fun now(): Long = SystemClock.elapsedRealtimeNanos()

private fun milliseconds(nanos: Long): Double = nanos / 1_000_000.0

private fun memory(): JsonObject {
    val info = Debug.MemoryInfo()
    Debug.getMemoryInfo(info)
    return buildJsonObject {
        put("totalPssKb", info.totalPss)
        put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
        put("scope", "process snapshot, not peak or model-attributed memory")
    }
}

private fun device(): JsonObject =
    buildJsonObject {
        put("manufacturer", Build.MANUFACTURER)
        put("model", Build.MODEL)
        put("sdk", Build.VERSION.SDK_INT)
        put("release", Build.VERSION.RELEASE)
        put("securityPatch", Build.VERSION.SECURITY_PATCH)
        put("abis", JsonArray(Build.SUPPORTED_ABIS.map { JsonPrimitive(it) }))
        put("pageSizeBytes", Os.sysconf(OsConstants._SC_PAGESIZE))
    }

private fun environment(context: Context): JsonObject {
    val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
    val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
    val thermal = if (Build.VERSION.SDK_INT >= 29) context.getSystemService(PowerManager::class.java)?.currentThermalStatus else null
    return buildJsonObject {
        put("batteryPercent", if (level >= 0 && scale > 0) JsonPrimitive(level * 100.0 / scale) else JsonNull)
        put("batteryStatus", battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)?.let { JsonPrimitive(it) } ?: JsonNull)
        put("pluggedCode", battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.let { JsonPrimitive(it) } ?: JsonNull)
        put("batteryTemperatureTenthsC", battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)?.let { JsonPrimitive(it) } ?: JsonNull)
        put("thermalStatus", thermal?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}

private class Probe {
    val handleReturned = CompletableDeferred<Unit>()
    val terminal = CompletableDeferred<Unit>()
    val cancelNanos = AtomicLong(0)
    val terminalNanos = AtomicLong(0)
}

private class TracingBackend(
    private val delegate: OnnxEmbeddingBackend,
) : OnnxEmbeddingBackend {
    val embedCalls = AtomicInteger(0)
    private val nextProbe = AtomicReference<Probe?>(null)

    fun arm(): Probe = Probe().also { check(nextProbe.compareAndSet(null, it)) }

    override fun load(
        model: OnnxEmbeddingModel,
        completion: OnnxCompletionCallback,
    ): OnnxOperation = delegate.load(model, completion)

    override fun unload(completion: OnnxCompletionCallback): OnnxOperation = delegate.unload(completion)

    override fun embed(
        input: OnnxTokenInput,
        callback: OnnxEmbeddingCallback,
    ): OnnxOperation {
        embedCalls.incrementAndGet()
        val probe = nextProbe.getAndSet(null)
        val operation =
            delegate.embed(
                input,
                object : OnnxEmbeddingCallback {
                    private fun terminal() {
                        probe?.terminalNanos?.compareAndSet(0, now())
                        probe?.terminal?.complete(Unit)
                    }

                    override fun onOutput(
                        values: FloatArray,
                        sequenceLength: Int,
                        dimensions: Int,
                    ) {
                        terminal()
                        callback.onOutput(values, sequenceLength, dimensions)
                    }

                    override fun onFailure(reason: FailureReason) {
                        terminal()
                        callback.onFailure(reason)
                    }
                },
            )
        val wrapped =
            object : OnnxOperation {
                override fun cancel() {
                    probe?.cancelNanos?.compareAndSet(0, now())
                    operation.cancel()
                }
            }
        probe?.handleReturned?.complete(Unit)
        return wrapped
    }
}
