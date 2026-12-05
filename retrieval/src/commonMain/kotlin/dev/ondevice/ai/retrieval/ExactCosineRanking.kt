package dev.ondevice.ai.retrieval

import kotlin.math.sqrt

/** Bounded global top-k ranking using Double products. Offers must have unique stable chunk IDs. */
public class ExactCosineRanking(
    private val query: EmbeddingVector,
    private val limit: Int,
    private val minimumScore: Double = -1.0,
) {
    private val querySquaredNorm: Double = squaredNorm(query)
    private val best: MutableList<RetrievalMatch> = mutableListOf()

    init {
        require(limit in 1..50) { "Retrieval limit must be between one and 50" }
        require(
            minimumScore.isFinite() && minimumScore in -1.0..1.0,
        ) { "Minimum cosine score must be finite and between minus one and one" }
    }

    public fun offer(
        documentId: DocumentId,
        documentRevision: String,
        sourceDigest: String,
        chunk: TextChunk,
        vector: EmbeddingVector,
    ) {
        requireRetrievalIdentity(documentRevision)
        requireDigest(sourceDigest)
        require(vector.size == query.size) { "Embedding dimensions must match" }
        var dot = 0.0
        var norm = 0.0
        for (index in 0 until vector.size) {
            val component = vector[index].toDouble()
            dot += query[index].toDouble() * component
            norm += component * component
        }
        // Float32's finite/nonzero range and the dimension ceiling ensure that
        // these Double products cannot overflow or underflow to a zero norm.
        val score = (dot / sqrt(querySquaredNorm * norm)).coerceIn(-1.0, 1.0)
        if (score < minimumScore) return
        var position = 0
        while (position < best.size) {
            val current = best[position]
            if (score > current.score || score == current.score && chunk.id < current.chunk.id) break
            position++
        }
        if (position >= limit) return
        best.add(position, RetrievalMatch(documentId, documentRevision, sourceDigest, chunk, score))
        if (best.size > limit) best.removeAt(best.lastIndex)
    }

    /** Returns a detached list ordered by descending cosine, then ascending chunk identity. */
    public fun matches(): List<RetrievalMatch> = best.toList()
}

private fun squaredNorm(vector: EmbeddingVector): Double {
    var result = 0.0
    for (index in 0 until vector.size) {
        val value = vector[index].toDouble()
        result += value * value
    }
    return result
}
