package dev.ondevice.ai.mlkit

import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import dev.ondevice.ai.core.Capability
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
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Android system-model text inference through ML Kit's direct model API.
 *
 * [executionAllowed] must reflect whether the host app is the top foreground app.
 * It is checked before every SDK operation and streamed chunk. A foreground service
 * alone does not satisfy ML Kit's execution policy. The SDK also enforces this policy.
 * Calls are serialized per provider. Coroutine cancellation releases the operation
 * lock and propagates into the native SDK flow; SDK resources remain owned by the
 * provider or caller until [close]. No operation implicitly downloads a model.
 *
 * Use the public constructor to borrow a client, or [create] for an owned client.
 * Do not share an owned client's underlying SDK instance outside this provider.
 */
public class MlKitProvider internal constructor(
    private val engine: MlKitEngine,
    private val executionAllowed: () -> Boolean,
    private val ownsClient: Boolean,
    id: ProviderId = ProviderId("android-mlkit"),
) : InferenceProvider {
    /** Borrows [client]. Closing the provider does not close the caller's SDK client. */
    public constructor(
        client: GenerativeModel,
        executionAllowed: () -> Boolean,
        id: ProviderId = ProviderId("android-mlkit"),
    ) : this(SdkMlKitEngine(client), executionAllowed, false, id)

    public override val descriptor: ProviderDescriptor = ProviderDescriptor(id, ExecutionLocation.ON_DEVICE)

    private val operationMutex: Mutex = Mutex()
    private var closed: Boolean = false
    private var released: Boolean = false

    public override suspend fun status(): ProviderStatus =
        operationMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (closed) return@withLock unavailable(UnavailableReason.OTHER)
            if (!executionAllowed()) return@withLock unavailable(UnavailableReason.BACKGROUND_RESTRICTED)
            try {
                when (engine.status()) {
                    MlKitAvailability.AVAILABLE -> {
                        ensureAllowed()
                        val tokenLimit = engine.tokenLimit()
                        currentCoroutineContext().ensureActive()
                        if (tokenLimit <= 0) throw nativeFailure(MlKitError.PROTOCOL_VIOLATION)
                        ProviderStatus(
                            ProviderAvailability.Available,
                            ProviderCapabilities(
                                contextWindowTokens = tokenLimit,
                                maxOutputTokens = minOf(tokenLimit, ML_KIT_MAX_OUTPUT_TOKENS),
                                features = supportedFeatures,
                            ),
                        )
                    }
                    MlKitAvailability.DOWNLOADABLE,
                    MlKitAvailability.DOWNLOADING,
                    -> unavailable(UnavailableReason.MODEL_NOT_READY)
                    MlKitAvailability.UNAVAILABLE -> unavailable(UnavailableReason.OTHER)
                    MlKitAvailability.UNKNOWN -> unavailable(UnavailableReason.OTHER)
                }.also { currentCoroutineContext().ensureActive() }
            } catch (failure: MlKitEngineException) {
                currentCoroutineContext().ensureActive()
                when (failure.error) {
                    MlKitError.UNAVAILABLE -> unavailable(UnavailableReason.MODEL_NOT_READY)
                    MlKitError.BUSY,
                    MlKitError.DISK_SPACE,
                    -> unavailable(UnavailableReason.RESOURCE_LIMITED)
                    MlKitError.QUOTA_EXHAUSTED -> unavailable(UnavailableReason.QUOTA_EXHAUSTED)
                    MlKitError.BACKGROUND_RESTRICTED -> unavailable(UnavailableReason.BACKGROUND_RESTRICTED)
                    MlKitError.UNSUPPORTED -> unavailable(UnavailableReason.UNSUPPORTED_DEVICE)
                    else -> throw nativeFailure(failure.error)
                }
            }
        }

    public override suspend fun countTokens(request: GenerationRequest): TokenCount =
        operationMutex.withLock {
            ensureAllowed()
            ensureSupported(request)
            val count =
                try {
                    engine.countTokens(request)
                } catch (failure: MlKitEngineException) {
                    currentCoroutineContext().ensureActive()
                    throw nativeFailure(failure.error)
                }
            currentCoroutineContext().ensureActive()
            if (count < 0) throw nativeFailure(MlKitError.PROTOCOL_VIOLATION)
            TokenCount(count, TokenAccuracy.EXACT)
        }

    /** Streams native text deltas; truncation or absent stop markers never become success. */
    public override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            operationMutex.withLock {
                ensureAllowed()
                ensureSupported(request)
                var finishSeen = false
                emitAll(
                    flow { emitAll(engine.stream(request)) }
                        .transform { chunk ->
                            ensureAllowed()
                            if (finishSeen) throw MlKitEngineException(MlKitError.PROTOCOL_VIOLATION)
                            if (chunk.finish != null && chunk.finish != MlKitFinish.STOP) {
                                throw MlKitEngineException(MlKitError.INVALID_OUTPUT)
                            }
                            if (chunk.text.isNotEmpty()) emit(ProviderEvent.TextDelta(chunk.text))
                            if (chunk.finish == MlKitFinish.STOP) finishSeen = true
                        }.translateEngineErrors(),
                )
                currentCoroutineContext().ensureActive()
                if (!finishSeen) throw nativeFailure(MlKitError.PROTOCOL_VIOLATION)
                emit(ProviderEvent.Completed())
            }
        }

    /**
     * Explicitly asks ML Kit to download its OS-managed model assets.
     *
     * Collection is cold, cancellable, and serialized with inference. The OS owns the
     * assets; this API does not implement app-managed model storage or deletion.
     */
    public fun download(): Flow<MlKitDownloadEvent> =
        flow {
            operationMutex.withLock {
                ensureAllowed()
                var completed = false
                flow { emitAll(engine.download()) }
                    .transform { event ->
                        ensureAllowed()
                        if (completed) throw MlKitEngineException(MlKitError.PROTOCOL_VIOLATION)
                        when (event) {
                            is MlKitDownload.Started -> emit(MlKitDownloadEvent.Started(event.totalBytes))
                            is MlKitDownload.Progress -> {
                                if (event.bytesDownloaded < 0) throw MlKitEngineException(MlKitError.PROTOCOL_VIOLATION)
                                emit(MlKitDownloadEvent.Progress(event.bytesDownloaded))
                            }
                            MlKitDownload.Completed -> completed = true
                        }
                    }.collect { emit(it) }
                currentCoroutineContext().ensureActive()
                if (!completed) throw MlKitEngineException(MlKitError.PROTOCOL_VIOLATION)
                emit(MlKitDownloadEvent.Completed)
            }
        }.catch { failure ->
            currentCoroutineContext().ensureActive()
            when (failure) {
                is MlKitEngineException -> emit(MlKitDownloadEvent.Failed(safeFailure(failure.error)))
                is ProviderException -> emit(MlKitDownloadEvent.Failed(failure.failure))
                else -> throw failure
            }
        }

    /**
     * Prevents further operations and releases an owned SDK client once.
     * Waits for active operations; cancel their collecting coroutines first when needed.
     * Cleanup also runs when the calling coroutine is already cancelled. If SDK release
     * throws, the provider stays closed and another close call can retry release.
     */
    public suspend fun close(): Unit =
        withContext(NonCancellable) {
            operationMutex.withLock {
                closed = true
                if (ownsClient && !released) {
                    engine.close()
                    released = true
                }
            }
        }

    private suspend fun ensureAllowed() {
        currentCoroutineContext().ensureActive()
        if (closed || !executionAllowed()) throw nativeFailure(MlKitError.UNAVAILABLE)
    }

    private fun ensureSupported(request: GenerationRequest) {
        if (!supportedFeatures.containsAll(request.requiredCapabilities)) throw nativeFailure(MlKitError.INVALID_REQUEST)
        if (request.maxOutputTokens > ML_KIT_MAX_OUTPUT_TOKENS) throw nativeFailure(MlKitError.INVALID_REQUEST)
    }

    private fun nativeFailure(error: MlKitError): ProviderException = ProviderException(safeFailure(error))

    private fun safeFailure(error: MlKitError): ProviderFailure {
        val reason =
            when (error) {
                MlKitError.UNAVAILABLE,
                MlKitError.BACKGROUND_RESTRICTED,
                MlKitError.DISK_SPACE,
                MlKitError.UNSUPPORTED,
                -> FailureReason.UNAVAILABLE
                MlKitError.BUSY -> FailureReason.RATE_LIMITED
                MlKitError.QUOTA_EXHAUSTED -> FailureReason.QUOTA_EXHAUSTED
                MlKitError.CONTEXT_EXCEEDED -> FailureReason.CONTEXT_EXCEEDED
                MlKitError.INVALID_REQUEST -> FailureReason.INVALID_REQUEST
                MlKitError.INVALID_OUTPUT -> FailureReason.INVALID_OUTPUT
                MlKitError.PROTOCOL_VIOLATION -> FailureReason.PROTOCOL_VIOLATION
                MlKitError.CANCELLED -> throw CancellationException("ML Kit operation cancelled")
            }
        return ProviderFailure(descriptor.id, reason)
    }

    private fun <T> Flow<T>.translateEngineErrors(): Flow<T> =
        catch { failure ->
            currentCoroutineContext().ensureActive()
            if (failure is MlKitEngineException) throw nativeFailure(failure.error)
            throw failure
        }

    public companion object {
        /** Creates a provider owning a fresh ML Kit client, released by [MlKitProvider.close]. */
        public fun create(
            executionAllowed: () -> Boolean,
            id: ProviderId = ProviderId("android-mlkit"),
        ): MlKitProvider = MlKitProvider(SdkMlKitEngine(Generation.getClient()), executionAllowed, true, id)
    }
}

private val supportedFeatures: Set<Capability> = setOf(Capability.TEXT_GENERATION, Capability.STREAMING)

private fun unavailable(reason: UnavailableReason): ProviderStatus =
    ProviderStatus(
        ProviderAvailability.Unavailable(reason),
        // No usable capacity or features are advertised until the model is ready.
        ProviderCapabilities(contextWindowTokens = 1, features = emptySet()),
    )
