package dev.ondevice.ai.sample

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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** A deliberately scripted contract example, never an automatic fallback for a real provider. */
class DemoInferenceProvider(
    private val chunkDelayMillis: Long = 45,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId("sample-scripted-demo"), ExecutionLocation.ON_DEVICE)

    init {
        require(chunkDelayMillis >= 0)
    }

    override suspend fun status(): ProviderStatus {
        currentCoroutineContext().ensureActive()
        return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(8_192, 512))
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        currentCoroutineContext().ensureActive()
        validate(request)
        return TokenCount((request.prompt.length + 3) / 4, TokenAccuracy.ESTIMATED)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            validate(request)
            val text =
                when {
                    "SAMPLE_STUDY_CARD_V1" in request.prompt ->
                        """{"question":"What is on-device AI?","answer":"Inference that runs on your device.","tags":["scripted-demo"]}"""
                    "Create a concise unverified memory" in request.prompt ->
                        "The scripted conversation demonstrated local responses and saved complete turns. This is an unverified demo summary."
                    else ->
                        "This is a scripted demo response. No language model was used. " +
                            "Choose the Android system model or import the LiteRT demo model to generate a real local answer."
                }
            // This scripted provider defines a four-character output unit; it is not an LLM tokenizer.
            for (chunk in text.take(request.maxOutputTokens * 4).chunked(12)) {
                delay(chunkDelayMillis)
                emit(ProviderEvent.TextDelta(chunk))
            }
            emit(ProviderEvent.Completed())
        }

    private fun validate(request: GenerationRequest) {
        if (request.outputConstraint != null || request.maxOutputTokens > 512) {
            throw ProviderException(ProviderFailure(descriptor.id, FailureReason.INVALID_REQUEST))
        }
    }
}
