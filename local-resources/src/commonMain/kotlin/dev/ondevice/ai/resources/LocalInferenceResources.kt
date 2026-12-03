package dev.ondevice.ai.resources

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Shared admission control for estimated model residency and local execution.
 *
 * An application should inject one instance into all local generation, embedding,
 * and compression adapters that share a resource budget. Reservations track caller
 * estimates; they are not measurements or an operating-system memory limit. Include
 * model weights, native context/KV buffers, and expected runtime overhead in estimates.
 *
 * Memory leases and execution permits are independent. Hold a model's lease for its
 * entire resident lifetime, including cancellation cleanup. Use [withExecution] for
 * operations that compete for CPU/GPU resources. This class does not own native
 * handles, stop inference, unload models, or schedule work after the app is suspended.
 */
public class LocalInferenceResources(
    public val maxResidentBytes: Long,
    maxConcurrentOperations: Int = 1,
) {
    private val mutableReservedBytes: MutableStateFlow<Long> = MutableStateFlow(0L)
    private val executionPermits: Semaphore

    /**
     * Current estimated reserved bytes. Notifications are conflated; enforcement uses
     * atomic state directly and does not depend on observers receiving every update.
     */
    public val reservedBytes: StateFlow<Long> = mutableReservedBytes.asStateFlow()

    init {
        require(maxResidentBytes > 0) { "Resident memory budget must be positive" }
        require(maxConcurrentOperations > 0) { "Execution concurrency must be positive" }
        executionPermits = Semaphore(maxConcurrentOperations)
    }

    /**
     * Atomically reserves [bytes], or returns null when the remaining budget is too small.
     * Allocation does not wait or evict another model. The caller must close the returned
     * lease only after native teardown is confirmed. [bytes] must be positive.
     */
    public fun tryReserve(bytes: Long): ModelMemoryLease? {
        require(bytes > 0) { "Reservation size must be positive" }
        while (true) {
            val current = mutableReservedBytes.value
            // Subtract before comparing to avoid overflow even for Long.MAX_VALUE budgets.
            if (bytes > maxResidentBytes - current) return null
            if (mutableReservedBytes.compareAndSet(current, current + bytes)) {
                return ModelMemoryLease(bytes) { release(bytes) }
            }
        }
    }

    /**
     * Runs [block] while holding an execution permit. Waiting is cancellable; every
     * successful acquisition is released on return, failure, or cancellation. Blocking
     * native work must be dispatched and cancelled by the adapter itself. No memory
     * reservation is automatically acquired or released by this function.
     * Permits are not reentrant; do not acquire this instance again from inside [block].
     */
    public suspend fun <T> withExecution(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        return executionPermits.withPermit {
            currentCoroutineContext().ensureActive()
            val result = block()
            currentCoroutineContext().ensureActive()
            result
        }
    }

    private fun release(bytes: Long) {
        while (true) {
            val current = mutableReservedBytes.value
            check(current >= bytes) { "Reservation accounting is inconsistent" }
            if (mutableReservedBytes.compareAndSet(current, current - bytes)) return
        }
    }
}
