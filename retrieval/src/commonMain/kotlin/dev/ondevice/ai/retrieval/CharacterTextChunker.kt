package dev.ondevice.ai.retrieval

/** The canonical windows exceed the supported chunk count or duplicated-text capacity. */
public class ChunkingLimitException : IllegalArgumentException("Chunking exceeds the supported limits")

/**
 * Deterministic overlapping Unicode code-point windows over unchanged source text.
 *
 * Offsets are UTF-16 offsets suitable for [String.substring]. A boundary never splits a surrogate
 * pair, but may split a grapheme cluster or a word. No whitespace trimming or normalization occurs.
 * A document must fit 2048 chunks and 4 Mi UTF-16 characters including overlap; both limits are
 * checked before chunk text is allocated. Revision-only changes preserve chunk identities.
 */
public class CharacterTextChunker(
    public val profile: ChunkingProfile = ChunkingProfile(),
) {
    public fun chunk(document: SourceDocument): List<TextChunk> {
        val chunkCount = preflightWindows(document.text, profile)
        val result = ArrayList<TextChunk>(chunkCount)
        forEachWindow(document.text, profile) { ordinal, start, end ->
            result.add(
                TextChunk(
                    canonicalChunkId(document.id, document.digest, profile, ordinal, start, end),
                    ordinal,
                    start,
                    end,
                    document.text.substring(start, end),
                ),
            )
        }
        return result
    }
}

/**
 * Verifies a complete indexed document against its original source and the index's chunking profile.
 *
 * Reconstructs at most 1 Mi UTF-16 source characters, checks every overlap, and verifies source
 * digest, canonical windows and identities, and embedding dimensions. It performs no model work or
 * callbacks. Invalid input throws [IllegalArgumentException] with a content-free message.
 */
public fun validateIndexedDocument(
    profile: IndexProfile,
    document: IndexedDocument,
) {
    require(document.sourceCharacters in 1..MAX_SOURCE_CHARACTERS && document.chunks.size in 1..MAX_CHUNKS) {
        INVALID_DOCUMENT
    }
    require(
        document.chunks.sumOf {
            it.source.text.length
                .toLong()
        } <= MAX_DUPLICATED_CHARACTERS,
    ) { INVALID_DOCUMENT }
    val source = StringBuilder(document.sourceCharacters)
    for ((ordinal, embedded) in document.chunks.withIndex()) {
        val chunk = embedded.source
        require(embedded.vector.size == profile.embedding.dimensions && chunk.ordinal == ordinal) { INVALID_DOCUMENT }
        require(chunk.startOffset in 0..source.length && chunk.endOffset > source.length && chunk.endOffset <= document.sourceCharacters) {
            INVALID_DOCUMENT
        }
        val overlap = source.length - chunk.startOffset
        require(chunk.text.length == chunk.endOffset - chunk.startOffset && overlap <= chunk.text.length) { INVALID_DOCUMENT }
        for (offset in 0 until overlap) {
            require(source[chunk.startOffset + offset] == chunk.text[offset]) { INVALID_DOCUMENT }
        }
        source.append(chunk.text, overlap, chunk.text.length)
    }
    require(source.length == document.sourceCharacters) { INVALID_DOCUMENT }
    val text = source.toString()
    require(sourceTextDigest(text) == document.sourceDigest) { INVALID_DOCUMENT }
    val expectedCount = preflightWindows(text, profile.chunking)
    require(document.chunks.size == expectedCount) { INVALID_DOCUMENT }
    forEachWindow(text, profile.chunking) { ordinal, start, end ->
        val actual = document.chunks[ordinal].source
        require(actual.startOffset == start && actual.endOffset == end) { INVALID_DOCUMENT }
        require(
            actual.id == canonicalChunkId(document.id, document.sourceDigest, profile.chunking, ordinal, start, end),
        ) { INVALID_DOCUMENT }
    }
}

/**
 * Stable content-bound chunk identity. The length-prefixed digest includes document identity,
 * source digest, the versioned chunking algorithm and profile, ordinal, and UTF-16 offsets.
 */
public fun canonicalChunkId(
    documentId: DocumentId,
    sourceDigest: String,
    profile: ChunkingProfile,
    ordinal: Int,
    startOffset: Int,
    endOffset: Int,
): String {
    requireDigest(sourceDigest)
    require(ordinal in 0 until MAX_CHUNKS && startOffset >= 0 && endOffset in 1..MAX_SOURCE_CHARACTERS && endOffset > startOffset) {
        "Invalid chunk offsets"
    }
    return retrievalDigest(
        "text-chunk-v1",
        documentId.value,
        sourceDigest,
        "code-point-window-v1",
        profile.maxCodePoints.toString(),
        profile.overlapCodePoints.toString(),
        ordinal.toString(),
        startOffset.toString(),
        endOffset.toString(),
    )
}

private fun preflightWindows(
    text: String,
    profile: ChunkingProfile,
): Int {
    val points = codePointCount(text)
    val stride = profile.maxCodePoints - profile.overlapCodePoints
    val count = if (points <= profile.maxCodePoints) 1 else 1 + (points - profile.maxCodePoints + stride - 1) / stride
    if (count > MAX_CHUNKS) throw ChunkingLimitException()
    var duplicatedCharacters = 0L
    forEachWindow(text, profile) { _, start, end ->
        duplicatedCharacters += end - start
        if (duplicatedCharacters > MAX_DUPLICATED_CHARACTERS) throw ChunkingLimitException()
    }
    return count
}

/** Both cursors move only forward, so preflight is linear even with near-total overlap. */
private inline fun forEachWindow(
    text: String,
    profile: ChunkingProfile,
    block: (Int, Int, Int) -> Unit,
) {
    val stride = profile.maxCodePoints - profile.overlapCodePoints
    var start = 0
    var end = advanceCodePoints(text, 0, profile.maxCodePoints)
    var ordinal = 0
    while (true) {
        block(ordinal++, start, end)
        if (end == text.length) return
        start = advanceCodePoints(text, start, stride)
        end = advanceCodePoints(text, end, stride)
    }
}

private fun advanceCodePoints(
    text: String,
    start: Int,
    count: Int,
): Int {
    var offset = start
    var remaining = count
    while (remaining > 0 && offset < text.length) {
        offset += if (text[offset].isHighSurrogate()) 2 else 1
        remaining--
    }
    return offset
}

private const val MAX_SOURCE_CHARACTERS: Int = 1_048_576
private const val MAX_CHUNKS: Int = 2_048
private const val MAX_DUPLICATED_CHARACTERS: Long = 4_194_304L
private const val INVALID_DOCUMENT: String = "Indexed document does not match its canonical source"
