package dev.ondevice.ai.gemini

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
import dev.ondevice.ai.core.UnavailableReason
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import io.ktor.http.contentType
import io.ktor.util.network.UnresolvedAddressException
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Gemini text generation through an application-owned authenticated HTTPS proxy.
 *
 * [proxyUrl] is the API prefix before `models/`, for example
 * `https://api.example.com/gemini/v1beta/`. The proxy implements Gemini's
 * `countTokens` and SSE `streamGenerateContent` wire formats and keeps Google
 * credentials server-side. [accessToken] supplies an application session bearer
 * token, never a Gemini API key. It is evaluated separately for every HTTP request.
 *
 * [contextWindowTokens] must match the configured model and proxy policy.
 * [maxOutputTokens] is separate because a model's output cap can be smaller than
 * its complete context window. [status] reports local configuration readiness only;
 * it does not claim server reachability.
 * Counting transmits the prompt and requires the same routing permission as inference.
 * HTTP work, request rendering, JSON parsing, and token supply run on
 * [processingDispatcher] so CPU work does not inherit a UI collector's dispatcher.
 *
 * The derived HTTP client disables redirects and built-in request retries. The caller
 * owns [client] and its engine. [close] releases this provider's derived client without
 * closing the caller's client. Injected HTTP plugins remain trusted application code;
 * do not install plugins that log content, redirect requests, or replay generation.
 */
