package dev.ondevice.ai.retrieval

import okio.Buffer
import okio.ByteString.Companion.encodeUtf8

public data class IndexId(
    public val value: String,
) {
    init {
        requireRetrievalIdentity(value)
    }
}

public data class DocumentId(
    public val value: String,
) {
    init {
        requireRetrievalIdentity(value)
    }
}

public data class IndexVersion(
    public val generation: String,
    public val revision: Long,
) {
    init {
        requireRetrievalIdentity(generation)
        require(revision >= 0) { "Revision must be non-negative" }
    }
}

/** Model/artifact and all task-specific preprocessing must change identity when embedding semantics change. */
public data class EmbeddingProfile(
    public val modelId: String,
    public val modelRevision: String,
    public val dimensions: Int,
    public val preprocessingVersion: String,
    public val documentFormatVersion: String,
    public val queryFormatVersion: String,
) {
    init {
        listOf(modelId, modelRevision, preprocessingVersion, documentFormatVersion, queryFormatVersion).forEach(::requireRetrievalIdentity)
        require(dimensions in 1..4_096) { "Embedding dimensions must be between one and 4096" }
    }
}

/** Unicode code-point windows. Offsets on emitted chunks are UTF-16 string offsets, not tokens or grapheme clusters. */
public data class ChunkingProfile(
    public val maxCodePoints: Int = 256,
    public val overlapCodePoints: Int = 32,
) {
    init {
        require(maxCodePoints in 1..8_192) { "Chunk size is outside the supported range" }
        require(overlapCodePoints in 0 until maxCodePoints) { "Overlap must be smaller than a chunk" }
    }
}

/** Version one uses exact cosine, raw Float32 vectors, and unchanged source text. */
public data class IndexProfile(
    public val embedding: EmbeddingProfile,
    public val chunking: ChunkingProfile = ChunkingProfile(),
) {
    public val fingerprint: String =
        retrievalDigest(
            "offline-index-v1",
            embedding.modelId,
            embedding.modelRevision,
            embedding.dimensions.toString(),
            embedding.preprocessingVersion,
            embedding.documentFormatVersion,
            embedding.queryFormatVersion,
            "cosine-double-v1",
            "raw-float32-v1",
            "code-point-window-v1",
            chunking.maxCodePoints.toString(),
            chunking.overlapCodePoints.toString(),
        )
}

public class SourceDocument(
    public val id: DocumentId,
    public val revision: String,
    public val text: String,
) {
    init {
        requireRetrievalIdentity(revision)
        requireRetrievalText(text, 1_048_576, allowEmpty = false)
    }

    public val digest: String by lazy { sourceTextDigest(text) }

    override fun toString(): String = "SourceDocument(characters=${text.length})"
}

/** Immutable finite nonzero vector. Input and exported arrays are copied. */
public class EmbeddingVector(
    values: FloatArray,
) {
    init {
        require(values.size in 1..4_096) { "Embedding dimensions must be between one and 4096" }
    }

    private val components: FloatArray = values.copyOf()
    public val size: Int get() = components.size

    init {
        require(components.size in 1..4_096 && components.all { it.isFinite() } && components.any { it != 0f }) {
            "A vector must have one to 4096 finite components and a nonzero norm"
        }
    }

    public operator fun get(index: Int): Float = components[index]

    public fun toFloatArray(): FloatArray = components.copyOf()

    override fun toString(): String = "EmbeddingVector(dimensions=$size)"
}

public class TextChunk(
    public val id: String,
    public val ordinal: Int,
    public val startOffset: Int,
    public val endOffset: Int,
    public val text: String,
) {
    init {
        requireDigest(id)
        require(
            ordinal in 0 until 2_048 && startOffset >= 0 && endOffset in 1..1_048_576 && endOffset > startOffset,
        ) { "Invalid chunk offsets" }
        requireRetrievalText(text, 16_384, allowEmpty = false)
        require(text.length == endOffset - startOffset) { "Chunk text must match its UTF-16 extent" }
    }

    override fun toString(): String = "TextChunk(ordinal=$ordinal, characters=${text.length})"
}

