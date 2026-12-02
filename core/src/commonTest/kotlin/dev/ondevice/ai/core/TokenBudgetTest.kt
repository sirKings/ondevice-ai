package dev.ondevice.ai.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TokenBudgetTest {
    @Test
    fun includesOutputAndDefaultSafetyReserveAtTheBoundary() {
        assertTrue(TokenBudget.fits(inputTokens = 3_776, outputTokens = 256, contextWindowTokens = 4_096))
        assertFalse(TokenBudget.fits(inputTokens = 3_777, outputTokens = 256, contextWindowTokens = 4_096))
    }

    @Test
    fun supportsExplicitZeroMarginAndEmptyInput() {
        assertTrue(TokenBudget.fits(0, 1, 1, 0))
        assertFalse(TokenBudget.fits(0, 1, 1, 1))
    }

    @Test
    fun widenedArithmeticRejectsIntegerOverflow() {
        assertFalse(TokenBudget.fits(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE))
        assertFalse(TokenBudget.fits(Int.MAX_VALUE, 1, Int.MAX_VALUE, 0))
        assertTrue(TokenBudget.fits(Int.MAX_VALUE - 1, 1, Int.MAX_VALUE, 0))
    }

    @Test
    fun budgetMatchesLongArithmeticAcrossInputMatrix() {
        val values = listOf(0, 1, 63, 64, 255, 256, 4_096, Int.MAX_VALUE - 1, Int.MAX_VALUE)
        for (input in values) {
            for (output in values.filter { it > 0 }) {
                for (margin in values) {
                    val expected = input.toLong() + output.toLong() + margin.toLong() <= Int.MAX_VALUE.toLong()
                    assertEquals(expected, TokenBudget.fits(input, output, Int.MAX_VALUE, margin))
                }
            }
        }
    }

    @Test
    fun rejectsInvalidArguments() {
        assertFailsWith<IllegalArgumentException> { TokenBudget.fits(-1, 1, 100) }
        assertFailsWith<IllegalArgumentException> { TokenBudget.fits(0, 0, 100) }
        assertFailsWith<IllegalArgumentException> { TokenBudget.fits(0, -1, 100) }
        assertFailsWith<IllegalArgumentException> { TokenBudget.fits(0, 1, 0) }
        assertFailsWith<IllegalArgumentException> { TokenBudget.fits(0, 1, -1) }
        assertFailsWith<IllegalArgumentException> { TokenBudget.fits(0, 1, 100, -1) }
    }
}
