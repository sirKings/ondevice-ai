package consumer

import dev.ondevice.ai.apple.AppleAvailability
import dev.ondevice.ai.apple.AppleOperation
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.AppleStatusCallback
import dev.ondevice.ai.apple.IosAppleBackend
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaProperty
import dev.ondevice.ai.core.JsonSchemaValue
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.TimeSource

/** Strict test-only CLI entry point: unavailable never skips or becomes simulated success. */
public fun runAppleModelAcceptance(): String {
    var phase = "readiness"
    return try {
        runBlocking {
            withTimeout(240_000) {
                awaitNativeAppleModel(IosAppleBackend())
                val apple = AppleProvider.onDevice()
                check(apple.descriptor.id.value == "apple-on-device" && apple.descriptor.location == ExecutionLocation.ON_DEVICE)
                check(!OnDeviceAi.isInitialized)
                OnDeviceAi.initialize(apple, maxOutputTokens = 64, policy = localOnly(maxAttempts = 1))
                try {
                    phase = "stream"
                    var attempts = 0
                    var updates = 0
                    var characters = 0
                    var completions = 0
                    withTimeout(90_000) {
                        OnDeviceAi.stream("Name one colour in one short sentence.").collect { event ->
                            when (event) {
                                is InferenceEvent.AttemptStarted -> {
                                    requireLocalAppleAttempt(event.attempt)
                                    attempts++
                                }
                                is InferenceEvent.TextUpdated -> {
                                    requireLocalAppleAttempt(event.attempt)
                                    if (event.text.isNotBlank()) updates++
                                }
                                is InferenceEvent.Completed -> {
                                    requireLocalAppleAttempt(event.response.attempt)
                                    check(event.response.text.isNotBlank())
                                    characters = event.response.text.length
                                    completions++
                                }
                                is InferenceEvent.AttemptFailed -> error("Local Apple attempt failed")
                                is InferenceEvent.Failed -> error("Local Apple stream failed")
                            }
                        }
                    }
                    check(attempts == 1 && updates > 0 && completions == 1 && characters > 0)
                    emitAppleCounts("APPLE_MODEL_STREAM", mapOf("attempts" to attempts, "updates" to updates, "characters" to characters))
                    println("APPLE_MODEL_STREAM_PASS")
                    phase = "reuse"
                    check(OnDeviceAi.isInitialized)
                    val second = withTimeout(60_000) { OnDeviceAi.generate("Name one fruit in one short sentence.") }
                    check(second is InferenceResult.Success && second.value.text.isNotBlank())
                    requireLocalAppleAttempt(second.value.attempt)
                    emitAppleCounts("APPLE_MODEL_REUSE", mapOf("characters" to second.value.text.length))
                    println("APPLE_MODEL_REUSE_PASS")
                    phase = "native_json"
                    val constraint = JsonOutputConstraint(
                        JsonSchemaValue.Object(listOf(JsonSchemaProperty("answer", JsonSchemaValue.String(listOf("ready"))))),
                    )
                    val structured = withTimeout(60_000) {
                        OnDeviceAi.generate(GenerationRequest("Return answer ready.", constraint, maxOutputTokens = 64))
                    }
                    check(structured is InferenceResult.Success)
                    requireLocalAppleAttempt(structured.value.attempt)
                    val value = Json.parseToJsonElement(structured.value.text).jsonObject
                    check(value.keys == setOf("answer") && value.getValue("answer").jsonPrimitive.content == "ready")
                    emitAppleCounts("APPLE_MODEL_NATIVE_JSON", mapOf("characters" to structured.value.text.length))
                    println("APPLE_MODEL_NATIVE_JSON_PASS")
                } finally {
                    OnDeviceAi.shutdown()
                }
                check(!OnDeviceAi.isInitialized)
                println("APPLE_MODEL_SHUTDOWN_PASS")
                "KMP_IOS_APPLE_MODEL_CONSUMER_PASS"
            }
        }
    } catch (error: Throwable) {
        val reason = (error as? AppleStatusFailure)?.reason?.name ?: "NONE"
        println("APPLE_MODEL_FAILURE phase=$phase type=${error::class.simpleName} reason=$reason")
        "KMP_IOS_APPLE_MODEL_CONSUMER_FAIL"
    }
}

private data class RawAppleStatus(val availability: AppleAvailability, val contextWindowTokens: Int)

private suspend fun awaitNativeAppleModel(backend: IosAppleBackend): RawAppleStatus =
    withTimeout(30_000) {
        val started = TimeSource.Monotonic.markNow()
        var probes = 0
        var ready: RawAppleStatus? = null
        while (ready == null) {
            val status = rawAppleStatus(backend)
            probes++
            val fields = mapOf(
                "probe" to JsonPrimitive(probes),
                "elapsedMillis" to JsonPrimitive(started.elapsedNow().inWholeMilliseconds),
                "availability" to JsonPrimitive(status.availability.name),
                "contextWindowTokens" to JsonPrimitive(status.contextWindowTokens),
            )
            println("APPLE_NATIVE_STATUS ${JsonObject(fields)}")
            check(status.contextWindowTokens > 0)
            when (status.availability) {
                AppleAvailability.AVAILABLE -> ready = status
                AppleAvailability.NOT_READY -> delay(500)
                else -> error("Apple model prerequisite is unavailable")
            }
        }
        println("APPLE_MODEL_READY_PASS")
        checkNotNull(ready)
    }

private suspend fun rawAppleStatus(backend: IosAppleBackend): RawAppleStatus =
    suspendCancellableCoroutine { continuation ->
        val operation = MutableStateFlow<AppleOperation?>(null)
        continuation.invokeOnCancellation { operation.value?.cancel() }
        val started = backend.status(
            object : AppleStatusCallback {
                override fun onStatus(availability: AppleAvailability, contextWindowTokens: Int) {
                    if (continuation.isActive) continuation.resume(RawAppleStatus(availability, contextWindowTokens))
                }

                override fun onFailure(reason: FailureReason) {
                    if (continuation.isActive) continuation.resumeWithException(AppleStatusFailure(reason))
                }
            },
        )
        operation.value = started
        if (continuation.isCancelled) started.cancel()
    }

private class AppleStatusFailure(val reason: FailureReason) : Exception("Native Apple status failed: $reason")

private fun requireLocalAppleAttempt(attempt: InferenceAttempt) {
    check(attempt.number == 1 && attempt.provider.id.value == "apple-on-device" && attempt.provider.location == ExecutionLocation.ON_DEVICE)
}

private fun emitAppleCounts(prefix: String, values: Map<String, Int>) {
    val fields = values.mapValues { JsonPrimitive(it.value) } + mapOf(
        "providerId" to JsonPrimitive("apple-on-device"),
        "location" to JsonPrimitive("ON_DEVICE"),
    )
    println("$prefix ${JsonObject(fields)}")
}