public class EmbeddedChunk(
    public val source: TextChunk,
    public val vector: EmbeddingVector,
)

/** Complete replacement unit. The store validates its canonical chunking against the index profile. */
public class IndexedDocument(
    public val id: DocumentId,
    public val revision: String,
    public val sourceDigest: String,
    public val sourceCharacters: Int,
    chunks: List<EmbeddedChunk>,
) {
    init {
        require(chunks.size in 1..2_048) { "Document chunk count is outside its supported range" }
    }

    public val chunks: List<EmbeddedChunk> = chunks.toList()

    init {
        requireRetrievalIdentity(revision)
        requireDigest(sourceDigest)
        require(sourceCharacters in 1..1_048_576 && this.chunks.size in 1..2_048) { "Document bounds are invalid" }
        require(
            this.chunks.sumOf {
                it.source.text.length
                    .toLong()
            } <= 4_194_304,
        ) { "Duplicated chunk text exceeds its bound" }
        require(this.chunks.map { it.source.ordinal } == this.chunks.indices.toList()) { "Chunks must have consecutive ordinals" }
        require(
            this.chunks
                .map { it.source.id }
                .distinct()
                .size == this.chunks.size,
        ) { "Chunk identities must be unique" }
    }

    override fun toString(): String = "IndexedDocument(chunks=${chunks.size})"
}

public data class IndexSnapshot(
    public val id: IndexId,
    public val version: IndexVersion,
    public val profile: IndexProfile,
    public val documentCount: Int = 0,
    public val chunkCount: Int = 0,
) {
    init {
        require(documentCount in 0..1_024 && chunkCount in 0..10_000 && documentCount <= chunkCount) { "Index counts are invalid" }
        require(
            (documentCount == 0) == (chunkCount == 0) && version.revision >= documentCount,
        ) { "Index version and counts are inconsistent" }
    }
}

/** A source citation, as of [RetrievalMatches.version]; source revisions are application-owned. */
public class RetrievalMatch(
    public val documentId: DocumentId,
    public val documentRevision: String,
    public val sourceDigest: String,
    public val chunk: TextChunk,
    public val score: Double,
) {
    init {
        requireRetrievalIdentity(documentRevision)
        requireDigest(sourceDigest)
        require(score.isFinite() && score in -1.0..1.0) { "Cosine score is invalid" }
    }

    override fun toString(): String = "RetrievalMatch(score=$score)"
}

public class RetrievalMatches(
    public val index: IndexId,
    public val version: IndexVersion,
    matches: List<RetrievalMatch>,
) {
    init {
        require(matches.size <= 50) { "At most 50 retrieval matches are supported" }
    }

    public val matches: List<RetrievalMatch> = matches.toList()
}

/** Content fingerprint, not an authenticity or factual-correctness guarantee. */
public fun sourceTextDigest(text: String): String = text.encodeUtf8().sha256().hex()

/** Length-prefixing avoids ambiguous field concatenation. */
internal fun retrievalDigest(vararg fields: String): String {
    val buffer = Buffer()
    for (field in fields) {
        val bytes = field.encodeUtf8()
        buffer.writeLong(bytes.size.toLong()).write(bytes)
    }
    return buffer.readByteString().sha256().hex()
}

internal fun requireRetrievalIdentity(value: String) {
    require(value.isNotBlank()) { "Identity must not be blank" }
    requireRetrievalText(value, 128, false)
}

internal fun requireRetrievalText(
    value: String,
    maximum: Int,
    allowEmpty: Boolean = true,
) {
    require(value.length <= maximum && (allowEmpty || value.isNotEmpty())) { "Text size is outside its supported range" }
    var offset = 0
    while (offset < value.length) {
        val c = value[offset++]
        require(c != '\u0000' && !c.isLowSurrogate()) { "Text must be valid Unicode without NUL" }
        if (c.isHighSurrogate()) {
            require(
                offset < value.length && value[offset++].isLowSurrogate(),
            ) { "Text must be valid Unicode without NUL" }
        }
    }
}

internal fun requireDigest(value: String) {
    require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid SHA-256 digest" }
}

internal fun codePointCount(text: String): Int = text.length - text.count { it.isLowSurrogate() }
