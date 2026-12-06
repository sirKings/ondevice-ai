package dev.ondevice.ai.gemini.firebase

import com.google.firebase.FirebaseApp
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
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

/**
 * Cloud-only Gemini text inference through Firebase AI Logic's managed service.
 *
 * Configure Firebase AI Logic and App Check in the application; no Gemini API key or
 * application-owned proxy is accepted. A null [firebaseApp] represents an unconfigured
 * provider and never starts Firebase operations. [status] reports local configuration
 * readiness, not network reachability, App Check validity, or server availability.
 *
 * Counting sends the prompt remotely and requires the same routing authorization as
 * generation. Native output constraints are not supported by this text adapter. The
 * model must support the MINIMAL thinking level; the default Flash-Lite model does.
 * Visible output is limited to 262,144 UTF-16 characters and 1,048,576 UTF-8 bytes.
 * A response may contain at most 8,192 SDK events, including metadata-only events.
 * These bounds apply after SDK decoding; Google SDK transport and parsing allocations
 * are outside this provider's control.
 *
 * The application owns its FirebaseApp. [close] only rejects future requests; cancel
 * and join active collectors before closing. It never deletes FirebaseApp, closes
 * Google SDK infrastructure, or cancels caller-owned work.
 */
public class FirebaseGeminiProvider internal constructor(
    private val backend: FirebaseGeminiBackend?,
    contextWindowTokens: Int = 8192,
    maxOutputTokens: Int = 1024,
    providerId: ProviderId = ProviderId("gemini-firebase"),
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val maximumResponseCharacters: Int = 262_144,
    private val maximumResponseBytes: Int = 1_048_576,
    private val maximumResponseChunks: Int = 8192,
) : InferenceProvider,
    AutoCloseable {
    public constructor(
        firebaseApp: FirebaseApp?,
        modelName: String = "gemini-3.5-flash-lite",
        contextWindowTokens: Int = 8192,
        maxOutputTokens: Int = 1024,
        providerId: ProviderId = ProviderId("gemini-firebase"),
        processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ) : this(
        configuredFirebaseBackend(firebaseApp, modelName),
        contextWindowTokens,
        maxOutputTokens,
        providerId,
        processingDispatcher,
    )

    public override val descriptor: ProviderDescriptor = ProviderDescriptor(providerId, ExecutionLocation.REMOTE)
    private val closed: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val capabilities: ProviderCapabilities =
        ProviderCapabilities(
            contextWindowTokens,
            maxOutputTokens,
            setOf(Capability.TEXT_GENERATION, Capability.STREAMING),
        )

    init {
        require(
            maximumResponseCharacters > 0 && maximumResponseBytes > 0 && maximumResponseChunks > 0,
        ) { "Response limits must be positive" }
    }

    /** Local configuration readiness only; no Firebase or network operation is performed. */
    public override suspend fun status(): ProviderStatus {
        currentCoroutineContext().ensureActive()
        return ProviderStatus(
            if (backend != null && !closed.value) {
                ProviderAvailability.Available
            } else {
                ProviderAvailability.Unavailable(UnavailableReason.OTHER)
            },
            capabilities,
        )
    }

    /** Runs the model's remote tokenizer. A successful plain-text count is exact. */
    public override suspend fun countTokens(request: GenerationRequest): TokenCount =
        withContext(processingDispatcher) {
            currentCoroutineContext().ensureActive()
            validate(request)
            val configured = requireBackend()
            val count =
                try {
                    configured.countTokens(request.prompt, request.maxOutputTokens)
                } catch (failure: FirebaseGeminiBackendException) {
                    currentCoroutineContext().ensureActive()
                    fail(failure.reason)
                }
            currentCoroutineContext().ensureActive()
            if (count < 0) fail(FailureReason.PROTOCOL_VIOLATION)
            TokenCount(count, TokenAccuracy.EXACT)
        }

    /** Cold deltas, completed only after STOP, valid nonblank text, and clean SDK stream EOF. */
    public override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            currentCoroutineContext().ensureActive()
            validate(request)
            val configured = requireBackend()
            val decoder =
                FirebaseTextDecoder(request.maxOutputTokens, maximumResponseCharacters, maximumResponseBytes, maximumResponseChunks)
            configured.stream(request.prompt, request.maxOutputTokens).collect { chunk ->
                currentCoroutineContext().ensureActive()
                decoder.accept(chunk)?.let { emit(ProviderEvent.TextDelta(it)) }
            }
            currentCoroutineContext().ensureActive()
            emit(ProviderEvent.Completed(decoder.complete()))
        }.flowOn(processingDispatcher).catch { failure ->
            currentCoroutineContext().ensureActive()
            when (failure) {
                is ProviderException -> emit(ProviderEvent.Failed(failure.failure))
                is FirebaseGeminiBackendException -> emit(ProviderEvent.Failed(ProviderFailure(descriptor.id, failure.reason)))
                else -> throw failure
            }
        }

    /** Rejects new requests without releasing or deleting borrowed Firebase resources. */
    public override fun close() {
        closed.value = true
    }

    /** Does not reveal app configuration, prompts, model output, or provider exception details. */
    public override fun toString(): String = "FirebaseGeminiProvider"

    private fun validate(request: GenerationRequest) {
        if (request.outputConstraint != null ||
            !capabilities.features.containsAll(request.requiredCapabilities) ||
            request.maxOutputTokens > capabilities.maxOutputTokens
        ) {
            fail(FailureReason.INVALID_REQUEST)
        }
    }

    private fun requireBackend(): FirebaseGeminiBackend {
        if (closed.value) fail(FailureReason.UNAVAILABLE)
        return backend ?: fail(FailureReason.UNAVAILABLE)
    }

    private fun fail(reason: FailureReason): Nothing = throw ProviderException(ProviderFailure(descriptor.id, reason))
}

