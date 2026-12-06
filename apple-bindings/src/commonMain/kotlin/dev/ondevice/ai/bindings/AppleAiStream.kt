package dev.ondevice.ai.bindings

import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The terminal state delivered after Kotlin inference collection finishes cleanup. */
public enum class AppleStreamOutcome {
    COMPLETED,
    FAILED,
    CANCELLED,
}

/**
 * Swift-friendly callbacks for the global streaming API. Callbacks run on the main dispatcher.
 *
 * [onEvent] retains the core event contract, including cumulative text and safe inference failures.
 * [onFinished] runs exactly once after collection drains, including cancellation before collection
 * starts. An unexpected error is represented by [AppleStreamOutcome.FAILED] without exception text.
 * Observer implementations must return promptly and must not throw.
 */
public interface AppleStreamObserver {
    public fun onEvent(event: InferenceEvent)

    public fun onFinished(outcome: AppleStreamOutcome)
}

/** A request-owned cancellation handle. Wait for the observer's terminal callback before restarting. */
public interface AppleStreamOperation {
    /** Requests cancellation; cleanup and the terminal callback complete asynchronously. Idempotent. */
    public fun cancel()
}

/**
 * Application-owned callback bridge for Swift consumers of [OnDeviceAi.stream].
 *
 * Initialize [OnDeviceAi] once in the application entry point. This bridge does not configure the
 * singleton, authorize remote destinations, or own its borrowed providers. It owns only the jobs
 * it starts. Each operation has independent cancellation and callbacks; callers may keep one
 * operation per screen. All callbacks are dispatched asynchronously to the main thread.
 *
 * [close] cancels every owned request without waiting. Wait for their [AppleStreamObserver.onFinished]
 * callbacks before shutting down the global runtime or releasing provider resources. Requests made
 * after close finish as cancelled without invoking providers. The client cannot be reopened.
 */
public class AppleAiStream internal constructor(
    dispatcher: CoroutineDispatcher,
) {
    public constructor() : this(Dispatchers.Main)

    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)

    /** Whether this bridge has been closed. Existing requests may still be draining. */
    public val isClosed: Boolean get() = !owner.isActive

    /**
     * Queues a global-API stream on Main. Main-thread callers receive the handle before callbacks;
     * callers on other threads must allow callbacks to run concurrently with this call.
     */
    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    public fun stream(
        prompt: String,
        observer: AppleStreamObserver,
    ): AppleStreamOperation {
        // Preserve the global API's configuration snapshot at call time, before dispatching.
        // Configuration/input failures are still delivered asynchronously as a safe outcome.
        val stream = runCatching { OnDeviceAi.stream(prompt) }
        // ATOMIC enters the try/finally even if close/cancel wins before the main dispatcher runs.
        // Main (rather than Main.immediate) prevents callbacks before Swift receives its handle.
        val job =
            scope.launch(start = CoroutineStart.ATOMIC) {
                var outcome = AppleStreamOutcome.FAILED
                try {
                    currentCoroutineContext().ensureActive()
                    stream.getOrThrow().collect { event ->
                        currentCoroutineContext().ensureActive()
                        when (event) {
                            is InferenceEvent.Completed -> outcome = AppleStreamOutcome.COMPLETED
                            is InferenceEvent.Failed -> outcome = AppleStreamOutcome.FAILED
                            else -> Unit
                        }
                        observer.onEvent(event)
                    }
                } catch (_: CancellationException) {
                    outcome = AppleStreamOutcome.CANCELLED
                } catch (_: Throwable) {
                    outcome = AppleStreamOutcome.FAILED
                } finally {
                    withContext(NonCancellable) {
                        observer.onFinished(outcome)
                    }
                }
            }
        return JobStreamOperation(job)
    }

    /** Requests cancellation of all this bridge's jobs; never shuts down the global runtime. */
    public fun close() {
        owner.cancel()
    }
}

private class JobStreamOperation(
    private val job: Job,
) : AppleStreamOperation {
    override fun cancel() {
        job.cancel()
    }
}
