package dev.ondevice.ai.sample.cmp

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceProvider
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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Fixed offline output for learning and UI tests. This provider performs no model inference. */
class ScriptedDemoProvider(
    private val chunkDelayMillis: Long = 90,
    private val waitForCancellationAfterFirstChunk: Boolean = false,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId("cmp-scripted-demo"), ExecutionLocation.ON_DEVICE)

    init {
        require(chunkDelayMillis >= 0)
    }

    override suspend fun status(): ProviderStatus {
        currentCoroutineContext().ensureActive()
        return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(8_192, 256))
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        currentCoroutineContext().ensureActive()
        validate(request)
        return TokenCount((request.prompt.length + 3) / 4, TokenAccuracy.ESTIMATED)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            validate(request)
            // Four characters per output unit is a fixture convention, not an LLM tokenizer.
            for (chunk in SCRIPTED_REPLY.take(request.maxOutputTokens * 4).chunked(8)) {
                delay(chunkDelayMillis)
                emit(ProviderEvent.TextDelta(chunk))
                // The explicit Stop-test fixture must remain active until its UI tap arrives.
                if (waitForCancellationAfterFirstChunk) awaitCancellation()
            }
            emit(ProviderEvent.Completed())
        }

    private fun validate(request: GenerationRequest) {
        if (request.outputConstraint != null || request.maxOutputTokens > 256) {
            throw ProviderException(ProviderFailure(descriptor.id, FailureReason.INVALID_REQUEST))
        }
    }
}

const val SCRIPTED_REPLY =
    "This is a scripted response shared by Android and iOS. No language model was used. " +
        "Replace the demo provider at initialization to use a real model."