public class GeminiProvider(
    client: HttpClient,
    proxyUrl: String,
    private val model: String,
    contextWindowTokens: Int,
    private val accessToken: suspend () -> String,
    providerId: ProviderId = ProviderId("gemini"),
    private val limits: GeminiResponseLimits = GeminiResponseLimits(),
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    maxOutputTokens: Int = contextWindowTokens,
) : ConstrainedInferenceProvider,
    AutoCloseable {
    public override val descriptor: ProviderDescriptor = ProviderDescriptor(providerId, ExecutionLocation.REMOTE)

    private val baseUrl: Url = validatedBaseUrl(proxyUrl)
    private val capabilities: ProviderCapabilities =
        ProviderCapabilities(
            contextWindowTokens,
            maxOutputTokens = maxOutputTokens,
            features = setOf(Capability.TEXT_GENERATION, Capability.STREAMING, Capability.STRUCTURED_OUTPUT),
        )
    private val closed: MutableStateFlow<Boolean> = MutableStateFlow(false)

    @OptIn(ExperimentalSerializationApi::class)
    private val json: Json =
        Json {
            exceptionsWithDebugInfo = false
            maxNestingDepth = 64
        }

    init {
        require(model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) {
            "Model must be a single model identifier"
        }
    }

    private val http: HttpClient =
        client.config {
            followRedirects = false
            expectSuccess = false
            install(HttpRequestRetry) { maxRetries = 0 }
        }

    /** A content-free local readiness snapshot. No network request is made. */
    public override suspend fun status(): ProviderStatus {
        currentCoroutineContext().ensureActive()
        val availability =
            if (closed.value) {
                ProviderAvailability.Unavailable(UnavailableReason.OTHER)
            } else {
                ProviderAvailability.Available
            }
        return ProviderStatus(availability, capabilities)
    }

    /** Checks the portable schema profile locally, without authorization or HTTP work. */
    public override suspend fun checkConstraint(constraint: JsonOutputConstraint): ConstraintSupport {
        currentCoroutineContext().ensureActive()
        return if (closed.value) {
            ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNAVAILABLE_BACKEND)
        } else {
            constraintSupport(constraint)
        }
    }

    /**
     * Counts remotely. Native schema steering is estimated using an additional schema
     * text part for counting only, because countTokens does not guarantee full steering
     * overhead. Invalid or absent server counts are rejected.
     */
    public override suspend fun countTokens(request: GenerationRequest): TokenCount =
        networkCall {
            withContext(processingDispatcher) {
                ensureOpen()
                ensureConstraint(request.outputConstraint)
                val token = authorizationToken()
                http
                    .preparePost(endpoint("countTokens")) {
                        contentType(ContentType.Application.Json)
                        bearerAuth(token)
                        setBody(countRequestBody(request).toString())
                    }.execute { response ->
                        withContext(processingDispatcher) {
                            checkStatus(response)
                            val text = readBounded(response.bodyAsChannel(), limits.maxCountResponseBytes)
                            val body = decodeObject(text)
                            TokenCount(
                                requiredNonNegativeInt(body, "totalTokens"),
                                if (request.outputConstraint == null) TokenAccuracy.EXACT else TokenAccuracy.ESTIMATED,
                            )
                        }
                    }
            }
        }

    /** Streams text deltas and completes only after a valid STOP and clean response EOF. */
    public override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        channelFlow<ProviderEvent> {
            ensureOpen()
            ensureConstraint(request.outputConstraint)
            if (request.maxOutputTokens > capabilities.maxOutputTokens) fail(FailureReason.INVALID_REQUEST)
            val token = authorizationToken()
            http
                .preparePost(endpoint("streamGenerateContent", streaming = true)) {
                    contentType(ContentType.Application.Json)
                    headers.append(HttpHeaders.Accept, "text/event-stream")
                    bearerAuth(token)
                    setBody(requestBody(request, includeGenerationConfig = true, json = json).toString())
                }.execute { response ->
                    // Native Ktor executes this callback on its engine dispatcher.
                    // Return parsing to our processing dispatcher and use thread-safe send;
                    // a flow builder's emit would violate its coroutine-context invariant.
                    withContext(processingDispatcher) {
                        checkStatus(response)
                        val responseType = response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
                        if (!responseType.equals("text/event-stream", ignoreCase = true)) fail(FailureReason.PROTOCOL_VIOLATION)
                        val decoder = GeminiStreamDecoder(descriptor.id, limits, json)
                        readSse(response.bodyAsChannel(), limits, descriptor.id) { data ->
                            for (event in decoder.accept(data)) send(event)
                        }
                        currentCoroutineContext().ensureActive()
                        send(decoder.complete())
                    }
                }
        }.buffer(capacity = 0).flowOn(processingDispatcher).catch { error ->
            currentCoroutineContext().ensureActive()
            when {
                error is ProviderException -> emit(ProviderEvent.Failed(error.failure))
                error is CancellationException -> throw error
                isNetworkFailure(error) -> emit(ProviderEvent.Failed(ProviderFailure(descriptor.id, FailureReason.NETWORK)))
                else -> throw error
            }
        }

    /** Closes only the derived client. Calling this more than once is safe. */
    public override fun close() {
        if (closed.compareAndSet(expect = false, update = true)) http.close()
    }

    /** Omits endpoint, credentials, input, and output. */
    public override fun toString(): String = "GeminiProvider"

    private fun endpoint(
        operation: String,
        streaming: Boolean = false,
    ): Url =
        URLBuilder(baseUrl)
            .apply {
                appendPathSegments("models", "$model:$operation")
                if (streaming) parameters.append("alt", "sse")
            }.build()

    private suspend fun authorizationToken(): String {
        currentCoroutineContext().ensureActive()
        val token = accessToken()
        currentCoroutineContext().ensureActive()
        if (token.isEmpty() || token.length > 8_192 || token.any { it.code !in 33..126 }) {
            fail(FailureReason.AUTHENTICATION_FAILED)
        }
        return token
    }

    private fun ensureOpen() {
        if (closed.value) fail(FailureReason.UNAVAILABLE)
    }

    private fun ensureConstraint(constraint: JsonOutputConstraint?) {
        if (constraint != null && constraintSupport(constraint) is ConstraintSupport.Unsupported) {
            fail(FailureReason.INVALID_REQUEST)
        }
    }

    private fun countRequestBody(request: GenerationRequest): JsonObject =
        if (request.outputConstraint == null) {
            requestBody(request, includeGenerationConfig = false, json = json)
        } else {
            buildJsonObject {
                put(
                    "generateContentRequest",
                    JsonObject(
                        requestBody(request, includeGenerationConfig = true, json = json, countSchemaText = true) +
                            ("model" to JsonPrimitive("models/$model")),
                    ),
                )
            }
        }

    private fun checkStatus(response: HttpResponse) {
        if (response.status.value !in 200..299) fail(httpFailureReason(response.status.value))
    }

    private fun decodeObject(text: String): JsonObject = decodeJsonObject(text, descriptor.id, json)

    private fun requiredNonNegativeInt(
        body: JsonObject,
        key: String,
    ): Int = nonNegativeInt(body, key, descriptor.id) ?: fail(FailureReason.PROTOCOL_VIOLATION)

    private fun fail(reason: FailureReason): Nothing = throw ProviderException(ProviderFailure(descriptor.id, reason))

    private suspend fun readBounded(
        channel: ByteReadChannel,
        maximum: Int,
    ): String {
        val buffer = ByteArray(minOf(maximum, 4_096))
        val data = ArrayList<Byte>(minOf(maximum, 4_096))
        while (true) {
            val read = channel.readAvailable(buffer)
            if (read == -1) break
            if (data.size.toLong() + read > maximum) fail(FailureReason.PROTOCOL_VIOLATION)
            for (index in 0 until read) data.add(buffer[index])
        }
        return decodeUtf8(data.toByteArray(), descriptor.id)
    }

    private suspend fun <T> networkCall(block: suspend () -> T): T =
        try {
            block()
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            when {
                error is CancellationException -> throw error
                isNetworkFailure(error) -> fail(FailureReason.NETWORK)
                else -> throw error
            }
        }
}

