@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.litert

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ConstraintSupport
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaProperty
import dev.ondevice.ai.core.JsonSchemaValue
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.resources.LocalInferenceResources
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LiteRtStructuredProviderTest {
    @Test
    fun originalTextBackendDoesNotAdvertiseOrPretendNativeSupport() =
        runTest {
            val backend = TextOnlyBackend()
            val provider = provider(backend)
            assertFalse(Capability.STRUCTURED_OUTPUT in provider.status().capabilities.features)
            assertEquals(
                ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNAVAILABLE_BACKEND),
                provider.checkConstraint(constraint()),
            )
            assertEquals(0, backend.loads)
            assertEquals(0, backend.counts)
            assertEquals(0, backend.streams)
        }

    @Test
    fun optionalBackendAdvertisesNativeSupportWithoutStartingOperations() =
        runTest {
            val backend = StructuredBackend()
            val provider = provider(backend)
            assertTrue(Capability.STRUCTURED_OUTPUT in provider.status().capabilities.features)
            for (value in listOf(
                constraint(),
                JsonOutputConstraint(JsonSchemaValue.Nullable(JsonSchemaValue.String())),
                JsonOutputConstraint(JsonSchemaValue.Array(JsonSchemaValue.Integer(-9_007_199_254_740_991L, 9_007_199_254_740_991L))),
            )) {
                assertEquals(ConstraintSupport.Supported, provider.checkConstraint(value))
            }
            assertEquals(0, backend.loads)
            assertEquals(0, backend.structuredCounts)
            assertEquals(0, backend.structuredStreams)
        }

    @Test
    fun rangeAndCharacterChecksPrecedeBackendAvailability() =
        runTest {
            for (backend in listOf(TextOnlyBackend(), StructuredBackend())) {
                val provider = provider(backend)
                assertEquals(
                    ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE),
                    provider.checkConstraint(wideInteger()),
                )
                assertEquals(
                    ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_FEATURE),
                    provider.checkConstraint(character()),
                )
                assertEquals(0, backend.loads)
            }
        }

    @Test
    fun structuredCountUsesOptionalOperationAndTheCompleteConstraint() =
        runTest {
            val backend = StructuredBackend()
            val provider = provider(backend)
            provider.load()
            val constraint = constraint()
            val count = provider.countTokens(request(constraint))
            assertEquals(123, count.tokens)
            assertEquals(TokenAccuracy.ESTIMATED, count.accuracy)
            assertEquals("prompt" to constraint.schemaJson, backend.countInput)
            assertEquals(1, backend.structuredCounts)
            assertEquals(0, backend.counts)
        }

    @Test
    fun structuredStreamPreservesSchemaAndCapWithoutUsingTextOperation() =
        runTest {
            val backend = StructuredBackend()
            val provider = provider(backend)
            provider.load()
            val constraint = constraint()
            val events = provider.stream(request(constraint)).toList()
            assertEquals(Triple("prompt", constraint.schemaJson, 32), backend.streamInput)
            assertEquals(listOf<ProviderEvent>(ProviderEvent.TextDelta("""{"ok":true}"""), ProviderEvent.Completed()), events)
            assertEquals(1, backend.structuredStreams)
            assertEquals(0, backend.streams)
        }

    @Test
    fun ordinaryRequestsStillUseTheOriginalTextOperations() =
        runTest {
            val backend = StructuredBackend()
            val provider = provider(backend)
            provider.load()
            val request = GenerationRequest("prompt", maxOutputTokens = 32)
            provider.countTokens(request)
            provider.stream(request).toList()
            assertEquals(1, backend.counts)
            assertEquals(1, backend.streams)
            assertEquals(0, backend.structuredCounts)
            assertEquals(0, backend.structuredStreams)
        }

    @Test
    fun unsupportedDirectConstraintsAreRejectedBeforeNativeOperations() =
        runTest {
            val backend = StructuredBackend()
            val provider = provider(backend)
            provider.load()
            for (constraint in listOf(wideInteger(), character())) {
                assertEquals(
                    FailureReason.INVALID_REQUEST,
                    assertFailsWith<ProviderException> { provider.countTokens(request(constraint)) }.failure.reason,
                )
                val failure = assertIs<ProviderEvent.Failed>(provider.stream(request(constraint)).toList().single())
                assertEquals(FailureReason.INVALID_REQUEST, failure.failure.reason)
            }
            assertEquals(0, backend.counts + backend.streams + backend.structuredCounts + backend.structuredStreams)
        }

    @Test
    fun missingOptionalBackendNeverSilentlyDropsAConstraint() =
        runTest {
            val backend = TextOnlyBackend()
            val provider = provider(backend)
            provider.load()
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> {
                    provider.countTokens(request(constraint()))
                }.failure.reason,
            )
            assertIs<ProviderEvent.Failed>(provider.stream(request(constraint())).toList().single())
            assertEquals(0, backend.counts + backend.streams)
        }

    @Test
    fun outputAndFeatureLimitsAreCheckedBeforeStructuredCountingOrGeneration() =
        runTest {
            val backend = StructuredBackend()
            val provider = provider(backend)
            provider.load()
            for (request in listOf(
                GenerationRequest("prompt", constraint(), maxOutputTokens = 65),
                GenerationRequest("prompt", constraint(), maxOutputTokens = 32, requiredCapabilities = setOf(Capability.EMBEDDINGS)),
            )) {
                assertEquals(
                    FailureReason.INVALID_REQUEST,
                    assertFailsWith<ProviderException> { provider.countTokens(request) }.failure.reason,
                )
                assertEquals(
                    FailureReason.INVALID_REQUEST,
                    assertIs<ProviderEvent.Failed>(provider.stream(request).toList().single()).failure.reason,
                )
            }
            assertEquals(0, backend.structuredCounts + backend.structuredStreams)
        }

    @Test
    fun nativeStructuredFailureIsTerminalAndNeverCallsTextBackend() =
        runTest {
            val backend = StructuredBackend()
            backend.streamAction = {
                it.onFailure(FailureReason.BLOCKED)
                noOp()
            }
            val provider = provider(backend)
            provider.load()
            val event = assertIs<ProviderEvent.Failed>(provider.stream(request(constraint())).toList().single())
            assertEquals(FailureReason.BLOCKED, event.failure.reason)
            assertEquals(0, backend.streams)
        }

    @Test
    fun structuredCancellationRetainsNativeOwnershipUntilDrain() =
        runTest {
            val backend = StructuredBackend()
            val resources = LocalInferenceResources(100)
            val provider = provider(backend, resources)
            provider.load()
            lateinit var callback: LiteRtStreamCallback
            var cancelled = false
            val started = CompletableDeferred<Unit>()
            backend.streamAction = {
                callback = it
                started.complete(Unit)
                object : LiteRtOperation {
                    override fun cancel() {
                        cancelled = true
                    }
                }
            }
            val collecting = launch { provider.stream(request(constraint())).collect() }
            started.await()
            collecting.cancel()
            val unloading = async { provider.unload() }
            runCurrent()
            assertTrue(cancelled)
            assertFalse(collecting.isCompleted)
            assertEquals(0, backend.unloads)
            assertEquals(100, resources.reservedBytes.value)
            callback.onFailure(FailureReason.UNAVAILABLE)
            collecting.join()
            unloading.await()
            assertEquals(1, backend.unloads)
            assertEquals(0, resources.reservedBytes.value)
        }

    private fun constraint() = JsonOutputConstraint(JsonSchemaValue.Object(listOf(JsonSchemaProperty("ok", JsonSchemaValue.Boolean))))

    private fun wideInteger() = JsonOutputConstraint(JsonSchemaValue.Integer(Long.MIN_VALUE, Long.MAX_VALUE))

    private fun character() = JsonOutputConstraint(JsonSchemaValue.Character)

    private fun request(constraint: JsonOutputConstraint) = GenerationRequest("prompt", constraint, maxOutputTokens = 32)

    private fun provider(
        backend: LiteRtBackend,
        resources: LocalInferenceResources = LocalInferenceResources(100),
    ) = LiteRtProvider(backend, LiteRtModel("/trusted/model.litertlm", 512, 64, 100), resources)
}

