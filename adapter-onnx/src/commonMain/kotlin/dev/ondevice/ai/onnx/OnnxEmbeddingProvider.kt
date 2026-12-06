package dev.ondevice.ai.onnx

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.resources.ModelMemoryLease
import dev.ondevice.ai.retrieval.EmbeddingProfile
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest
import dev.ondevice.ai.retrieval.EmbeddingStatus
import dev.ondevice.ai.retrieval.EmbeddingVector
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer
import dev.ondevice.ai.tokenizer.TokenizationException
import dev.ondevice.ai.tokenizer.TokenizationFailureReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Buffer
import kotlin.math.sqrt

public enum class OnnxModelState { UNLOADED, LOADING, READY, UNLOADING, CLEANUP_REQUIRED }

/**
 * Explicitly loaded local CPU embeddings for the versioned ASCII WordPiece profile.
 * One sentence is executed at a time. Prefixes and both special tokens count against the exact
 * sequence budget; input is never silently truncated. Shared Double masked-mean pooling includes
 * active CLS/SEP positions, excludes padding, and L2-normalizes before Float32 conversion.
 * Memory estimates remain reserved until native unload succeeds. Cancellation requests stop and
 * drains the native operation before releasing execution admission or permitting another call.
 */
public class OnnxEmbeddingProvider(
    private val backend: OnnxEmbeddingBackend,
    public val model: OnnxEmbeddingModel,
    private val tokenizer: BertWordPieceTokenizer,
    private val resources: LocalInferenceResources,
    providerId: ProviderId = ProviderId("onnx-local-embeddings"),
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : EmbeddingProvider {
    public override val descriptor: ProviderDescriptor = ProviderDescriptor(providerId, ExecutionLocation.ON_DEVICE)
    public override val profile: EmbeddingProfile =
        EmbeddingProfile(
            model.id,
            model.revision,
            model.dimensions,
            fingerprint(
                "onnx-bert-mean-l2-v1",
                model.runtimeVersion,
                tokenizer.fingerprint,
                model.maxSequenceTokens.toString(),
                model.padToMaximum.toString(),
                model.inputIdsName,
                model.attentionMaskName,
                model.tokenTypeIdsName ?: "",
                model.outputName,
            ),
            fingerprint("raw-ascii-prefix-v1", model.documentPrefix),
            fingerprint("raw-ascii-prefix-v1", model.queryPrefix),
        )
    private val mutableState = MutableStateFlow(OnnxModelState.UNLOADED)
    public val state: StateFlow<OnnxModelState> = mutableState.asStateFlow()
    private val mutex = Mutex()
    private var lease: ModelMemoryLease? = null

    init {
        requireOnnxText(providerId.value, 128)
        require(model.vocabularySize == tokenizer.vocabulary.tokenCount) { "Model and tokenizer vocabulary sizes must match" }
    }

    public suspend fun load(): InferenceResult<Unit> =
        withContext(processingDispatcher) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (state.value == OnnxModelState.READY) return@withLock InferenceResult.Success(Unit)
                if (state.value != OnnxModelState.UNLOADED) return@withLock failed(FailureReason.UNAVAILABLE)
                lease = resources.tryReserve(model.estimatedResidentBytes) ?: return@withLock failed(FailureReason.UNAVAILABLE)
                mutableState.value = OnnxModelState.LOADING
                var nativeStarted = false
                try {
                    val result =
                        resources.withExecution {
                            nativeStarted = true
                            completion { backend.load(model, it) }
                        }
                    if (result is NativeResult.Success) {
                        mutableState.value = OnnxModelState.READY
                    } else {
                        withContext(NonCancellable) { cleanup() }
                    }
                    result.publicResult()
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        try {
                            if (nativeStarted) {
                                cleanup()
                            } else {
                                lease?.close()
                                lease = null
                                mutableState.value = OnnxModelState.UNLOADED
                            }
                        } catch (cleanupFailure: Throwable) {
                            mutableState.value = OnnxModelState.CLEANUP_REQUIRED
                            failure.addSuppressed(cleanupFailure)
                        }
                    }
                    throw failure
                }
            }
        }

    public suspend fun unload(): InferenceResult<Unit> =
        withContext(processingDispatcher) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val result = withContext(NonCancellable) { cleanup() }
                currentCoroutineContext().ensureActive()
                result.publicResult()
            }
        }

    public override suspend fun status(): EmbeddingStatus {
        currentCoroutineContext().ensureActive()
        return EmbeddingStatus(
            if (state.value == OnnxModelState.READY) {
                ProviderAvailability.Available
            } else {
                ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY)
            },
            1,
            model.maxInputCodePoints,
        )
    }

    public override suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector> =
        withContext(processingDispatcher) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (state.value != OnnxModelState.READY) throw exception(FailureReason.UNAVAILABLE)
                if (request.texts.size != 1) throw exception(FailureReason.INVALID_REQUEST)
                val text = request.texts.single()
                if (text.length - text.count { it.isLowSurrogate() } >
                    model.maxInputCodePoints
                ) {
                    throw exception(FailureReason.CONTEXT_EXCEEDED)
                }
                val prefix = if (request.purpose == EmbeddingPurpose.DOCUMENT) model.documentPrefix else model.queryPrefix
                val ids =
                    try {
                        tokenizer.encode(prefix + text, model.maxSequenceTokens)
                    } catch (failure: TokenizationException) {
                        throw exception(
                            if (failure.reason ==
                                TokenizationFailureReason.CONTEXT_EXCEEDED
                            ) {
                                FailureReason.CONTEXT_EXCEEDED
                            } else {
                                FailureReason.INVALID_REQUEST
                            },
                        )
                    }
                val size = if (model.padToMaximum) model.maxSequenceTokens else ids.size
                val input =
                    OnnxTokenInput(
                        LongArray(size) { if (it < ids.size) ids[it] else tokenizer.vocabulary.padTokenId },
                        LongArray(size) { if (it < ids.size) 1L else 0L },
                        LongArray(size),
                    )
                resources.withExecution {
                    when (
                        val result =
                            awaitOperation<RawEmbeddings> { resolve, reject ->
                                backend.embed(
                                    input,
                                    object : OnnxEmbeddingCallback {
                                        override fun onOutput(
                                            values: FloatArray,
                                            sequenceLength: Int,
                                            dimensions: Int,
                                        ) {
                                            if (sequenceLength != input.sequenceLength ||
                                                dimensions != model.dimensions ||
                                                values.size != sequenceLength * dimensions
                                            ) {
                                                reject(FailureReason.PROTOCOL_VIOLATION)
                                            } else {
                                                resolve(RawEmbeddings(values.copyOf(), sequenceLength))
                                            }
                                        }

                                        override fun onFailure(reason: FailureReason) = reject(reason)
                                    },
                                )
                            }
                    ) {
                        is NativeResult.Success -> listOf(pool(result.value, input.mask()))
                        is NativeResult.Failed -> {
                            if (result.reason == FailureReason.PROTOCOL_VIOLATION) mutableState.value = OnnxModelState.CLEANUP_REQUIRED
                            throw exception(result.reason)
                        }
                    }
                }
            }
        }

    private suspend fun pool(
        output: RawEmbeddings,
        mask: LongArray,
    ): EmbeddingVector {
        val totals = DoubleArray(model.dimensions)
        var active = 0
        for (token in 0 until output.sequenceLength) {
            currentCoroutineContext().ensureActive()
            for (dimension in totals.indices) {
                val value = output.values[token * model.dimensions + dimension]
                if (!value.isFinite()) throw exception(FailureReason.INVALID_OUTPUT)
                if (mask[token] == 1L) totals[dimension] += value.toDouble()
            }
            if (mask[token] == 1L) active++
        }
        var norm = 0.0
        for (dimension in totals.indices) {
            totals[dimension] /= active
            norm += totals[dimension] * totals[dimension]
        }
        if (!norm.isFinite() || norm == 0.0) throw exception(FailureReason.INVALID_OUTPUT)
        val denominator = sqrt(norm)
        currentCoroutineContext().ensureActive()
        return EmbeddingVector(FloatArray(totals.size) { (totals[it] / denominator).toFloat() })
    }

    private suspend fun cleanup(): NativeResult<Unit> {
        if (lease == null) return NativeResult.Success(Unit)
        mutableState.value = OnnxModelState.UNLOADING
        val result =
            try {
                resources.withExecution { completion { backend.unload(it) } }
            } catch (failure: Throwable) {
                mutableState.value = OnnxModelState.CLEANUP_REQUIRED
                throw failure
            }
        if (result is NativeResult.Success) {
            lease?.close()
            lease = null
            mutableState.value = OnnxModelState.UNLOADED
        } else {
            mutableState.value = OnnxModelState.CLEANUP_REQUIRED
        }
        return result
    }

    private suspend fun completion(start: (OnnxCompletionCallback) -> OnnxOperation): NativeResult<Unit> =
        awaitOperation { resolve, reject ->
            start(
                object : OnnxCompletionCallback {
                    override fun onSuccess() = resolve(Unit)

                    override fun onFailure(reason: FailureReason) = reject(reason)
                },
            )
        }

    private suspend fun <T> awaitOperation(start: ((T) -> Unit, (FailureReason) -> Unit) -> OnnxOperation): NativeResult<T> {
        val done = CompletableDeferred<NativeResult<T>>()
        val operation = start({ done.complete(NativeResult.Success(it)) }, { done.complete(NativeResult.Failed(it)) })
        return try {
            done.await()
        } catch (cancelled: CancellationException) {
            try {
                operation.cancel()
            } catch (failure: Throwable) {
                cancelled.addSuppressed(failure)
            }
            withContext(NonCancellable) { done.await() }
            throw cancelled
        }
    }

    private fun NativeResult<Unit>.publicResult(): InferenceResult<Unit> =
        when (this) {
            is NativeResult.Success -> InferenceResult.Success(Unit)
            is NativeResult.Failed -> failed(reason)
        }

    private fun failed(reason: FailureReason): InferenceResult.Failure =
        InferenceResult.Failure(InferenceFailure.Provider(ProviderFailure(descriptor.id, reason)))

    private fun exception(reason: FailureReason): ProviderException = ProviderException(ProviderFailure(descriptor.id, reason))
}

private class RawEmbeddings(
    val values: FloatArray,
    val sequenceLength: Int,
)

private sealed interface NativeResult<out T> {
    class Success<T>(
        val value: T,
    ) : NativeResult<T>

    class Failed(
        val reason: FailureReason,
    ) : NativeResult<Nothing>
}

private fun fingerprint(vararg fields: String): String {
    val buffer = Buffer()
    for (field in fields) {
        val bytes = field.encodeToByteArray()
        buffer.writeLong(bytes.size.toLong()).write(bytes)
    }
    return buffer.readByteString().sha256().hex()
}
