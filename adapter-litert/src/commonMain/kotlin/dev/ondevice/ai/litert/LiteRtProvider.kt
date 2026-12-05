package dev.ondevice.ai.litert

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ConstrainedInferenceProvider
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.JsonConstraintRequirement
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.resources.ModelMemoryLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public enum class LiteRtModelState {
    UNLOADED,
    LOADING,
    READY,
    UNLOADING,

    /** Native teardown failed; retry [LiteRtProvider.unload] before loading or generating. */
    CLEANUP_REQUIRED,
}

/**
 * Explicitly loaded, local-only inference over a trusted installed model.
 * Share [resources] across downloaded providers. The model's estimated memory stays reserved until native
 * teardown succeeds. Status never downloads or loads a model. Streams are cold, bounded, and serialized;
 * overflow fails explicitly. Cancellation waits for native cleanup before releasing execution capacity.
 */
public class LiteRtProvider(
    private val backend: LiteRtBackend,
    public val model: LiteRtModel,
    private val resources: LocalInferenceResources,
    providerId: ProviderId = ProviderId("litert-local"),
    private val bufferCapacity: Int = 32,
    private val maximumResponseCharacters: Int = 262_144,
) : ConstrainedInferenceProvider {
    public override val descriptor: ProviderDescriptor = ProviderDescriptor(providerId, ExecutionLocation.ON_DEVICE)
    private val mutableState = MutableStateFlow(LiteRtModelState.UNLOADED)
    public val state: StateFlow<LiteRtModelState> = mutableState.asStateFlow()
    private val mutex = Mutex()
    private var lease: ModelMemoryLease? = null
    private val capabilities =
        ProviderCapabilities(
            model.contextWindowTokens,
            model.maxOutputTokens,
            buildSet {
                add(Capability.TEXT_GENERATION)
                add(Capability.STREAMING)
                if (backend is LiteRtStructuredBackend) add(Capability.STRUCTURED_OUTPUT)
            },
        )

    init {
        require(bufferCapacity > 0) { "Callback buffer capacity must be positive" }
        require(maximumResponseCharacters > 0) { "Response character limit must be positive" }
    }

    /** Loads only on explicit application request. Repeated successful loads are idempotent. */
    public suspend fun load(): InferenceResult<Unit> =
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (state.value == LiteRtModelState.READY) return@withLock InferenceResult.Success(Unit)
            if (state.value != LiteRtModelState.UNLOADED) return@withLock failed(FailureReason.UNAVAILABLE)
            lease = resources.tryReserve(model.estimatedResidentBytes) ?: return@withLock failed(FailureReason.UNAVAILABLE)
            mutableState.value = LiteRtModelState.LOADING
            try {
                val result = resources.withExecution { completion { backend.load(model, it) } }
                when (result) {
                    is NativeResult.Success -> mutableState.value = LiteRtModelState.READY
                    is NativeResult.Failed -> withContext(NonCancellable) { cleanup() }
                }
                result.toPublic()
            } catch (failure: Throwable) {
                // A successful native load can race a cancelled coroutine's resumption.
                withContext(NonCancellable) {
                    try {
                        cleanup()
                    } catch (cleanupFailure: Throwable) {
                        mutableState.value = LiteRtModelState.CLEANUP_REQUIRED
                        failure.addSuppressed(cleanupFailure)
                    }
                }
                throw failure
            }
        }

    /** Drains native ownership before releasing the reservation; failed cleanup retains the reservation. */
    public suspend fun unload(): InferenceResult<Unit> =
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            val result = withContext(NonCancellable) { cleanup() }
            currentCoroutineContext().ensureActive()
            result.toPublic()
        }

    public override suspend fun status(): ProviderStatus {
        currentCoroutineContext().ensureActive()
        return ProviderStatus(
            if (state.value == LiteRtModelState.READY) {
                ProviderAvailability.Available
            } else {
                ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY)
            },
            capabilities,
        )
    }

    public override suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport {
        currentCoroutineContext().ensureActive()
        return when {
            JsonConstraintRequirement.WIDE_INTEGER in constraint.requirements ->
                ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE)
            JsonConstraintRequirement.CHARACTER in constraint.requirements ->
                ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE)
            backend !is LiteRtStructuredBackend ->
                ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNAVAILABLE_BACKEND)
            else -> ConstraintSupport.Supported
        }
    }

    public override suspend fun countTokens(request: GenerationRequest): TokenCount =
        mutex.withLock {
            requireReady()
            if (!supportsRequest(request)) throw exception(FailureReason.INVALID_REQUEST)
            resources.withExecution {
                when (
                    val result =
                        awaitOperation<TokenCount> { resolve, reject ->
                            val callback =
                                object : LiteRtTokenCountCallback {
                                    override fun onCount(
                                        tokens: Int,
                                        exact: Boolean,
                                    ) {
                                        if (tokens < 0) {
                                            reject(FailureReason.PROTOCOL_VIOLATION)
                                        } else {
                                            resolve(TokenCount(tokens, if (exact) TokenAccuracy.EXACT else TokenAccuracy.ESTIMATED))
                                        }
                                    }

                                    override fun onFailure(reason: FailureReason) = reject(reason)
                                }
                            val constraint = request.outputConstraint
                            if (constraint == null) {
                                backend.countTokens(request.prompt, callback)
                            } else {
                                (backend as LiteRtStructuredBackend).countStructuredTokens(request.prompt, constraint.schemaJson, callback)
                            }
                        }
                ) {
                    is NativeResult.Success -> result.value
                    is NativeResult.Failed -> throw exception(result.reason)
                }
            }
        }

    public override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            coroutineScope {
                val events = Channel<ProviderEvent>(bufferCapacity)
                val done = CompletableDeferred<NativeResult<TokenUsage>>()
                val forcedFailure = MutableStateFlow<FailureReason?>(null)
                val characters = MutableStateFlow(0L)
                val slot = OperationSlot()

                fun fail(reason: FailureReason) {
                    if (forcedFailure.compareAndSet(null, reason)) slot.cancel()
                }
                val callback =
                    object : LiteRtStreamCallback {
                        override fun onDelta(text: String) {
                            if (done.isCompleted || forcedFailure.value != null) return
                            val total = characters.getAndUpdate { it + text.length } + text.length
                            if (total > maximumResponseCharacters) {
                                fail(FailureReason.INVALID_OUTPUT)
                            } else if (text.isNotEmpty() && events.trySend(ProviderEvent.TextDelta(text)).isFailure) {
                                fail(FailureReason.PROTOCOL_VIOLATION)
                            }
                        }

                        override fun onCompleted(
                            inputTokens: Int,
                            outputTokens: Int,
                        ) {
                            val invalid = inputTokens < -1 || outputTokens < -1 || outputTokens > request.maxOutputTokens
                            val result =
                                if (invalid) {
                                    NativeResult.Failed(FailureReason.PROTOCOL_VIOLATION)
                                } else {
                                    NativeResult.Success(TokenUsage(inputTokens.takeIf { it >= 0 }, outputTokens.takeIf { it >= 0 }))
                                }
                            if (done.complete(result)) events.close()
                        }

                        override fun onFailure(reason: FailureReason) {
                            if (done.complete(NativeResult.Failed(reason))) events.close()
                        }
                    }
                // Native ownership must not depend on the downstream collector returning from emit.
                val native =
                    launch {
                        mutex.withLock {
                            requireReady()
                            if (!supportsRequest(request)) {
                                callback.onFailure(FailureReason.INVALID_REQUEST)
                                return@withLock
                            }
                            resources.withExecution {
                                var started = false
                                try {
                                    val constraint = request.outputConstraint
                                    val operation =
                                        if (constraint == null) {
                                            backend.stream(request.prompt, request.maxOutputTokens, callback)
                                        } else {
                                            (backend as LiteRtStructuredBackend).streamStructured(
                                                request.prompt,
                                                constraint.schemaJson,
                                                request.maxOutputTokens,
                                                callback,
                                            )
                                        }
                                    started = true
                                    slot.install(operation)
                                    done.await()
                                } finally {
                                    if (started && !done.isCompleted) {
                                        slot.cancel()
                                        withContext(NonCancellable) { done.await() }
                                    }
                                }
                            }
                        }
                    }
                try {
                    for (event in events) emit(event)
                    native.join()
                    val result = done.await()
                    val failureReason = forcedFailure.value ?: (result as? NativeResult.Failed)?.reason
                    if (failureReason != null) {
                        emit(ProviderEvent.Failed(failure(failureReason)))
                    } else {
                        emit(ProviderEvent.Completed((result as NativeResult.Success).value))
                    }
                } finally {
                    events.cancel()
                    native.cancel()
                    withContext(NonCancellable) { native.join() }
                }
            }
        }

    private suspend fun cleanup(): NativeResult<Unit> {
        if (lease == null) return NativeResult.Success(Unit)
        mutableState.value = LiteRtModelState.UNLOADING
        val result =
            try {
                resources.withExecution { completion { backend.unload(it) } }
            } catch (failure: Throwable) {
                mutableState.value = LiteRtModelState.CLEANUP_REQUIRED
                throw failure
            }
        if (result is NativeResult.Success) {
            releaseMemory()
        } else {
            mutableState.value = LiteRtModelState.CLEANUP_REQUIRED
        }
        return result
    }

    private suspend fun supportsRequest(request: GenerationRequest): Boolean =
        request.maxOutputTokens <= model.maxOutputTokens &&
            capabilities.features.containsAll(request.requiredCapabilities) &&
            (request.outputConstraint?.let { checkConstraint(it) == ConstraintSupport.Supported } ?: true)

    private fun releaseMemory() {
        lease?.close()
        lease = null
        mutableState.value = LiteRtModelState.UNLOADED
    }

    private suspend fun requireReady() {
        currentCoroutineContext().ensureActive()
        if (state.value != LiteRtModelState.READY) throw exception(FailureReason.UNAVAILABLE)
    }

    private suspend fun completion(start: (LiteRtCompletionCallback) -> LiteRtOperation): NativeResult<Unit> =
        awaitOperation { resolve, reject ->
            start(
                object : LiteRtCompletionCallback {
                    override fun onSuccess() = resolve(Unit)

                    override fun onFailure(reason: FailureReason) = reject(reason)
                },
            )
        }

    private suspend fun <T> awaitOperation(start: ((T) -> Unit, (FailureReason) -> Unit) -> LiteRtOperation): NativeResult<T> {
        val done = CompletableDeferred<NativeResult<T>>()
        val operation =
            start({
                done.complete(NativeResult.Success(it))
            }, {
                done.complete(NativeResult.Failed(it))
            })
        return try {
            done.await()
        } catch (cancelled: CancellationException) {
            operation.cancel()
            withContext(NonCancellable) { done.await() }
            throw cancelled
        }
    }

    private fun NativeResult<Unit>.toPublic(): InferenceResult<Unit> =
        when (this) {
            is NativeResult.Success -> InferenceResult.Success(Unit)
            is NativeResult.Failed -> failed(reason)
        }

    private fun failed(reason: FailureReason): InferenceResult.Failure = InferenceResult.Failure(InferenceFailure.Provider(failure(reason)))

    private fun failure(reason: FailureReason): ProviderFailure = ProviderFailure(descriptor.id, reason)

    private fun exception(reason: FailureReason): ProviderException = ProviderException(failure(reason))
}

private sealed interface NativeResult<out T> {
    data class Success<T>(
        val value: T,
    ) : NativeResult<T>

    data class Failed(
        val reason: FailureReason,
    ) : NativeResult<Nothing>
}

private class OperationSlot {
    private val state = MutableStateFlow<SlotState>(SlotState.Pending)

    fun install(operation: LiteRtOperation) {
        if (!state.compareAndSet(SlotState.Pending, SlotState.Active(operation))) operation.cancel()
    }

    fun cancel() {
        val old = state.getAndUpdate { SlotState.Cancelled }
        if (old is SlotState.Active) old.operation.cancel()
    }
}

private sealed interface SlotState {
    data object Pending : SlotState

    class Active(
        val operation: LiteRtOperation,
    ) : SlotState

    data object Cancelled : SlotState
}
