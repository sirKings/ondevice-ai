package dev.ondevice.ai.apple

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ConstrainedInferenceProvider
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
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
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Adapts an injected Swift backend to the common inference contract.
 *
 * The provider has a fixed identity and destination determined by [AppleBackend.mode].
 * A PCC backend always reports [ExecutionLocation.REMOTE]. Every collection starts a
 * new native operation, and completion, failure, or cancellation releases its handle.
 * Swift callbacks are bounded; overflow fails explicitly rather than dropping output.
 *
 * Native adapters remain trusted code. Invoke this provider through the shared router
 * to enforce request privacy before token counting or generation.
 */
public class AppleProvider(
    private val backend: AppleBackend,
    private val bufferCapacity: Int = 8,
    private val maximumResponseCharacters: Int = 262_144,
) : ConstrainedInferenceProvider {
    /** Platform factories are supplied by the iOS artifact. */
    @Suppress("ktlint:standard:no-empty-class-body")
    public companion object {}

    private val mode: AppleModelMode = backend.mode

    public override val descriptor: ProviderDescriptor =
        when (mode) {
            AppleModelMode.ON_DEVICE -> ProviderDescriptor(ProviderId("apple-on-device"), ExecutionLocation.ON_DEVICE)
            AppleModelMode.PRIVATE_CLOUD_COMPUTE -> ProviderDescriptor(ProviderId("apple-pcc"), ExecutionLocation.REMOTE)
        }

    init {
        require(bufferCapacity > 0) { "Callback buffer capacity must be positive" }
        require(maximumResponseCharacters > 0) { "Response character limit must be positive" }
    }

    /** Gets content-free native availability and the current model context capacity. */
    public override suspend fun status(): ProviderStatus {
        currentCoroutineContext().ensureActive()
        checkMode()
        return awaitOperation { resolve, reject ->
            backend.status(
                object : AppleStatusCallback {
                    override fun onStatus(
                        availability: AppleAvailability,
                        contextWindowTokens: Int,
                    ) {
                        if (contextWindowTokens <= 0) {
                            reject(FailureReason.PROTOCOL_VIOLATION)
                        } else {
                            resolve(
                                ProviderStatus(
                                    availability.toCore(),
                                    ProviderCapabilities(
                                        contextWindowTokens,
                                        features =
                                            if (backend is AppleStructuredBackend) {
                                                setOf(Capability.TEXT_GENERATION, Capability.STREAMING, Capability.STRUCTURED_OUTPUT)
                                            } else {
                                                setOf(Capability.TEXT_GENERATION, Capability.STREAMING)
                                            },
                                    ),
                                ),
                            )
                        }
                    }

                    override fun onFailure(reason: FailureReason) = reject(reason)
                },
            )
        }
    }

    public override suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport {
        currentCoroutineContext().ensureActive()
        checkMode()
        if (JsonConstraintRequirement.WIDE_INTEGER in constraint.requirements) {
            return ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE)
        }
        if (JsonConstraintRequirement.CHARACTER in constraint.requirements) {
            return ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE)
        }
        val structured =
            backend as? AppleStructuredBackend
                ?: return ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNAVAILABLE_BACKEND)
        return awaitOperation { resolve, reject ->
            structured.checkSchema(
                constraint.schemaJson,
                object : AppleSchemaCallback {
                    override fun onSupported() = resolve(ConstraintSupport.Supported)

                    override fun onUnsupported(reason: ConstraintUnsupportedReason) = resolve(ConstraintSupport.Unsupported(reason))

                    override fun onFailure(reason: FailureReason) = reject(reason)
                },
            )
        }
    }

    /** Counts the fresh text request; native exactness is preserved in the result. */
    public override suspend fun countTokens(request: GenerationRequest): TokenCount {
        currentCoroutineContext().ensureActive()
        checkMode()
        val constraint = request.outputConstraint
        if (constraint != null) requireSupported(constraint)
        return awaitOperation { resolve, reject ->
            val callback =
                object : AppleTokenCountCallback {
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
            if (constraint == null) {
                backend.countTokens(request.prompt, callback)
            } else {
                (backend as AppleStructuredBackend).countStructuredTokens(request.prompt, constraint.schemaJson, callback)
            }
        }
    }

    /** Cold bounded stream of cumulative native snapshots. Consumer errors propagate. */
    public override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        callbackFlow {
            currentCoroutineContext().ensureActive()
            checkMode()
            val constraint = request.outputConstraint
            if (constraint != null) requireSupported(constraint)
            val slot = OperationSlot()
            val terminal = MutableStateFlow(false)

            fun fail(reason: FailureReason) {
                if (terminal.compareAndSet(false, true)) {
                    close(exception(reason))
                    slot.close()
                }
            }

            val callback =
                object : AppleStreamCallback {
                    override fun onSnapshot(text: String) {
                        if (terminal.value) return
                        if (text.length > maximumResponseCharacters) {
                            fail(FailureReason.INVALID_OUTPUT)
                        } else {
                            val sent = trySend(ProviderEvent.TextSnapshot(text))
                            if (sent.isFailure && !sent.isClosed) fail(FailureReason.PROTOCOL_VIOLATION)
                        }
                    }

                    override fun onCompleted(
                        inputTokens: Int,
                        outputTokens: Int,
                    ) {
                        if (inputTokens < -1 || outputTokens < -1) {
                            fail(FailureReason.PROTOCOL_VIOLATION)
                        } else if (terminal.compareAndSet(false, true)) {
                            val sent =
                                trySend(
                                    ProviderEvent.Completed(
                                        TokenUsage(inputTokens.takeIf { it >= 0 }, outputTokens.takeIf { it >= 0 }),
                                    ),
                                )
                            if (sent.isFailure && !sent.isClosed) {
                                close(exception(FailureReason.PROTOCOL_VIOLATION))
                            } else {
                                close()
                            }
                            slot.close()
                        }
                    }

                    override fun onFailure(reason: FailureReason) = fail(reason)
                }

            try {
                slot.install(
                    if (constraint == null) {
                        backend.stream(request.prompt, request.maxOutputTokens, callback)
                    } else {
                        (backend as AppleStructuredBackend).streamStructured(
                            request.prompt,
                            constraint.schemaJson,
                            request.maxOutputTokens,
                            callback,
                        )
                    },
                )
            } catch (failure: Throwable) {
                slot.close()
                throw failure
            }
            awaitClose {
                terminal.value = true
                slot.close()
            }
        }.buffer(bufferCapacity)

    private suspend fun <T> awaitOperation(start: (resolve: (T) -> Unit, reject: (FailureReason) -> Unit) -> AppleOperation): T {
        val slot = OperationSlot()
        return try {
            suspendCancellableCoroutine { continuation ->
                val resolved = MutableStateFlow(false)
                continuation.invokeOnCancellation {
                    resolved.value = true
                    slot.close()
                }
                slot.install(
                    start(
                        { value ->
                            if (resolved.compareAndSet(false, true)) continuation.resume(value)
                        },
                        { reason ->
                            if (resolved.compareAndSet(false, true)) {
                                continuation.resumeWithException(exception(reason))
                            }
                        },
                    ),
                )
            }
        } finally {
            slot.close()
        }
    }

    private fun exception(reason: FailureReason): ProviderException = ProviderException(ProviderFailure(descriptor.id, reason))

    private suspend fun requireSupported(constraint: JsonOutputConstraint) {
        if (checkConstraint(constraint) !is ConstraintSupport.Supported) throw exception(FailureReason.INVALID_REQUEST)
    }

    private fun checkMode() {
        if (backend.mode != mode) throw exception(FailureReason.PROTOCOL_VIOLATION)
    }
}

