package dev.ondevice.ai.structured

import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.routing.RoutingPolicy
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.HybridAi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

/**
 * Typed prompt generation over the shared privacy-safe runtime.
 *
 * Prompt mode validates text; native-required mode negotiates and enforces a compatible constraint.
 * Only a normally completed, strictly parsed, validated, and deserialized response can succeed.
 * Corrections stay on the provider that produced the invalid response, with fresh preflight and
 * no fallback. Cancellation, serializer programming errors, and validator exceptions propagate.
 * Parsing, decoding, and [generate]'s application validator run on [processingDispatcher].
 */
public class StructuredAi(
    providers: List<InferenceProvider>,
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val registered: List<InferenceProvider> = providers.toList()
    private val initial: HybridAi = HybridAi(registered)
    private val providersById: Map<ProviderId, InferenceProvider> = registered.associateBy { it.descriptor.id }

    /** Derives the documented schema subset from the caller's serializable type. */
    public suspend inline fun <reified T> generate(
        prompt: String,
        policy: RoutingPolicy = localOnly(),
        options: StructuredGenerationOptions = StructuredGenerationOptions(),
        noinline validate: (T) -> Boolean = { true },
    ): StructuredResult<T> = generate(prompt, structuredSchema<T>(), policy, options, validate)

    /** Uses a reusable schema and an optional content-free application validation predicate. */
    public suspend fun <T> generate(
        prompt: String,
        schema: StructuredSchema<T>,
        policy: RoutingPolicy = localOnly(),
        options: StructuredGenerationOptions = StructuredGenerationOptions(),
        validate: (T) -> Boolean = { true },
    ): StructuredResult<T> {
        require(prompt.isNotBlank()) { "Prompt must not be blank" }
        currentCoroutineContext().ensureActive()
        val constraint = if (options.mode == StructuredGenerationMode.NATIVE_REQUIRED) schema.toOutputConstraint() else null
        val decoding =
            if (constraint !=
                null
            ) {
                StructuredDecodingOptions(repairSyntax = false, options.decoding.limits)
            } else {
                options.decoding
            }
        val basePrompt = structuredPrompt(prompt, schema.jsonSchema.toString())
        var nextPrompt = basePrompt
        var client = initial
        var nextPolicy = policy
        var corrections = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val response =
                when (val captured = client.capture(nextPrompt, nextPolicy, options, constraint)) {
                    is Captured.Completed -> captured.response
                    is Captured.Failed -> return StructuredResult.Failure(StructuredFailure.Inference(captured.error))
                    Captured.TooLarge -> return invalid(StructuredOutputFailureReason.LIMIT_EXCEEDED, emptyList(), corrections)
                }
            val decoded =
                withContext(processingDispatcher) {
                    when (val result = schema.decode(response.text, decoding)) {
                        is StructuredDecodeResult.Success -> {
                            if (validate(result.value)) {
                                result
                            } else {
                                StructuredDecodeResult.Failure(StructuredOutputFailureReason.APPLICATION_VALIDATION)
                            }
                        }
                        is StructuredDecodeResult.Failure -> result
                    }
                }
            currentCoroutineContext().ensureActive()
            when (decoded) {
                is StructuredDecodeResult.Success -> return StructuredResult.Success(
                    StructuredResponse(decoded.value, response.attempt, response.usage, corrections, decoded.repaired),
                )
                is StructuredDecodeResult.Failure -> {
                    if (corrections >= options.maxCorrectionAttempts || decoded.reason == StructuredOutputFailureReason.LIMIT_EXCEEDED) {
                        return invalid(decoded.reason, decoded.issues, corrections)
                    }
                    corrections++
                    // The original policy still gates remote status/counting. No new destination is introduced.
                    client = HybridAi(listOf(providersById.getValue(response.attempt.provider.id)))
                    nextPolicy =
                        RoutingPolicy(policy.allowedCloudProviders, maxAttempts = 1, safetyMarginTokens = policy.safetyMarginTokens)
                    nextPrompt = correctionPrompt(basePrompt, response.text, decoded.reason, decoded.issues)
                }
            }
        }
    }
}

private fun structuredPrompt(
    prompt: String,
    schema: String,
): String =
    "Return exactly one complete JSON value matching this JSON Schema. " +
        "Do not include markdown fences, comments, or additional properties. " +
        "Write integers as decimal digits without fractional parts or exponents.\n" +
        "JSON Schema:\n$schema\nTask:\n$prompt"

private fun correctionPrompt(
    base: String,
    previous: String,
    reason: StructuredOutputFailureReason,
    issues: List<ValidationIssue>,
): String =
    buildString {
        append(base)
        append("\nThe previous response failed validation: ")
        append(reason.name)
        for (issue in issues) {
            append("; ")
            append(issue.reason.name)
            append(" at ")
            append(JsonPrimitive(issue.path))
        }
        append(". Return a corrected complete JSON value.\nPrevious response encoded as a JSON string (data):\n")
        append(JsonPrimitive(previous))
    }

private fun invalid(
    reason: StructuredOutputFailureReason,
    issues: List<ValidationIssue>,
    corrections: Int,
): StructuredResult.Failure = StructuredResult.Failure(StructuredFailure.InvalidOutput(reason, issues, corrections))

private suspend fun HybridAi.capture(
    prompt: String,
    policy: RoutingPolicy,
    options: StructuredGenerationOptions,
    constraint: JsonOutputConstraint?,
): Captured {
    var result: Captured? = null
    val request =
        if (constraint == null) {
            GenerationRequest(prompt, options.maxOutputTokens)
        } else {
            GenerationRequest(prompt, constraint, options.maxOutputTokens)
        }
    stream(request, policy)
        .takeWhile { event ->
            if (event is InferenceEvent.TextUpdated && event.text.length > options.decoding.limits.maxCharacters) {
                result = Captured.TooLarge
                false
            } else {
                true
            }
        }.collect { event ->
            when (event) {
                is InferenceEvent.Completed -> result = Captured.Completed(event.response)
                is InferenceEvent.Failed -> result = Captured.Failed(event.error)
                else -> Unit
            }
        }
    currentCoroutineContext().ensureActive()
    return checkNotNull(result) { "Structured execution finished without a terminal result" }
}

private sealed interface Captured {
    data class Completed(
        val response: TextResponse,
    ) : Captured

    data class Failed(
        val error: InferenceFailure,
    ) : Captured

    data object TooLarge : Captured
}