private fun validatedBaseUrl(value: String): Url {
    require('?' !in value && '#' !in value) { "Proxy URL cannot contain query or fragment" }
    val url =
        try {
            Url(value)
        } catch (_: Exception) {
            throw IllegalArgumentException("Proxy URL is invalid")
        }
    require(url.protocol == URLProtocol.HTTPS && url.host.isNotBlank()) { "Proxy URL must use HTTPS" }
    require(url.user == null && url.password == null) { "Proxy URL cannot contain credentials" }
    require(url.parameters.isEmpty() && url.fragment.isEmpty()) { "Proxy URL cannot contain query or fragment" }
    return url
}

private fun requestBody(
    request: GenerationRequest,
    includeGenerationConfig: Boolean,
    json: Json,
    countSchemaText: Boolean = false,
): JsonObject =
    buildJsonObject {
        putJsonArray("contents") {
            add(
                buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", request.prompt) })
                        if (countSchemaText) {
                            request.outputConstraint?.let { constraint ->
                                add(buildJsonObject { put("text", constraint.schemaJson) })
                            }
                        }
                    }
                },
            )
        }
        if (includeGenerationConfig) {
            putJsonObject("generationConfig") {
                put("candidateCount", 1)
                put("maxOutputTokens", request.maxOutputTokens)
                request.outputConstraint?.let { constraint ->
                    put("responseMimeType", "application/json")
                    // The core constraint is rendered from bounded, immutable schema values.
                    // Omit the dialect annotation from Gemini's constrained-decoding subset.
                    val schema = json.parseToJsonElement(constraint.schemaJson) as JsonObject
                    put("responseJsonSchema", JsonObject(schema - "\$schema"))
                }
            }
        }
    }

private fun constraintSupport(constraint: JsonOutputConstraint): ConstraintSupport =
    when {
        JsonConstraintRequirement.WIDE_INTEGER in constraint.requirements ->
            ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE)

        JsonConstraintRequirement.CHARACTER in constraint.requirements ->
            ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE)

        else -> ConstraintSupport.Supported
    }

private fun httpFailureReason(status: Int): FailureReason =
    when (status) {
        400, 404, 405, 415, 422 -> FailureReason.INVALID_REQUEST
        401, 403 -> FailureReason.AUTHENTICATION_FAILED
        408, 504 -> FailureReason.NETWORK
        409 -> FailureReason.UNAVAILABLE
        413 -> FailureReason.CONTEXT_EXCEEDED
        429 -> FailureReason.RATE_LIMITED
        in 500..599 -> FailureReason.UNAVAILABLE
        else -> FailureReason.PROTOCOL_VIOLATION
    }

private fun isNetworkFailure(error: Throwable): Boolean =
    error is IOException || error is HttpRequestTimeoutException || error is UnresolvedAddressException
