package dev.ondevice.ai.runtime

import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.routing.RoutingPolicy
import dev.ondevice.ai.routing.localOnly
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/** Configuration for [OnDeviceAi.initialize]. Changes after initialization have no effect. */
public class OnDeviceAiConfig internal constructor() {
    private val providers: MutableList<InferenceProvider> = mutableListOf()

    /** Defaults to on-device execution. Remote destinations require explicit authorization. */
    public var policy: RoutingPolicy = localOnly()

    /** The default output reserve for prompt-based calls; each request can override it. */
    public var maxOutputTokens: Int = 256
        set(value) {
            require(value > 0) { "Maximum output tokens must be positive" }
            field = value
        }

    /** Registers a borrowed provider. Initialization never probes, downloads, or loads it. */
    public fun provider(provider: InferenceProvider) {
        providers.add(provider)
    }

    internal fun snapshot(): InitializedAi {
        require(providers.isNotEmpty()) { "Register at least one inference provider" }
        return InitializedAi(
            HybridAi(providers.toList()),
            RoutingPolicy(policy.allowedCloudProviders, policy.maxAttempts, policy.safetyMarginTokens),
            maxOutputTokens,
        )
    }
}

/**
 * Application-wide entry point: initialize once, then call [generate] or [stream].
 *
 * Initialization registers providers and defaults without invoking provider operations or loading
 * models. Providers remain application-owned. Model loading, unloading, availability, and downloads
 * retain their explicit adapter contracts. Use [HybridAi] directly for independent clients.
 *
 * Each operation captures its configuration. A previously created stream cannot run after
 * [shutdown], including after a later initialization. Cancel and join active requests before
 * shutdown; the singleton owns no background coroutine scope and never releases borrowed providers.
 */
public object OnDeviceAi {
    private val initialized: MutableStateFlow<InitializedAi?> = MutableStateFlow(null)

    /** Whether an application-wide configuration has been installed. */
    public val isInitialized: Boolean get() = initialized.value != null

    /** Registers one provider with optional application defaults. */
    public fun initialize(
        provider: InferenceProvider,
        maxOutputTokens: Int = 256,
        policy: RoutingPolicy = localOnly(),
    ) {
        initialize {
            provider(provider)
            this.maxOutputTokens = maxOutputTokens
            this.policy = policy
        }
    }

    /**
     * Installs one immutable configuration atomically. Duplicate initialization is a configuration
     * error. A failed builder or invalid provider registry leaves the previous state unchanged.
     * The builder runs on the caller's thread and should only configure existing providers.
     */
    public fun initialize(configure: OnDeviceAiConfig.() -> Unit) {
        check(!isInitialized) { "OnDeviceAi is already initialized" }
        val configuration = OnDeviceAiConfig().apply(configure).snapshot()
        check(initialized.compareAndSet(null, configuration)) { "OnDeviceAi is already initialized" }
    }

    /** Generates text using the configured defaults unless overridden by this call. */
    public suspend fun generate(
        prompt: String,
        policy: RoutingPolicy? = null,
        maxOutputTokens: Int? = null,
    ): InferenceResult<TextResponse> {
        val active = requireInitialized()
        return generate(active, GenerationRequest(prompt, maxOutputTokens ?: active.maxOutputTokens), policy ?: active.policy)
    }

    /** Generates an explicit request, including its output reserve and optional native constraint. */
    public suspend fun generate(
        request: GenerationRequest,
        policy: RoutingPolicy? = null,
    ): InferenceResult<TextResponse> {
        val active = requireInitialized()
        return generate(active, request, policy ?: active.policy)
    }

    /**
     * Creates a cold stream pinned to the current configuration. No provider is called until
     * collection. Every collection starts a new execution and preserves cumulative text events.
     */
    public fun stream(
        prompt: String,
        policy: RoutingPolicy? = null,
        maxOutputTokens: Int? = null,
    ): Flow<InferenceEvent> {
        val active = requireInitialized()
        return stream(active, GenerationRequest(prompt, maxOutputTokens ?: active.maxOutputTokens), policy ?: active.policy)
    }

    /** Creates a configuration-pinned cold stream for an explicit request. */
    public fun stream(
        request: GenerationRequest,
        policy: RoutingPolicy? = null,
    ): Flow<InferenceEvent> {
        val active = requireInitialized()
        return stream(active, request, policy ?: active.policy)
    }

    /**
     * Clears an idle configuration. Calling before initialization is harmless; active requests make
     * this a configuration error. Cancel and join their caller-owned jobs first. This method does
     * not unload or close providers; their owner can do so after requests have drained.
     */
    public fun shutdown() {
        val active = initialized.value ?: return
        active.stopIfIdle()
        initialized.compareAndSet(active, null)
    }

    private fun requireInitialized(): InitializedAi =
        checkNotNull(initialized.value) { "Call OnDeviceAi.initialize before using the library" }

    private suspend fun generate(
        active: InitializedAi,
        request: GenerationRequest,
        policy: RoutingPolicy,
    ): InferenceResult<TextResponse> {
        active.acquire()
        return try {
            active.client.generate(request, policy)
        } finally {
            active.release()
        }
    }

    private fun stream(
        active: InitializedAi,
        request: GenerationRequest,
        policy: RoutingPolicy,
    ): Flow<InferenceEvent> =
        flow {
            active.acquire()
            try {
                emitAll(active.client.stream(request, policy))
            } finally {
                active.release()
            }
        }
}

internal class InitializedAi(
    val client: HybridAi,
    val policy: RoutingPolicy,
    val maxOutputTokens: Int,
) {
    private val usage = MutableStateFlow(Usage(accepting = true, requests = 0))

    fun acquire() {
        while (true) {
            val previous = usage.value
            check(previous.accepting) { "This OnDeviceAi configuration has been shut down" }
            check(previous.requests < Int.MAX_VALUE) { "Too many active inference requests" }
            if (usage.compareAndSet(previous, previous.copy(requests = previous.requests + 1))) return
        }
    }

    fun release() {
        while (true) {
            val previous = usage.value
            check(previous.requests > 0) { "No active inference request to release" }
            if (usage.compareAndSet(previous, previous.copy(requests = previous.requests - 1))) return
        }
    }

    fun stopIfIdle() {
        while (true) {
            val previous = usage.value
            check(previous.requests == 0) { "Cancel and join active OnDeviceAi requests before shutdown" }
            if (!previous.accepting || usage.compareAndSet(previous, previous.copy(accepting = false))) return
        }
    }

    private data class Usage(
        val accepting: Boolean,
        val requests: Int,
    )
}
