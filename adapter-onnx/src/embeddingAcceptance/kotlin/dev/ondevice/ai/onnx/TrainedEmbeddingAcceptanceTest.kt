package dev.ondevice.ai.onnx

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderException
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Explicit opt-in acceptance against verified local assets; no downloads or skipped tests. */
class TrainedEmbeddingAcceptanceTest {
    @Test(timeout = 90_000)
    fun nativeVectorsMatchIndependentReferenceWithAndWithoutPadding() =
        runBlocking {
            withTimeout(60_000) {
                val fixture = loadFixture()
                for (case in fixture.cases) {
                    val ids = fixture.tokenizer.encode(case.text, maxTokens = MAX_TOKENS)
                    assertTrue(ids.contentEquals(case.inputIds), "Token IDs differ for fixture ${case.id}")
                }
                assertTrue(fixture.cases.any { it.inputIds.size == MAX_TOKENS }, "The corpus must exercise the exact sequence boundary")
                for (padded in listOf(false, true)) {
                    withLoadedProvider(fixture, padded) { provider ->
                        for (case in fixture.cases) {
                            val actual = provider.embed(case.request()).single()
                            assertReferenceVector(case, actual)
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
                        assertReferenceVector(fixture.cases.first(), provider.embed(fixture.cases.first().request()).single())
                    }
                }
            }
        }

    @Test(timeout = 90_000)
    fun nativeEmbeddingsIndexAndRetrieveTheAuthoredSemanticCorpus() =
        runBlocking {
            withTimeout(60_000) {
                val fixture = loadFixture()
                val documents = fixture.cases.filter { it.role == "document" }
                val queries = fixture.cases.filter { it.role == "query" }
                assertEquals(4, documents.size)
                assertTrue(queries.isNotEmpty(), "The semantic corpus must include query cases")
                assertTrue(queries.all { query -> documents.any { it.id == query.expectedDocumentId } })
                withLoadedProvider(fixture, padded = false) { provider ->
                    val retriever =
                        OfflineRetriever(
                            IndexId("minilm-acceptance"),
                            MemoryVectorStore(),
                            provider,
                            ChunkingProfile(maxCodePoints = 256, overlapCodePoints = 0),
                        )
                    assertIs<RetrievalResult.Success<IndexSnapshot>>(retriever.create())
                    for (case in documents) {
                        val source = SourceDocument(DocumentId(case.id), "authored-v1", case.text)
                        val indexed = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(source)).value
                        assertEquals(1, indexed.chunkCount, "Corpus documents must each occupy one complete chunk")
                        assertEquals(1, indexed.embeddedChunkCount)
                        val unchanged = assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(source)).value
                        assertTrue(unchanged.unchanged)
                        assertEquals(0, unchanged.embeddedChunkCount)
                        assertEquals(indexed.snapshot.version, unchanged.snapshot.version)
                    }
                    for (case in queries) {
                        val matches = assertIs<RetrievalResult.Success<RetrievalMatches>>(retriever.retrieve(case.text, limit = 4)).value
                        assertEquals(4, matches.matches.size)
                        assertEquals(
                            case.expectedDocumentId,
                            matches.matches
                                .first()
                                .documentId.value,
                            "Top result differs for fixture ${case.id}",
                        )
                    }
                    assertIs<RetrievalResult.Success<Unit>>(retriever.delete())
                }
            }
        }
}

private const val DIMENSIONS = 384
private const val MAX_TOKENS = 256
private const val RESIDENT_BYTES = 268_435_456L
private const val REPOSITORY = "sentence-transformers/all-MiniLM-L6-v2"
private const val REVISION = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41"

private class AcceptanceFixture(
    val graph: Path,
    val graphSha256: String,
    val tokenizer: BertWordPieceTokenizer,
    val cases: List<AcceptanceCase>,
)

