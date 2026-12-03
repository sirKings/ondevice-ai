package dev.ondevice.ai.resources

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * An estimated resident-memory reservation issued by [LocalInferenceResources].
 *
 * Keep the lease until native work has stopped and the corresponding model/context
 * resources have been released. Closing only updates admission accounting; it cannot
 * unload or cancel a model. [close] is thread-safe and idempotent.
 */
public class ModelMemoryLease internal constructor(
    public val bytes: Long,
    private val release: () -> Unit,
) : AutoCloseable {
    private val closed: MutableStateFlow<Boolean> = MutableStateFlow(false)

    /** Releases the reservation once. Duplicate or concurrent calls have no extra effect. */
    public override fun close() {
        if (closed.compareAndSet(expect = false, update = true)) release()
    }
}