private open class TextOnlyBackend : LiteRtBackend {
    var loads = 0
    var unloads = 0
    var counts = 0
    var streams = 0

    override fun load(
        model: LiteRtModel,
        callback: LiteRtCompletionCallback,
    ): LiteRtOperation {
        loads++
        callback.onSuccess()
        return noOp()
    }

    override fun unload(callback: LiteRtCompletionCallback): LiteRtOperation {
        unloads++
        callback.onSuccess()
        return noOp()
    }

    override fun countTokens(
        prompt: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation {
        counts++
        callback.onCount(10, false)
        return noOp()
    }

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation {
        streams++
        callback.onCompleted(-1, -1)
        return noOp()
    }
}

private class StructuredBackend :
    TextOnlyBackend(),
    LiteRtStructuredBackend {
    var structuredCounts = 0
    var structuredStreams = 0
    var countInput: Pair<String, String>? = null
    var streamInput: Triple<String, String, Int>? = null
    var streamAction: (LiteRtStreamCallback) -> LiteRtOperation = {
        it.onDelta("""{"ok":true}""")
        it.onCompleted(-1, -1)
        noOp()
    }

    override fun countStructuredTokens(
        prompt: String,
        schemaJson: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation {
        structuredCounts++
        countInput = prompt to schemaJson
        callback.onCount(123, false)
        return noOp()
    }

    override fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation {
        structuredStreams++
        streamInput = Triple(prompt, schemaJson, maxOutputTokens)
        return streamAction(callback)
    }
}

private fun noOp(): LiteRtOperation =
    object : LiteRtOperation {
        override fun cancel() = Unit
    }
