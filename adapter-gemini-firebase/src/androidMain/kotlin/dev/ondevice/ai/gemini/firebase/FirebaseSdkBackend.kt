package dev.ondevice.ai.gemini.firebase

import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.InferenceSource
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.APINotConfiguredException
import com.google.firebase.ai.type.ContentBlockedException
import com.google.firebase.ai.type.FinishReason
import com.google.firebase.ai.type.FirebaseAIException
import com.google.firebase.ai.type.GenerateContentResponse
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.InvalidAPIKeyException
import com.google.firebase.ai.type.InvalidLocationException
import com.google.firebase.ai.type.InvalidStateException
import com.google.firebase.ai.type.PermissionMissingException
import com.google.firebase.ai.type.PromptBlockedException
import com.google.firebase.ai.type.PublicPreviewAPI
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ResponseStoppedException
import com.google.firebase.ai.type.SerializationException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ServiceDisabledException
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.UnknownException
import com.google.firebase.ai.type.UnsupportedUserLocationException
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import dev.ondevice.ai.core.FailureReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.io.IOException

internal fun configuredFirebaseBackend(
    app: FirebaseApp?,
    modelName: String,
): FirebaseGeminiBackend? {
    require(modelName.matches(Regex("gemini-[A-Za-z0-9][A-Za-z0-9._-]{0,119}"))) { "Model must be a Gemini model identifier" }
    return app?.let { SdkFirebaseGeminiBackend(it, modelName) }
}

private class SdkFirebaseGeminiBackend(
    private val app: FirebaseApp,
    private val modelName: String,
) : FirebaseGeminiBackend {
    override suspend fun countTokens(
        prompt: String,
        maxOutputTokens: Int,
    ): Int =
        try {
            model(maxOutputTokens).countTokens(prompt).totalTokens
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            throw mappedFirebaseFailure(failure)
        }

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
    ): Flow<FirebaseGeminiChunk> =
        flow {
            emitAll(model(maxOutputTokens).generateContentStream(prompt).map(::normalizeFirebaseChunk))
        }.catch { failure ->
            currentCoroutineContext().ensureActive()
            throw mappedFirebaseFailure(failure)
        }

    private fun model(outputTokens: Int) =
        Firebase
            .ai(app = app, backend = GenerativeBackend.googleAI())
            .generativeModel(
                modelName,
                generationConfig =
                    generationConfig {
                        maxOutputTokens = outputTokens
                        thinkingConfig =
                            thinkingConfig {
                                thinkingLevel = ThinkingLevel.MINIMAL
                                includeThoughts = false
                            }
                    },
            )
}

/** Preview metadata is used only to verify cloud origin, never to enable hybrid inference. */
@OptIn(PublicPreviewAPI::class)
private fun normalizeFirebaseChunk(response: GenerateContentResponse): FirebaseGeminiChunk =
    FirebaseGeminiChunk(
        candidates =
            response.candidates.map { candidate ->
                val parts = candidate.content.parts
                FirebaseGeminiCandidate(
                    // Join actual parts without inserting spaces between token fragments.
                    text = parts.filterIsInstance<TextPart>().filterNot { it.isThought }.joinToString("") { it.text },
                    finish =
                        when (candidate.finishReason) {
                            null -> null
                            FinishReason.STOP -> FirebaseGeminiFinish.STOP
                            FinishReason.SAFETY, FinishReason.RECITATION, FinishReason.BLOCKLIST,
                            FinishReason.PROHIBITED_CONTENT, FinishReason.SPII, FinishReason.IMAGE_SAFETY,
                            -> FirebaseGeminiFinish.BLOCKED
                            else -> FirebaseGeminiFinish.INVALID
                        },
                    invalidContent = parts.any { it !is TextPart } || (parts.isNotEmpty() && candidate.content.role != "model"),
                )
            },
        blocked = response.promptFeedback?.blockReason != null,
        usage = response.usageMetadata?.let { FirebaseGeminiUsage(it.promptTokenCount, it.candidatesTokenCount) },
        fromCloud = response.inferenceSource == InferenceSource.IN_CLOUD,
    )

private fun mappedFirebaseFailure(failure: Throwable): Throwable {
    if (failure is CancellationException) return failure
    val reason =
        when (failure) {
            is PromptBlockedException, is ContentBlockedException -> FailureReason.BLOCKED
            is QuotaExceededException -> FailureReason.QUOTA_EXHAUSTED
            is InvalidAPIKeyException, is PermissionMissingException -> FailureReason.AUTHENTICATION_FAILED
            is APINotConfiguredException, is ServiceDisabledException, is InvalidLocationException,
            is InvalidStateException, is UnsupportedUserLocationException,
            -> FailureReason.INVALID_REQUEST
            is RequestTimeoutException -> FailureReason.NETWORK
            is SerializationException, is ServerException -> FailureReason.PROTOCOL_VIOLATION
            is ResponseStoppedException ->
                when (
                    failure.response.candidates
                        .firstOrNull()
                        ?.finishReason
                ) {
                    FinishReason.SAFETY, FinishReason.RECITATION, FinishReason.BLOCKLIST,
                    FinishReason.PROHIBITED_CONTENT, FinishReason.SPII, FinishReason.IMAGE_SAFETY,
                    -> FailureReason.BLOCKED
                    else -> FailureReason.INVALID_OUTPUT
                }
            is UnknownException -> if (failure.cause is IOException) FailureReason.NETWORK else null
            is FirebaseAIException -> FailureReason.PROTOCOL_VIOLATION
            else -> null
        }
    return reason?.let(::FirebaseGeminiBackendException) ?: failure
}
