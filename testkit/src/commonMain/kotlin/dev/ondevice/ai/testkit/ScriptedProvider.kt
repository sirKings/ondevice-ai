package dev.ondevice.ai.testkit

import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update

/**
 * A deterministic provider for consumer tests and adapter development.
 *
 * Each collection invokes [streamBehavior] anew. The default script completes with no
 * text and unknown usage. Status and counting scripts can suspend or throw expected
 * provider errors. Instrumentation is thread-safe; injected scripts must provide their
 * own synchronization if shared mutable state is used.
 *
 * Observations retain request and output objects in memory until this fake is released.
 * Use synthetic data. They are intentionally never logged, sent, or included in this
 * provider's string representation. This class is not a production backend.
 */
public class ScriptedProvider(
    public override val descriptor: ProviderDescriptor,
    status: ProviderStatus =
        ProviderStatus(
            availability = ProviderAvailability.Available,
            capabilities = ProviderCapabilities(contextWindowTokens = 4_096),
        ),
    tokenCount: TokenCount = TokenCount(tokens = 0),
    private val statusBehavior: suspend () -> ProviderStatus = { status },
    private val tokenCountBehavior: suspend (GenerationRequest) -> TokenCount = { tokenCount },
    private val streamBehavior: (GenerationRequest) -> Flow<ProviderEvent> = {
        flowOf(ProviderEvent.Completed())
    },
) : InferenceProvider {
    private val mutableCalls: MutableStateFlow<ProviderCallCounts> = MutableStateFlow(ProviderCallCounts())
    private val mutableObservations: MutableStateFlow<List<ProviderObservation>> = MutableStateFlow(emptyList())

    /** Atomic invocation and stream-lifecycle counters. */
    public val calls: StateFlow<ProviderCallCounts> = mutableCalls.asStateFlow()

    /** Explicit observations, recorded in order at each instrumentation point. */
    public val observations: StateFlow<List<ProviderObservation>> = mutableObservations.asStateFlow()

    override suspend fun status(): ProviderStatus {
        mutableCalls.update { it.copy(statusCalls = it.statusCalls + 1) }
        record(ProviderObservation.StatusRequested)
        return statusBehavior()
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        mutableCalls.update { it.copy(tokenCountCalls = it.tokenCountCalls + 1) }
        record(ProviderObservation.TokenCountRequested(request))
        return tokenCountBehavior(request)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            mutableCalls.update {
                it.copy(streamCollections = it.streamCollections + 1, activeStreams = it.activeStreams + 1)
            }
            record(ProviderObservation.StreamCollected(request))
            try {
                streamBehavior(request).collect { event ->
                    record(ProviderObservation.EventProduced(event))
                    emit(event)
                }
            } catch (cancelled: CancellationException) {
                mutableCalls.update { it.copy(cancelledStreams = it.cancelledStreams + 1) }
                throw cancelled
            } catch (failure: Throwable) {
                mutableCalls.update { it.copy(failedStreams = it.failedStreams + 1) }
                throw failure
            } finally {
                mutableCalls.update {
                    it.copy(activeStreams = it.activeStreams - 1, finishedStreams = it.finishedStreams + 1)
                }
            }
        }

    /** Describes the fake without including request or generated content. */
    override fun toString(): String = "ScriptedProvider"

    private fun record(observation: ProviderObservation) {
        mutableObservations.update { it + observation }
    }
}

/**
 * Counts method entry and stream exit, including cancellation and exceptional exit.
 * A normally emitted [ProviderEvent.Failed] is a protocol result, not a thrown exception,
 * so it does not increment [failedStreams]. [finishedStreams] includes every exit.
 */
public data class ProviderCallCounts(
    public val statusCalls: Int = 0,
    public val tokenCountCalls: Int = 0,
    public val streamCollections: Int = 0,
    public val activeStreams: Int = 0,
    public val finishedStreams: Int = 0,
    public val cancelledStreams: Int = 0,
    public val failedStreams: Int = 0,
)

/**
 * In-memory instrumentation with content-free string representations.
 * Access [TokenCountRequested.request], [StreamCollected.request], or
 * [EventProduced.event] explicitly when asserting synthetic test data.
 */
public sealed interface ProviderObservation {
    public data object StatusRequested : ProviderObservation

    public class TokenCountRequested(
        public val request: GenerationRequest,
    ) : ProviderObservation {
        override fun toString(): String = "TokenCountRequested"
    }

    public class StreamCollected(
        public val request: GenerationRequest,
    ) : ProviderObservation {
        override fun toString(): String = "StreamCollected"
    }

    /** An event offered to a collector; the collector can subsequently reject it or cancel. */
    public class EventProduced(
        public val event: ProviderEvent,
    ) : ProviderObservation {
        override fun toString(): String = "EventProduced"
    }
}
