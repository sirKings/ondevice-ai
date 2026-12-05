package dev.ondevice.ai.retrieval

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RetrievalModelTest {
    @Test
    fun identitiesRejectBlankNulMalformedUnicodeAndOversizeValues() {
        for (invalid in listOf("", " \n", "\u0000", "\uD800", "\uDC00", "x".repeat(129))) {
            assertFailsWith<IllegalArgumentException> { IndexId(invalid) }
            assertFailsWith<IllegalArgumentException> { DocumentId(invalid) }
            assertFailsWith<IllegalArgumentException> { IndexVersion(invalid, 0) }
        }
        assertEquals("🙂", IndexId("🙂").value)
        assertEquals(128, DocumentId("x".repeat(128)).value.length)
        assertFailsWith<IllegalArgumentException> { IndexVersion("generation", -1) }
        assertEquals(Long.MAX_VALUE, IndexVersion("generation", Long.MAX_VALUE).revision)
    }

    @Test
    fun embeddingProfileValidatesEverySemanticIdentityAndDimension() {
        val profile = embedding()
        for (invalid in listOf("", "\u0000", "\uD800", "x".repeat(129))) {
            for (candidate in listOf<(String) -> EmbeddingProfile>(
                { profile.copy(modelId = it) },
                { profile.copy(modelRevision = it) },
                { profile.copy(preprocessingVersion = it) },
                { profile.copy(documentFormatVersion = it) },
                { profile.copy(queryFormatVersion = it) },
            )) {
                assertFailsWith<IllegalArgumentException> { candidate(invalid) }
            }
        }
        assertFailsWith<IllegalArgumentException> { embedding().copy(dimensions = 0) }
        assertFailsWith<IllegalArgumentException> { embedding().copy(dimensions = 4_097) }
        assertEquals(1, embedding().copy(dimensions = 1).dimensions)
        assertEquals(4_096, embedding().copy(dimensions = 4_096).dimensions)
    }

    @Test
    fun chunkingProfileValidatesWindowAndOverlapBounds() {
        for ((width, overlap) in listOf(0 to 0, -1 to 0, 8_193 to 0, 4 to -1, 4 to 4, 4 to 5)) {
            assertFailsWith<IllegalArgumentException> { ChunkingProfile(width, overlap) }
        }
        assertEquals(ChunkingProfile(1, 0), ChunkingProfile(1, 0))
        assertEquals(8_191, ChunkingProfile(8_192, 8_191).overlapCodePoints)
    }

    @Test
    fun indexFingerprintBindsEveryEmbeddingAndChunkingSemantic() {
        val embedding = embedding()
        val profile = IndexProfile(embedding, ChunkingProfile(4, 2))
        assertEquals(profile.fingerprint, profile.copy().fingerprint)
        val alternatives =
            listOf(
                profile.copy(embedding = embedding.copy(modelId = "other")),
                profile.copy(embedding = embedding.copy(modelRevision = "other")),
                profile.copy(embedding = embedding.copy(dimensions = 3)),
                profile.copy(embedding = embedding.copy(preprocessingVersion = "other")),
                profile.copy(embedding = embedding.copy(documentFormatVersion = "other")),
                profile.copy(embedding = embedding.copy(queryFormatVersion = "other")),
                profile.copy(chunking = ChunkingProfile(5, 2)),
                profile.copy(chunking = ChunkingProfile(4, 1)),
            )
        for (alternative in alternatives) assertNotEquals(profile.fingerprint, alternative.fingerprint)
        assertEquals(alternatives.size, alternatives.map { it.fingerprint }.distinct().size)
    }

    @Test
    fun sourceDocumentsEnforceUnicodeCharacterAndRevisionBounds() {
        for (text in listOf("", "\u0000", "\uD800", "\uDC00", "a\uD800b", "x".repeat(1_048_577))) {
            assertFailsWith<IllegalArgumentException> { source(text) }
        }
        for (revision in listOf("", " ", "\u0000", "\uD800", "x".repeat(129))) {
            assertFailsWith<IllegalArgumentException> { SourceDocument(DocumentId("doc"), revision, "text") }
        }
        assertEquals(" \n", source(" \n").text)
        assertEquals("🙂", source("🙂").text)
        assertEquals(1_048_576, source("x".repeat(1_048_576)).text.length)
    }

    @Test
    fun sourceDigestUsesExactUtf8AndLengthPrefixedDigestSeparatesFields() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", sourceTextDigest(""))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", sourceTextDigest("abc"))
        assertEquals(sourceTextDigest("🙂"), source("🙂").digest)
        assertNotEquals(sourceTextDigest("é"), sourceTextDigest("e\u0301"))
        assertNotEquals(retrievalDigest("ab", "c"), retrievalDigest("a", "bc"))
        assertNotEquals(retrievalDigest("", "a"), retrievalDigest("a", ""))
        assertNotEquals(retrievalDigest("a"), retrievalDigest("", "a"))
        assertEquals(retrievalDigest("é", "🙂"), retrievalDigest("é", "🙂"))
    }

    @Test
    fun vectorsDefensivelyCopyInputAndOutputArrays() {
        val input = floatArrayOf(1f, -2f, Float.MIN_VALUE)
        val vector = EmbeddingVector(input)
        input[0] = 42f
        assertEquals(1f, vector[0])
        val exported = vector.toFloatArray()
        exported[1] = 42f
        assertEquals(-2f, vector[1])
        assertContentEquals(floatArrayOf(1f, -2f, Float.MIN_VALUE), vector.toFloatArray())
        assertEquals(3, vector.size)
    }

    @Test
    fun vectorsRequireFiniteComponentsAndNonzeroNormWithinDimensionBounds() {
        for (values in listOf(
            floatArrayOf(),
            FloatArray(4_097) { 1f },
            floatArrayOf(0f, -0f),
            floatArrayOf(Float.NaN),
            floatArrayOf(1f, Float.POSITIVE_INFINITY),
            floatArrayOf(Float.NEGATIVE_INFINITY),
        )) {
            assertFailsWith<IllegalArgumentException> { EmbeddingVector(values) }
        }
        assertEquals(Float.MIN_VALUE, EmbeddingVector(floatArrayOf(Float.MIN_VALUE))[0])
        assertEquals(Float.MAX_VALUE, EmbeddingVector(floatArrayOf(Float.MAX_VALUE))[0])
        assertEquals(4_096, EmbeddingVector(FloatArray(4_096) { 1f }).size)
    }

    @Test
    fun chunkConstructorsValidateDigestOrdinalOffsetsLengthAndUnicode() {
        val digest = "0".repeat(64)
        for (id in listOf("", "0".repeat(63), "A".repeat(64), "g".repeat(64))) {
            assertFailsWith<IllegalArgumentException> { TextChunk(id, 0, 0, 1, "x") }
        }
        for ((ordinal, start, end) in listOf(
            Triple(-1, 0, 1),
            Triple(2_048, 0, 1),
            Triple(0, -1, 1),
            Triple(0, 0, 0),
            Triple(0, 1, 1),
            Triple(0, 0, 1_048_577),
        )) {
            assertFailsWith<IllegalArgumentException> { TextChunk(digest, ordinal, start, end, "x") }
        }
        for (text in listOf("", "\u0000", "\uD800", "\uDC00")) {
            assertFailsWith<IllegalArgumentException> { TextChunk(digest, 0, 0, 1, text) }
        }
        assertFailsWith<IllegalArgumentException> { TextChunk(digest, 0, 0, 2, "x") }
        assertFailsWith<IllegalArgumentException> { TextChunk(digest, 0, 0, 16_385, "x".repeat(16_385)) }
        assertEquals(16_384, TextChunk(digest, 2_047, 0, 16_384, "🙂".repeat(8_192)).text.length)
    }

    @Test
    fun indexedDocumentCopiesListAndRequiresConsecutiveUniqueChunks() {
        val chunks = canonicalChunks("abcdef")
        val mutable = chunks.toMutableList()
        val document = indexed(chunks = mutable)
        mutable.clear()
        assertEquals(2, document.chunks.size)
        assertSame(chunks[0], document.chunks[0])
        val first = chunks[0]
        assertFailsWith<IllegalArgumentException> { indexed(chunks = emptyList()) }
        assertFailsWith<IllegalArgumentException> { indexed(chunks = listOf(chunks[1])) }
        assertFailsWith<IllegalArgumentException> { indexed(chunks = listOf(first, first)) }
        val duplicateId = EmbeddedChunk(TextChunk(first.source.id, 1, 2, 6, "cdef"), first.vector)
        assertFailsWith<IllegalArgumentException> { indexed(chunks = listOf(first, duplicateId)) }
    }

    @Test
    fun indexedDocumentRejectsInvalidMetadataAndDuplicatedTextCapacity() {
        for (revision in listOf("", "\u0000", "\uD800", "x".repeat(129))) {
            assertFailsWith<IllegalArgumentException> { indexed(revision = revision) }
        }
        for (digest in listOf("", "0".repeat(63), "A".repeat(64))) {
            assertFailsWith<IllegalArgumentException> { indexed(digest = digest) }
        }
        for (characters in listOf(0, -1, 1_048_577)) {
            assertFailsWith<IllegalArgumentException> { indexed(characters = characters) }
        }
        val text = "x".repeat(16_384)
        val chunks =
            List(257) { ordinal ->
                EmbeddedChunk(
                    TextChunk(retrievalDigest(ordinal.toString()), ordinal, 0, text.length, text),
                    EmbeddingVector(floatArrayOf(1f)),
                )
            }
        assertFailsWith<IllegalArgumentException> { indexed(chunks = chunks) }
        assertEquals(
            4_194_304L,
            indexed(chunks = chunks.take(256)).chunks.sumOf {
                it.source.text.length
                    .toLong()
            },
        )
    }

    @Test
    fun snapshotsEnforceDocumentAndChunkCapacityAndConsistency() {
        val profile = IndexProfile(embedding())
        val id = IndexId("index")
        val version = IndexVersion("generation", 0)
        for ((documents, chunks) in listOf(-1 to 0, 0 to -1, 0 to 1, 1 to 0, 1_025 to 1_025, 1 to 10_001)) {
            assertFailsWith<IllegalArgumentException> { IndexSnapshot(id, version, profile, documents, chunks) }
        }
        assertEquals(0, IndexSnapshot(id, version, profile).documentCount)
        assertFailsWith<IllegalArgumentException> { IndexSnapshot(id, version, profile, 1, 1) }
        assertEquals(10_000, IndexSnapshot(id, version.copy(revision = 1_024), profile, 1_024, 10_000).chunkCount)
    }

    @Test
    fun retrievalMatchesValidateCitationsScoresAndCopyTheirList() {
        val chunk = canonicalChunks("abcdef").first().source

        fun match(
            score: Double = 0.5,
            revision: String = "revision",
            digest: String = sourceTextDigest("abcdef"),
        ): RetrievalMatch = RetrievalMatch(DocumentId("doc"), revision, digest, chunk, score)
        for (score in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0001, 1.0001)) {
            assertFailsWith<IllegalArgumentException> { match(score) }
        }
        assertEquals(-1.0, match(-1.0).score)
        assertEquals(1.0, match(1.0).score)
        assertFailsWith<IllegalArgumentException> { match(revision = "\uD800") }
        assertFailsWith<IllegalArgumentException> { match(digest = "invalid") }
        val original = match()
        val mutable = mutableListOf(original)
        val matches = RetrievalMatches(IndexId("index"), IndexVersion("generation", 0), mutable)
        mutable.clear()
        assertSame(original, matches.matches.single())
    }

    @Test
    fun modelToStringsDoNotExposeSourceContentIdentitiesOrVectorComponents() {
        val secret = "private-source"
        val source = SourceDocument(DocumentId("private-document"), "private-revision", secret)
        val chunk = CharacterTextChunker().chunk(source).single()
        val vector = EmbeddingVector(floatArrayOf(123.456f))
        val document = IndexedDocument(source.id, source.revision, source.digest, secret.length, listOf(EmbeddedChunk(chunk, vector)))
        val match = RetrievalMatch(source.id, source.revision, source.digest, chunk, 1.0)
        for (value in listOf(source, chunk, vector, document, match)) {
            assertFalse(value.toString().contains(secret))
            assertFalse(value.toString().contains("private-document"))
            assertFalse(value.toString().contains("private-revision"))
            assertFalse(value.toString().contains("123.456"))
        }
        assertTrue(source.toString().contains("characters="))
    }

    private fun embedding(): EmbeddingProfile = EmbeddingProfile("model", "revision", 2, "preprocess", "document", "query")

    private fun source(text: String): SourceDocument = SourceDocument(DocumentId("doc"), "revision", text)

    private fun canonicalChunks(text: String): List<EmbeddedChunk> =
        CharacterTextChunker(ChunkingProfile(4, 2)).chunk(source(text)).map { EmbeddedChunk(it, EmbeddingVector(floatArrayOf(1f, 2f))) }

    private fun indexed(
        revision: String = "revision",
        digest: String = sourceTextDigest("abcdef"),
        characters: Int = 6,
        chunks: List<EmbeddedChunk> = canonicalChunks("abcdef"),
    ): IndexedDocument = IndexedDocument(DocumentId("doc"), revision, digest, characters, chunks)
}