private class AcceptanceCase(
    val id: String,
    val text: String,
    val role: String,
    val inputIds: LongArray,
    val embedding: DoubleArray,
    val expectedDocumentId: String?,
) {
    fun request(): EmbeddingRequest =
        EmbeddingRequest(if (role == "document") EmbeddingPurpose.DOCUMENT else EmbeddingPurpose.QUERY, listOf(text))
}

private fun loadFixture(): AcceptanceFixture {
    val configured =
        checkNotNull(System.getProperty("ondevice.embedding.validation")) { "Explicit embedding acceptance configuration is missing" }
    val directory = Path.of(configured)
    val reference = readJson(directory.resolve("reference.json"))
    val lock = readJson(directory.resolve("assets.lock.json"))
    assertEquals(1, reference.getValue("schemaVersion").jsonPrimitive.int)
    assertEquals(1, lock.getValue("schemaVersion").jsonPrimitive.int)
    assertEquals(REPOSITORY, lock.string("repository"))
    assertEquals(REVISION, lock.string("revision"))
    assertEquals("Apache-2.0", lock.string("license"))
    val model = reference.getValue("model").jsonObject
    assertEquals(REPOSITORY, model.string("repository"))
    assertEquals(REVISION, model.string("revision"))
    assertEquals(DIMENSIONS, model.getValue("dimensions").jsonPrimitive.int)
    assertEquals(MAX_TOKENS, model.getValue("maxSequenceTokens").jsonPrimitive.int)
    val oracle = reference.getValue("reference").jsonObject
    assertEquals("1.24.3", oracle.string("onnxRuntime"))
    assertEquals("0.23.3", oracle.string("tokenizers"))
    assertEquals("2.2.6", oracle.string("numpy"))
    assertEquals("masked-mean-double-l2-v1", oracle.string("pooling"))
    assertEquals("CPUExecutionProvider", oracle.string("executionProvider"))
    assertEquals(1, oracle.getValue("intraOpThreads").jsonPrimitive.int)
    assertEquals(1, oracle.getValue("interOpThreads").jsonPrimitive.int)
    val assets = directory.resolve("build/assets")
    val records =
        lock
            .getValue("files")
            .jsonArray
            .map { it.jsonObject }
            .associateBy { it.string("path") }
    val graph = assets.resolve("onnx/model.onnx")
    val vocabulary = assets.resolve("vocab.txt")
    for (name in listOf("onnx/model.onnx", "vocab.txt")) {
        val record = records.getValue(name)
        val path = assets.resolve(name)
        assertTrue(Files.isRegularFile(path), "Missing prepared acceptance asset: $name")
        assertEquals(record.getValue("sizeBytes").jsonPrimitive.long, Files.size(path), "Asset size differs: $name")
        assertEquals(record.string("sha256"), sha256(path), "Asset digest differs: $name")
    }
    val graphSha256 = records.getValue("onnx/model.onnx").string("sha256")
    assertEquals(model.string("graphSha256"), graphSha256)
    assertEquals(model.string("vocabularySha256"), records.getValue("vocab.txt").string("sha256"))
    assertEquals(reference.string("corpusSha256"), sha256(directory.resolve("corpus.json")), "Corpus digest differs")
    val tokenizer = BertWordPieceTokenizer(WordPieceVocabulary(Files.readAllLines(vocabulary)))
    assertEquals(30_522, tokenizer.vocabulary.tokenCount)
    val cases =
        reference.getValue("cases").jsonArray.map { entry ->
            val case = entry.jsonObject
            AcceptanceCase(
                case.string("id"),
                case.string("text"),
                case.string("role"),
                case
                    .getValue("inputIds")
                    .jsonArray
                    .map { it.jsonPrimitive.long }
                    .toLongArray(),
                case
                    .getValue("embedding")
                    .jsonArray
                    .map { it.jsonPrimitive.double }
                    .toDoubleArray(),
                case["expectedDocumentId"]?.jsonPrimitive?.content,
            )
        }
    assertTrue(cases.size >= 10, "The acceptance corpus is incomplete")
    assertEquals(cases.size, cases.map { it.id }.distinct().size)
    assertTrue(cases.all { it.role in setOf("document", "query", "probe") })
    val corpus = readJson(directory.resolve("corpus.json"))
    assertEquals(1, corpus.getValue("schemaVersion").jsonPrimitive.int)
    val sources = corpus.getValue("cases").jsonArray.map { it.jsonObject }
    assertEquals(sources.size, cases.size, "Reference case count differs from the corpus")
    for ((source, case) in sources.zip(cases)) {
        assertEquals(source.string("id"), case.id, "Reference case order differs from the corpus")
        assertEquals(source.string("text"), case.text, "Reference text differs for fixture ${case.id}")
        assertEquals(source.string("role"), case.role, "Reference role differs for fixture ${case.id}")
        assertEquals(
            source["expectedDocumentId"]?.jsonPrimitive?.content,
            case.expectedDocumentId,
            "Reference retrieval target differs for fixture ${case.id}",
        )
    }
    return AcceptanceFixture(graph, graphSha256, tokenizer, cases)
}