internal interface FirebaseGeminiBackend {
    suspend fun countTokens(
        prompt: String,
        maxOutputTokens: Int,
    ): Int

    fun stream(
        prompt: String,
        maxOutputTokens: Int,
    ): Flow<FirebaseGeminiChunk>
}

internal class FirebaseGeminiBackendException(
    val reason: FailureReason,
) : Exception("Firebase inference operation failed")

internal enum class FirebaseGeminiFinish {
    STOP,
    BLOCKED,
    INVALID,
}

internal data class FirebaseGeminiCandidate(
    val text: String = "",
    val finish: FirebaseGeminiFinish? = null,
    val invalidContent: Boolean = false,
)

internal data class FirebaseGeminiUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
)

internal data class FirebaseGeminiChunk(
    val candidates: List<FirebaseGeminiCandidate> = emptyList(),
    val blocked: Boolean = false,
    val usage: FirebaseGeminiUsage? = null,
    val fromCloud: Boolean = true,
)

private class FirebaseTextDecoder(
    private val outputLimit: Int,
    private val characterLimit: Int,
    private val byteLimit: Int,
    private val chunkLimit: Int,
) {
    private var stopped = false
    private var characters = 0L
    private var bytes = 0L
    private var nonblank = false
    private var usage = TokenUsage()
    private var chunks = 0

    fun accept(chunk: FirebaseGeminiChunk): String? {
        if (chunks >= chunkLimit) fail(FailureReason.PROTOCOL_VIOLATION)
        chunks++
        if (!chunk.fromCloud) fail(FailureReason.PROTOCOL_VIOLATION)
        if (chunk.blocked) fail(FailureReason.BLOCKED)
        chunk.usage?.let { reported ->
            if (reported.inputTokens?.let { it < 0 } == true ||
                reported.outputTokens?.let { it < 0 || it > outputLimit } == true
            ) {
                fail(FailureReason.PROTOCOL_VIOLATION)
            }
            usage = TokenUsage(reported.inputTokens ?: usage.inputTokens, reported.outputTokens ?: usage.outputTokens)
        }
        if (chunk.candidates.isEmpty()) {
            if (chunk.usage == null) fail(FailureReason.PROTOCOL_VIOLATION)
            return null
        }
        if (stopped || chunk.candidates.size != 1) fail(FailureReason.PROTOCOL_VIOLATION)
        val candidate = chunk.candidates.single()
        if (candidate.invalidContent) fail(FailureReason.INVALID_OUTPUT)
        when (candidate.finish) {
            null -> Unit
            FirebaseGeminiFinish.STOP -> stopped = true
            FirebaseGeminiFinish.BLOCKED -> fail(FailureReason.BLOCKED)
            FirebaseGeminiFinish.INVALID -> fail(FailureReason.INVALID_OUTPUT)
        }
        val text = candidate.text
        characters += text.length
        // Refuse the character bound before allocating an encoded copy.
        if (characters > characterLimit) fail(FailureReason.INVALID_OUTPUT)
        validateUnicode(text)
        bytes += text.encodeToByteArray().size
        if (bytes > byteLimit) fail(FailureReason.INVALID_OUTPUT)
        if (text.any { !it.isWhitespace() }) nonblank = true
        return text.takeIf { it.isNotEmpty() }
    }

    fun complete(): TokenUsage {
        if (!stopped) fail(FailureReason.PROTOCOL_VIOLATION)
        if (!nonblank) fail(FailureReason.INVALID_OUTPUT)
        return usage
    }

    private fun validateUnicode(text: String) {
        var index = 0
        while (index < text.length) {
            val character = text[index++]
            if (character.isHighSurrogate()) {
                if (index == text.length || !text[index++].isLowSurrogate()) fail(FailureReason.INVALID_OUTPUT)
            } else if (character.isLowSurrogate()) {
                fail(FailureReason.INVALID_OUTPUT)
            }
        }
    }

    private fun fail(reason: FailureReason): Nothing = throw FirebaseGeminiBackendException(reason)
}
