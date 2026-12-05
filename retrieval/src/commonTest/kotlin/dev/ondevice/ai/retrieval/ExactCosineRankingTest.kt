package dev.ondevice.ai.retrieval

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ExactCosineRankingTest {
    @Test
    fun sortsPositiveOrthogonalAndNegativeScoresWithoutDroppingNegativeMatches() {
        val ranking = ExactCosineRanking(vector(1f, 0f), 4)
        offer(ranking, 4, vector(-1f, 0f))
        offer(ranking, 3, vector(0f, 1f))
        offer(ranking, 2, vector(1f, 1f))
        offer(ranking, 1, vector(1f, 0f))
        val results = ranking.matches()
        assertEquals(listOf(1, 2, 3, 4).map(::identity), results.map { it.chunk.id })
        assertEquals(1.0, results[0].score, 1e-15)
        assertEquals(1.0 / kotlin.math.sqrt(2.0), results[1].score, 1e-15)
        assertEquals(0.0, results[2].score, 1e-15)
        assertEquals(-1.0, results[3].score, 1e-15)
    }

    @Test
    fun equalScoresUseGlobalChunkIdentityRegardlessOfInsertionOrder() {
        for (order in listOf(listOf(9, 2, 5, 1), listOf(1, 5, 2, 9))) {
            val ranking = ExactCosineRanking(vector(1f, 1f), 2)
            order.forEach { offer(ranking, it, vector(2f, 2f)) }
            assertEquals(listOf(identity(1), identity(2)), ranking.matches().map { it.chunk.id })
        }
    }

    @Test
    fun inclusiveThresholdAndCapacityOneChooseTheBestResult() {
        val ranking = ExactCosineRanking(vector(1f, 0f), 1, minimumScore = 0.0)
        offer(ranking, 1, vector(-1f, 0f))
        assertTrue(ranking.matches().isEmpty())
        offer(ranking, 3, vector(0f, 1f))
        assertEquals(0.0, ranking.matches().single().score)
        offer(ranking, 2, vector(1f, 0f))
        assertEquals(
            identity(2),
            ranking
                .matches()
                .single()
                .chunk.id,
        )
        val exact = ExactCosineRanking(vector(1f, 0f), 3, minimumScore = 1.0)
        offer(exact, 1, vector(1f, 0f))
        offer(exact, 2, vector(1f, 1f))
        assertEquals(listOf(identity(1)), exact.matches().map { it.chunk.id })
    }

    @Test
    fun finiteFloatExtremesDoNotOverflowOrUnderflowDuringProducts() {
        for (component in listOf(Float.MAX_VALUE, Float.MIN_VALUE)) {
            val query = vector(component, component)
            val ranking = ExactCosineRanking(query, 2)
            offer(ranking, 1, query)
            offer(ranking, 2, vector(-component, -component))
            assertEquals(1.0, ranking.matches()[0].score, 1e-15)
            assertEquals(-1.0, ranking.matches()[1].score, 1e-15)
            assertTrue(ranking.matches().all { it.score.isFinite() })
        }
    }

    @Test
    fun mixedExtremeMagnitudesRetainTinyPositiveCosineInsteadOfFloatOverflow() {
        val largest = Float.MAX_VALUE.toDouble()
        val smallest = Float.MIN_VALUE.toDouble()
        val expected = (2 * largest * smallest) / (largest * largest + smallest * smallest)
        val ranking = ExactCosineRanking(vector(Float.MAX_VALUE, Float.MIN_VALUE), 1)
        offer(ranking, 1, vector(Float.MIN_VALUE, Float.MAX_VALUE))
        val score = ranking.matches().single().score
        assertTrue(score > 0.0)
        assertEquals(expected, score, expected * 1e-12)
    }

    @Test
    fun maximumDimensionAndOpposingComponentsRemainFiniteAndClamped() {
        val query = EmbeddingVector(FloatArray(4_096) { Float.MAX_VALUE })
        val ranking = ExactCosineRanking(query, 2)
        offer(ranking, 1, query)
        offer(ranking, 2, EmbeddingVector(FloatArray(4_096) { if (it % 2 == 0) Float.MAX_VALUE else -Float.MAX_VALUE }))
        assertEquals(1.0, ranking.matches().first().score, 1e-14)
        assertEquals(0.0, ranking.matches().last().score, 1e-14)
        assertTrue(ranking.matches().all { it.score in -1.0..1.0 })
    }

    @Test
    fun manyOffersRetainGlobalTopKAndExportedListsAreDetached() {
        val ranking = ExactCosineRanking(vector(1f, 0f), 3)
        offer(ranking, 0, vector(0f, 1f))
        val earlier = ranking.matches()
        for (id in 1..999) offer(ranking, id, vector(id.toFloat(), 1f))
        assertEquals(listOf(identity(999), identity(998), identity(997)), ranking.matches().map { it.chunk.id })
        assertEquals(listOf(identity(0)), earlier.map { it.chunk.id })
        assertEquals(3, ranking.matches().size)
    }

    @Test
    fun invalidConfigurationDimensionsAndCitationMetadataFailBeforeSelection() {
        val query = vector(1f, 0f)
        for (limit in listOf(-1, 0, 51)) assertFailsWith<IllegalArgumentException> { ExactCosineRanking(query, limit) }
        for (score in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.01, 1.01)) {
            assertFailsWith<IllegalArgumentException> { ExactCosineRanking(query, 1, score) }
        }
        val ranking = ExactCosineRanking(query, 1, minimumScore = 1.0)
        assertFailsWith<IllegalArgumentException> { offer(ranking, 1, vector(1f)) }
        assertFailsWith<IllegalArgumentException> { ranking.offer(DocumentId("document"), "", digest, chunk(1), vector(-1f, 0f)) }
        assertFailsWith<IllegalArgumentException> {
            ranking.offer(
                DocumentId("document"),
                "revision",
                "invalid",
                chunk(1),
                vector(-1f, 0f),
            )
        }
        assertTrue(ranking.matches().isEmpty())
    }

    private fun offer(
        ranking: ExactCosineRanking,
        id: Int,
        embedding: EmbeddingVector,
    ) {
        ranking.offer(DocumentId("document-$id"), "revision-$id", digest, chunk(id), embedding)
    }

    private fun chunk(id: Int): TextChunk = TextChunk(identity(id), 0, 0, 1, "x")

    private fun identity(id: Int): String = id.toString(16).padStart(64, '0')

    private fun vector(vararg values: Float): EmbeddingVector = EmbeddingVector(values)

    private val digest = sourceTextDigest("x")
}