private fun readJson(path: Path): JsonObject {
    assertTrue(Files.isRegularFile(path), "Missing acceptance metadata: ${path.fileName}")
    assertTrue(Files.size(path) <= 2_097_152, "Acceptance metadata exceeds its bound")
    return Json.parseToJsonElement(Files.readAllBytes(path).decodeToString(throwOnInvalidSequence = true)).jsonObject
}

private fun JsonObject.string(name: String): String = getValue(name).jsonPrimitive.content

private fun sha256(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { stream ->
        val buffer = ByteArray(65_536)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

private suspend fun withLoadedProvider(
    fixture: AcceptanceFixture,
    padded: Boolean,
    block: suspend (OnnxEmbeddingProvider) -> Unit,
) {
    val resources = LocalInferenceResources(RESIDENT_BYTES)
    val provider =
        OnnxEmbeddingProvider(
            AndroidOnnxEmbeddingBackend(),
            OnnxEmbeddingModel(
                fixture.graph.toString(),
                "all-MiniLM-L6-v2",
                fixture.graphSha256,
                DIMENSIONS,
                fixture.tokenizer.vocabulary.tokenCount,
                RESIDENT_BYTES,
                maxSequenceTokens = MAX_TOKENS,
                padToMaximum = padded,
            ),
            fixture.tokenizer,
            resources,
        )
    try {
        assertIs<InferenceResult.Success<Unit>>(provider.load())
        assertEquals(RESIDENT_BYTES, resources.reservedBytes.value)
        assertIs<InferenceResult.Success<Unit>>(provider.load())
        block(provider)
    } finally {
        withContext(NonCancellable) { assertIs<InferenceResult.Success<Unit>>(provider.unload()) }
        assertEquals(0L, resources.reservedBytes.value)
        assertEquals(OnnxModelState.UNLOADED, provider.state.value)
    }
}

private fun assertReferenceVector(
    case: AcceptanceCase,
    actual: EmbeddingVector,
) {
    assertEquals(DIMENSIONS, actual.size)
    assertEquals(DIMENSIONS, case.embedding.size)
    var dot = 0.0
    var actualSquares = 0.0
    var expectedSquares = 0.0
    for (index in 0 until DIMENSIONS) {
        val component = actual[index].toDouble()
        val expected = case.embedding[index]
        assertTrue(component.isFinite() && expected.isFinite(), "Nonfinite vector for fixture ${case.id}")
        assertTrue(abs(component - expected) <= 1e-4, "Vector component differs for fixture ${case.id} at $index")
        dot += component * expected
        actualSquares += component * component
        expectedSquares += expected * expected
    }
    assertTrue(abs(sqrt(actualSquares) - 1.0) <= 1e-5, "Vector norm differs for fixture ${case.id}")
    assertTrue(abs(sqrt(expectedSquares) - 1.0) <= 1e-5, "Reference norm differs for fixture ${case.id}")
    assertTrue(dot / sqrt(actualSquares * expectedSquares) >= 0.99999, "Vector cosine differs for fixture ${case.id}")
}
