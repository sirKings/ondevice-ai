package dev.ondevice.ai.sample

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForegroundTrackerTest {
    @Test
    fun modernAndroidRequiresTopResumedEvenWhenTheWindowIsFocused() {
        val tracker = ForegroundTracker(supportsTopResumed = true)
        tracker.setResumed(true)
        tracker.setWindowFocused(true)
        assertFalse(tracker.isActive)

        tracker.setTopResumed(true)
        assertTrue(tracker.isActive)
        tracker.setTopResumed(false)
        assertFalse(tracker.isActive)
    }

    @Test
    fun modernAndroidKeepsTopResumedActivityActiveDuringTransientFocusLoss() {
        val tracker = ForegroundTracker(supportsTopResumed = true)
        tracker.setTopResumed(true)
        tracker.setResumed(true)
        tracker.setWindowFocused(true)
        assertTrue(tracker.isActive)

        tracker.setWindowFocused(false)
        assertTrue(tracker.isActive)
        tracker.setTopResumed(false)
        assertFalse(tracker.isActive)
    }

    @Test
    fun pauseDeniesExecutionDespiteLateTopResumedOrFocusCallbacks() {
        val tracker = ForegroundTracker(supportsTopResumed = true)
        tracker.setResumed(true)
        tracker.setTopResumed(true)
        assertTrue(tracker.isActive)

        tracker.setResumed(false)
        assertFalse(tracker.isActive)
        tracker.setTopResumed(true)
        tracker.setWindowFocused(true)
        assertFalse(tracker.isActive)
        tracker.setTopResumed(false)
        tracker.setResumed(true)
        assertFalse(tracker.isActive)
    }

    @Test
    fun olderAndroidUsesWindowFocusAndIgnoresTopResumedSignals() {
        val tracker = ForegroundTracker(supportsTopResumed = false)
        tracker.setTopResumed(true)
        tracker.setResumed(true)
        assertFalse(tracker.isActive)

        tracker.setWindowFocused(true)
        assertTrue(tracker.isActive)
        tracker.setTopResumed(false)
        assertTrue(tracker.isActive)
        tracker.setWindowFocused(false)
        assertFalse(tracker.isActive)
        tracker.setWindowFocused(true)
        tracker.setResumed(false)
        assertFalse(tracker.isActive)
    }
}
