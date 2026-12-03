package dev.ondevice.ai.mlkit

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Candidate
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import dev.ondevice.ai.core.GenerationRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/** Test boundary; the public provider never exposes SDK exception details. */
internal interface MlKitEngine {
    suspend fun status(): MlKitAvailability

    suspend fun tokenLimit(): Int

    suspend fun countTokens(request: GenerationRequest): Int

    fun stream(request: GenerationRequest): Flow<MlKitChunk>

    fun download(): Flow<MlKitDownload>

    fun close()
}

internal enum class MlKitAvailability {
    AVAILABLE,
    DOWNLOADABLE,
    DOWNLOADING,
    UNAVAILABLE,
    UNKNOWN,
}

internal enum class MlKitError {
    CANCELLED,
    UNAVAILABLE,
    BUSY,
    QUOTA_EXHAUSTED,
    BACKGROUND_RESTRICTED,
    DISK_SPACE,
    UNSUPPORTED,
    INVALID_REQUEST,
    CONTEXT_EXCEEDED,
    INVALID_OUTPUT,
    PROTOCOL_VIOLATION,
}

internal class MlKitEngineException(
    val error: MlKitError,
) : Exception("ML Kit: $error")

internal enum class MlKitFinish {
    STOP,
    MAX_TOKENS,
    OTHER,
}

internal data class MlKitChunk(
    val text: String,
    val finish: MlKitFinish? = null,
)

internal sealed interface MlKitDownload {
    data class Started(
        val totalBytes: Long?,
    ) : MlKitDownload

    data class Progress(
        val bytesDownloaded: Long,
    ) : MlKitDownload

    data object Completed : MlKitDownload
}

internal class SdkMlKitEngine(
    private val client: GenerativeModel,
) : MlKitEngine {
    override suspend fun status(): MlKitAvailability =
        sdkCall {
            when (client.checkStatus()) {
                FeatureStatus.AVAILABLE -> MlKitAvailability.AVAILABLE
                FeatureStatus.DOWNLOADABLE -> MlKitAvailability.DOWNLOADABLE
                FeatureStatus.DOWNLOADING -> MlKitAvailability.DOWNLOADING
                FeatureStatus.UNAVAILABLE -> MlKitAvailability.UNAVAILABLE
                else -> MlKitAvailability.UNKNOWN
            }
        }

    override suspend fun tokenLimit(): Int = sdkCall { client.getTokenLimit() }

    override suspend fun countTokens(request: GenerationRequest): Int =
        sdkCall {
            client.countTokens(request.toSdkRequest()).totalTokens
        }

    override fun stream(request: GenerationRequest): Flow<MlKitChunk> =
        flow {
            emitAll(
                client.generateContentStream(request.toSdkRequest()).map { response ->
                    val candidate =
                        response.candidates.singleOrNull()
                            ?: throw MlKitEngineException(MlKitError.PROTOCOL_VIOLATION)
                    MlKitChunk(
                        text = candidate.text,
                        finish =
                            when (candidate.finishReason) {
                                null -> null
                                Candidate.FinishReason.STOP -> MlKitFinish.STOP
                                Candidate.FinishReason.MAX_TOKENS -> MlKitFinish.MAX_TOKENS
                                else -> MlKitFinish.OTHER
                            },
                    )
                },
            )
        }.translateSdkErrors()

    override fun download(): Flow<MlKitDownload> =
        flow {
            emitAll(
                client.download().map { status ->
                    when (status) {
                        is DownloadStatus.DownloadStarted -> MlKitDownload.Started(status.bytesToDownload.takeIf { it >= 0 })
                        is DownloadStatus.DownloadProgress -> MlKitDownload.Progress(status.totalBytesDownloaded)
                        is DownloadStatus.DownloadCompleted -> MlKitDownload.Completed
                        is DownloadStatus.DownloadFailed -> throw MlKitEngineException(status.e.safeError())
                    }
                },
            )
        }.translateSdkErrors()

    override fun close() {
        client.close()
    }
}

/** These exact values are declared by genai-common 1.0.0-beta4. Unknown errors fail closed. */
internal fun safeMlKitError(errorCode: Int): MlKitError =
    when (errorCode) {
        GenAiException.ErrorCode.CANCELLED -> MlKitError.CANCELLED
        GenAiException.ErrorCode.NOT_AVAILABLE,
        GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE,
        -> MlKitError.UNAVAILABLE
        GenAiException.ErrorCode.BUSY -> MlKitError.BUSY
        GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> MlKitError.QUOTA_EXHAUSTED
        GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> MlKitError.BACKGROUND_RESTRICTED
        GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> MlKitError.DISK_SPACE
        GenAiException.ErrorCode.NOT_SUPPORTED,
        GenAiException.ErrorCode.AICORE_INCOMPATIBLE,
        -> MlKitError.UNSUPPORTED
        GenAiException.ErrorCode.REQUEST_TOO_LARGE -> MlKitError.CONTEXT_EXCEEDED
        GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR,
        GenAiException.ErrorCode.REQUEST_TOO_SMALL,
        GenAiException.ErrorCode.INVALID_INPUT_IMAGE,
        GenAiException.ErrorCode.CACHE_PROCESSING_ERROR,
        GenAiException.ErrorCode.STRUCTURED_OUTPUT_REQUEST_ERROR,
        -> MlKitError.INVALID_REQUEST
        else -> MlKitError.INVALID_OUTPUT
    }

private fun GenAiException.safeError(): MlKitError = safeMlKitError(errorCode)

private suspend fun <T> sdkCall(block: suspend () -> T): T =
    try {
        block()
    } catch (failure: GenAiException) {
        throw MlKitEngineException(failure.safeError())
    }

private fun <T> Flow<T>.translateSdkErrors(): Flow<T> =
    catch { failure ->
        if (failure is GenAiException) throw MlKitEngineException(failure.safeError())
        throw failure
    }

internal fun GenerationRequest.toSdkRequest(): GenerateContentRequest {
    // The pinned beta SDK's builder enforces this limit independently of context size.
    if (maxOutputTokens > ML_KIT_MAX_OUTPUT_TOKENS) throw MlKitEngineException(MlKitError.INVALID_REQUEST)
    return GenerateContentRequest
        .Builder(TextPart(prompt))
        .apply {
            maxOutputTokens = this@toSdkRequest.maxOutputTokens
            candidateCount = 1
            enableThinking = false
        }.build()
}

internal const val ML_KIT_MAX_OUTPUT_TOKENS: Int = 4_096
