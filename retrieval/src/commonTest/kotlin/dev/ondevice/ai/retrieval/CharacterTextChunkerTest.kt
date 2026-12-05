package dev.ondevice.ai.retrieval

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CharacterTextChunkerTest {
    @Test
    fun defaultsAreExplicitAndSmallDocumentsRemainUnchanged() {
        val chunker = CharacterTextChunker()
        assertEquals(ChunkingProfile(256, 32), chunker.profile)
        val source = source(" \tHello\n🙂 e\u0301 ")
        val chunk = chunker.chunk(source).single()
        assertEquals(source.text, chunk.text)
        assertEquals(0, chunk.ordinal)
        assertEquals(0, chunk.startOffset)
        assertEquals(source.text.length, chunk.endOffset)
    }

    @Test
    fun exactWindowsDoNotCreateDuplicateTails() {
        assertWindows("abcdefgh", ChunkingProfile(4, 0), listOf(0 to 4, 4 to 8))
        assertWindows("abcdefghij", ChunkingProfile(4, 2), listOf(0 to 4, 2 to 6, 4 to 8, 6 to 10))
        assertWindows("abcd", ChunkingProfile(4, 3), listOf(0 to 4))
        assertWindows("a", ChunkingProfile(4, 3), listOf(0 to 1))
    }

    @Test
    fun partialFinalWindowRetainsTheCompleteSource() {
        assertWindows("abcdefghi", ChunkingProfile(4, 2), listOf(0 to 4, 2 to 6, 4 to 8, 6 to 9))
        assertWindows("abcdefghi", ChunkingProfile(4, 0), listOf(0 to 4, 4 to 8, 8 to 9))
    }

    @Test
    fun unicodeCodePointsHaveUtf16OffsetsAndNeverSplitSurrogatePairs() {
        val text = "A🙂B𝄞C"
        val chunks = CharacterTextChunker(ChunkingProfile(2, 1)).chunk(source(text))
        assertEquals(listOf("A🙂", "🙂B", "B𝄞", "𝄞C"), chunks.map { it.text })
        assertEquals(listOf(0 to 3, 1 to 4, 3 to 6, 4 to 7), chunks.map { it.startOffset to it.endOffset })
        assertWindows("🙂𝄞🦉", ChunkingProfile(1, 0), listOf(0 to 2, 2 to 4, 4 to 6))
    }

    @Test
    fun normalizationWhitespaceAndGraphemeClustersRemainApplicationOwned() {
        val chunks = CharacterTextChunker(ChunkingProfile(1, 0)).chunk(source("é e\u0301\n"))
        assertEquals(listOf("é", " ", "e", "\u0301", "\n"), chunks.map { it.text })
        assertNotEquals(sourceTextDigest("é"), sourceTextDigest("e\u0301"))
    }

    @Test
    fun stableIdentitiesBindContentDocumentProfileAndPositionButNotRevision() {
        val profile = ChunkingProfile(4, 2)
        val chunker = CharacterTextChunker(profile)
        val initial = source("abcdefghij")
        val first = chunker.chunk(initial)
        assertEquals(first.map { it.id }, chunker.chunk(initial).map { it.id })
        assertEquals(first.map { it.id }, chunker.chunk(source(initial.text, revision = "next")).map { it.id })
        assertNotEquals(first.first().id, chunker.chunk(source(initial.text, id = "other")).first().id)
        assertNotEquals(first.first().id, chunker.chunk(source("abcdefghik")).first().id)
        assertNotEquals(first.first().id, CharacterTextChunker(ChunkingProfile(4, 0)).chunk(initial).first().id)
        assertNotEquals(first.first().id, canonicalChunkId(initial.id, initial.digest, profile, 1, 0, 4))
        assertNotEquals(first.first().id, canonicalChunkId(initial.id, initial.digest, profile, 0, 1, 5))
        assertEquals(first.size, first.map { it.id }.distinct().size)
        assertTrue(first.all { it.id.length == 64 && it.id.all { c -> c in '0'..'9' || c in 'a'..'f' } })
    }

    @Test
    fun chunkCountLimitIsExactAndRejectedBeforeProducingChunks() {
        val chunker = CharacterTextChunker(ChunkingProfile(1, 0))
        assertEquals(2_048, chunker.chunk(source("x".repeat(2_048))).size)
        val failure = assertFailsWith<ChunkingLimitException> { chunker.chunk(source("x".repeat(2_049))) }
        assertEquals("Chunking exceeds the supported limits", failure.message)
        assertFailsWith<ChunkingLimitException> { chunker.chunk(source("x".repeat(1_048_576))) }
    }

    @Test
    fun duplicatedUtf16CharacterLimitAcceptsExactBoundaryAndRejectsNextCharacter() {
        val chunker = CharacterTextChunker(ChunkingProfile(8_192, 6_160))
        val sourceCharacters = 8_192 + 511 * 2_032
        val chunks = chunker.chunk(source("x".repeat(sourceCharacters)))
        assertEquals(512, chunks.size)
        assertEquals(4_194_304L, chunks.sumOf { it.text.length.toLong() })
        assertFailsWith<ChunkingLimitException> { chunker.chunk(source("x".repeat(sourceCharacters + 1))) }
    }

    @Test
    fun duplicatedTextBudgetCountsSupplementaryUtf16UnitsRatherThanOnlyCodePoints() {
        val chunker = CharacterTextChunker(ChunkingProfile(8_192, 8_180))
        assertFailsWith<ChunkingLimitException> { chunker.chunk(source("🙂".repeat(20_000))) }
    }

    @Test
    fun nearTotalOverlapHasPredictableWindowsAtTheChunkCountBoundary() {
        val chunker = CharacterTextChunker(ChunkingProfile(4, 3))
        val chunks = chunker.chunk(source("x".repeat(2_051)))
        assertEquals(2_048, chunks.size)
        assertEquals(2_047, chunks.last().startOffset)
        assertEquals(2_051, chunks.last().endOffset)
        assertFailsWith<ChunkingLimitException> { chunker.chunk(source("x".repeat(2_052))) }
    }

    @Test
    fun maximumSourceLengthIsSupportedWhenWindowsFitCapacity() {
        val original = source("x".repeat(1_048_576))
        val chunks = CharacterTextChunker(ChunkingProfile(8_192, 0)).chunk(original)
        assertEquals(128, chunks.size)
        assertEquals(original.text.length, chunks.last().endOffset)
        assertEquals(original.text.length.toLong(), chunks.sumOf { it.text.length.toLong() })
    }

    @Test
    fun canonicalIdentityHelperValidatesBoundsAndDigest() {
        val digest = sourceTextDigest("abc")
        for (badDigest in listOf("", "a".repeat(63), "A".repeat(64), "z".repeat(64))) {
            assertFailsWith<IllegalArgumentException> { canonicalChunkId(DocumentId("doc"), badDigest, ChunkingProfile(), 0, 0, 1) }
        }
        for ((ordinal, start, end) in listOf(
            Triple(-1, 0, 1),
            Triple(2_048, 0, 1),
            Triple(0, -1, 1),
            Triple(0, 0, 0),
            Triple(0, 1, 1),
            Triple(0, 0, 1_048_577),
        )) {
            assertFailsWith<IllegalArgumentException> {
                canonicalChunkId(
                    DocumentId("doc"),
                    digest,
                    ChunkingProfile(),
                    ordinal,
                    start,
                    end,
                )
            }
        }
    }

    @Test
    fun validIndexedDocumentsReconstructExactSourceIncludingUnicodeAndWhitespace() {
        for (text in listOf("abcdefghij", " \n🙂e\u0301𝄞 ", "x")) {
            val source = source(text)
            val profile = indexProfile(ChunkingProfile(4, 2))
            validateIndexedDocument(profile, indexed(source, profile.chunking))
        }
    }

    @Test
    fun indexedSourceDigestIdentityAndCharacterCountMustMatchCanonicalSource() {
        val source = source("abcdefghij")
        val profile = indexProfile()
        val original = indexed(source, profile.chunking)
        for (invalid in listOf(
            document(original, sourceDigest = "0".repeat(64)),
            document(original, id = DocumentId("other")),
            document(original, sourceCharacters = source.text.length - 1),
            document(original, sourceCharacters = source.text.length + 1),
        )) {
            assertFailsWith<IllegalArgumentException> { validateIndexedDocument(profile, invalid) }
        }
        validateIndexedDocument(profile, document(original, revision = "metadata-only-change"))
    }

    @Test
    fun indexedVectorsMustMatchEmbeddingDimensions() {
        val profile = indexProfile()
        val original = indexed(source("abcdefghij"), profile.chunking)
        val wrong = original.chunks.map { EmbeddedChunk(it.source, EmbeddingVector(floatArrayOf(1f))) }
        assertFailsWith<IllegalArgumentException> { validateIndexedDocument(profile, document(original, chunks = wrong)) }
    }

    @Test
    fun forgedChunkIdentityAndDifferentChunkingProfileAreRejected() {
        val profile = indexProfile()
        val original = indexed(source("abcdefghij"), profile.chunking)
        val forged = original.chunks.toMutableList()
        forged[0] = EmbeddedChunk(copyChunk(forged[0].source, id = "0".repeat(64)), forged[0].vector)
        assertFailsWith<IllegalArgumentException> { validateIndexedDocument(profile, document(original, chunks = forged)) }
        assertFailsWith<IllegalArgumentException> { validateIndexedDocument(indexProfile(ChunkingProfile(4, 1)), original) }
    }

    @Test
    fun inconsistentOverlapAndGapsAreRejectedBeforeDigestValidation() {
        val profile = indexProfile()
        val original = indexed(source("abcdefghij"), profile.chunking)
        val mismatched = original.chunks.toMutableList()
        mismatched[1] = EmbeddedChunk(copyChunk(mismatched[1].source, text = "ZZef"), mismatched[1].vector)
        val gap = original.chunks.toMutableList()
        gap[1] = EmbeddedChunk(copyChunk(gap[1].source, start = 5, end = 9, text = "fghi"), gap[1].vector)
        for (chunks in listOf(mismatched, gap)) {
            assertFailsWith<IllegalArgumentException> { validateIndexedDocument(profile, document(original, chunks = chunks)) }
        }
    }

    @Test
    fun incompleteSourceAndFullyContainedWindowsAreRejected() {
        val profile = indexProfile()
        val original = indexed(source("abcdefghij"), profile.chunking)
        assertFailsWith<IllegalArgumentException> {
            validateIndexedDocument(
                profile,
                document(original, chunks = original.chunks.dropLast(1)),
            )
        }
        val contained = original.chunks.toMutableList()
        contained[1] = EmbeddedChunk(copyChunk(contained[1].source, end = 4, text = "cd"), contained[1].vector)
        assertFailsWith<IllegalArgumentException> { validateIndexedDocument(profile, document(original, chunks = contained)) }
    }

    @Test
    fun internallyConsistentNoncanonicalWindowsAreRejected() {
        val profile = indexProfile()
        val source = source("abcdefghij")
        val ranges = listOf(0 to 4, 1 to 6, 4 to 8, 6 to 10)
        val chunks =
            ranges.mapIndexed { ordinal, (start, end) ->
                EmbeddedChunk(
                    TextChunk(
                        canonicalChunkId(source.id, source.digest, profile.chunking, ordinal, start, end),
                        ordinal,
                        start,
                        end,
                        source.text.substring(start, end),
                    ),
                    vector(),
                )
            }
        val document = IndexedDocument(source.id, source.revision, source.digest, source.text.length, chunks)
        assertFailsWith<IllegalArgumentException> { validateIndexedDocument(profile, document) }
    }

    @Test
    fun validationMessagesNeverIncludeSourceText() {
        val profile = indexProfile()
        val original = indexed(source("private-content"), profile.chunking)
        val failure =
            assertFailsWith<IllegalArgumentException> {
                validateIndexedDocument(profile, document(original, sourceDigest = "0".repeat(64)))
            }
        assertEquals("Indexed document does not match its canonical source", failure.message)
        assertFalse(failure.toString().contains("private-content"))
    }

    private fun assertWindows(
        text: String,
        profile: ChunkingProfile,
        expected: List<Pair<Int, Int>>,
    ) {
        val chunks = CharacterTextChunker(profile).chunk(source(text))
        assertEquals(expected, chunks.map { it.startOffset to it.endOffset })
        assertEquals(chunks.indices.toList(), chunks.map { it.ordinal })
        for (chunk in chunks) assertEquals(text.substring(chunk.startOffset, chunk.endOffset), chunk.text)
    }

    private fun source(
        text: String,
        id: String = "doc",
        revision: String = "revision",
    ): SourceDocument = SourceDocument(DocumentId(id), revision, text)

    private fun indexProfile(chunking: ChunkingProfile = ChunkingProfile(4, 2)): IndexProfile =
        IndexProfile(EmbeddingProfile("model", "revision", 2, "preprocess", "document", "query"), chunking)

    private fun vector(): EmbeddingVector = EmbeddingVector(floatArrayOf(1f, 2f))

    private fun indexed(
        source: SourceDocument,
        profile: ChunkingProfile,
    ): IndexedDocument =
        IndexedDocument(
            source.id,
            source.revision,
            source.digest,
            source.text.length,
            CharacterTextChunker(profile).chunk(source).map {
                EmbeddedChunk(it, vector())
            },
        )

    private fun document(
        original: IndexedDocument,
        id: DocumentId = original.id,
        revision: String = original.revision,
        sourceDigest: String = original.sourceDigest,
        sourceCharacters: Int = original.sourceCharacters,
        chunks: List<EmbeddedChunk> = original.chunks,
    ): IndexedDocument = IndexedDocument(id, revision, sourceDigest, sourceCharacters, chunks)

    private fun copyChunk(
        original: TextChunk,
        id: String = original.id,
        start: Int = original.startOffset,
        end: Int = original.endOffset,
        text: String = original.text,
    ): TextChunk = TextChunk(id, original.ordinal, start, end, text)
}
