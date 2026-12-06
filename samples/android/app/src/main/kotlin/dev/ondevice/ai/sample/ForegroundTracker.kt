package dev.ondevice.ai.sample

import java.util.concurrent.atomic.AtomicBoolean

/** Activity-owned signals; no Activity is retained by a provider or application service. */
class ForegroundTracker(
    private val supportsTopResumed: Boolean,
) {
    private var resumed = false
    private var focused = false
    private var topResumed = false
    private val allowed = AtomicBoolean(false)

    val isActive: Boolean get() = allowed.get()

    fun setResumed(value: Boolean) {
        resumed = value
        update()
    }

    fun setWindowFocused(value: Boolean) {
        focused = value
        update()
    }

    fun setTopResumed(value: Boolean) {
        topResumed = value
        update()
    }

    private fun update() {
        allowed.set(resumed && if (supportsTopResumed) topResumed else focused)
    }
}