private fun AppleAvailability.toCore(): ProviderAvailability =
    when (this) {
        AppleAvailability.AVAILABLE -> ProviderAvailability.Available
        AppleAvailability.UNSUPPORTED_DEVICE -> ProviderAvailability.Unavailable(UnavailableReason.UNSUPPORTED_DEVICE)
        AppleAvailability.NOT_READY, AppleAvailability.NOT_ENABLED ->
            ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY)
        AppleAvailability.MISSING_ENTITLEMENT -> ProviderAvailability.Unavailable(UnavailableReason.MISSING_ENTITLEMENT)
        AppleAvailability.QUOTA_EXHAUSTED -> ProviderAvailability.Unavailable(UnavailableReason.QUOTA_EXHAUSTED)
    }

private class OperationSlot {
    private val state = MutableStateFlow<SlotState>(SlotState.Pending)

    fun install(operation: AppleOperation) {
        if (!state.compareAndSet(SlotState.Pending, SlotState.Active(operation))) operation.cancel()
    }

    fun close() {
        val previous = state.getAndUpdate { SlotState.Closed }
        if (previous is SlotState.Active) previous.operation.cancel()
    }
}

private sealed interface SlotState {
    data object Pending : SlotState

    class Active(
        val operation: AppleOperation,
    ) : SlotState

    data object Closed : SlotState
}
