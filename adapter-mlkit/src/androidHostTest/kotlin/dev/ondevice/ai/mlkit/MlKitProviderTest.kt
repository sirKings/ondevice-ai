@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.mlkit

import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.CountTokensResponse
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class MlKitProviderTest {
    private val request = GenerationRequest("Synthetic prompt", maxOutputTokens = 42)

    @Test
    fun descriptorIsAlwaysOnDevice() {
        val provider = provider(FakeEngine(), id = ProviderId("my-android"))
        assertEquals(ProviderId("my-android"), provider.descriptor.id)
        assertEquals(ExecutionLocation.ON_DEVICE, provider.descriptor.location)
    }

    @Test
    fun foregroundGuardPreventsAllNativeOperations() =
        runTest {
            val engine = FakeEngine()
            val provider = provider(engine, allowed = { false })
            val status = provider.status()
            assertEquals(UnavailableReason.BACKGROUND_RESTRICTED, assertIs<ProviderAvailability.Unavailable>(status.availability).reason)
            assertTrue(status.capabilities.features.isEmpty())
            assertEquals(FailureReason.UNAVAILABLE, assertFailsWith<ProviderException> { provider.countTokens(request) }.failure.reason)
            assertEquals(FailureReason.UNAVAILABLE, assertFailsWith<ProviderException> { provider.stream(request).toList() }.failure.reason)
            val download = assertIs<MlKitDownloadEvent.Failed>(provider.download().toList().single())
            assertEquals(FailureReason.UNAVAILABLE, download.failure.reason)
            assertEquals(emptyList(), engine.calls)
        }

    @Test
    fun readyStatusUsesNativeCapacityAndImplementedFeatures() =
        runTest {
            val engine = FakeEngine().apply { capacity = 8_192 }
            val status = provider(engine).status()
            assertSame(ProviderAvailability.Available, status.availability)
            assertEquals(8_192, status.capabilities.contextWindowTokens)
            assertEquals(4_096, status.capabilities.maxOutputTokens)
            assertEquals(setOf(Capability.TEXT_GENERATION, Capability.STREAMING), status.capabilities.features)
            assertEquals(listOf("status", "capacity"), engine.calls)
        }

    @Test
    fun outputCapacityNeverExceedsTheNativeContextCapacity() =
        runTest {
            val engine = FakeEngine().apply { capacity = 1_024 }
            assertEquals(1_024, provider(engine).status().capabilities.maxOutputTokens)
        }

    @Test
    fun oversizedDirectRequestsFailBeforeNativeOperations() =
        runTest {
            val engine = FakeEngine()
            val provider = provider(engine)
            val oversized = GenerationRequest("Synthetic prompt", maxOutputTokens = 4_097)
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> { provider.countTokens(oversized) }.failure.reason,
            )
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> { provider.stream(oversized).toList() }.failure.reason,
            )
            assertTrue(engine.calls.isEmpty())
        }

    @Test
    fun unavailableStatesDoNotProbeTokenCapacityOrStartDownload() =
        runTest {
            val cases =
                mapOf(
                    MlKitAvailability.DOWNLOADABLE to UnavailableReason.MODEL_NOT_READY,
                    MlKitAvailability.DOWNLOADING to UnavailableReason.MODEL_NOT_READY,
                    MlKitAvailability.UNAVAILABLE to UnavailableReason.OTHER,
                    MlKitAvailability.UNKNOWN to UnavailableReason.OTHER,
                )
            for ((availability, reason) in cases) {
                val engine = FakeEngine().apply { availabilityBehavior = { availability } }
                val status = provider(engine).status()
                assertEquals(reason, assertIs<ProviderAvailability.Unavailable>(status.availability).reason)
                assertTrue(status.capabilities.features.isEmpty())
                assertEquals(listOf("status"), engine.calls)
            }
        }

    @Test
    fun statusMapsOperationalRestrictionsWithoutSdkMessages() =
        runTest {
            val cases =
                mapOf(
                    MlKitError.UNAVAILABLE to UnavailableReason.MODEL_NOT_READY,
                    MlKitError.BUSY to UnavailableReason.RESOURCE_LIMITED,
                    MlKitError.DISK_SPACE to UnavailableReason.RESOURCE_LIMITED,
                    MlKitError.QUOTA_EXHAUSTED to UnavailableReason.QUOTA_EXHAUSTED,
                    MlKitError.BACKGROUND_RESTRICTED to UnavailableReason.BACKGROUND_RESTRICTED,
                    MlKitError.UNSUPPORTED to UnavailableReason.UNSUPPORTED_DEVICE,
                )
            for ((error, reason) in cases) {
                val engine = FakeEngine().apply { availabilityBehavior = { throw MlKitEngineException(error) } }
                assertEquals(reason, assertIs<ProviderAvailability.Unavailable>(provider(engine).status().availability).reason)
            }
        }

    @Test
    fun invalidNativeCapacityIsProtocolFailure() =
        runTest {
            for (capacity in listOf(0, -1)) {
                val engine = FakeEngine().apply { this.capacity = capacity }
                assertEquals(
                    FailureReason.PROTOCOL_VIOLATION,
                    assertFailsWith<ProviderException> { provider(engine).status() }.failure.reason,
                )
            }
        }

    @Test
    fun foregroundIsCheckedAgainBeforeCapacityProbe() =
        runTest {
            var allowed = true
            val engine =
                FakeEngine().apply {
                    availabilityBehavior = {
                        allowed = false
                        MlKitAvailability.AVAILABLE
                    }
                }
            assertFailsWith<ProviderException> { provider(engine, allowed = { allowed }).status() }
            assertEquals(listOf("status"), engine.calls)
        }

    @Test
    fun tokenCountingIsExactAndReceivesOriginalRequest() =
        runTest {
            val engine =
                FakeEngine().apply {
                    countBehavior = {
                        assertSame(request, it)
                        17
                    }
                }
            val count = provider(engine).countTokens(request)
            assertEquals(17, count.tokens)
            assertEquals(TokenAccuracy.EXACT, count.accuracy)
            assertEquals(listOf("count"), engine.calls)
        }

    @Test
    fun unsupportedCapabilitiesCannotReachNativeExecutionEvenWhenCalledDirectly() =
        runTest {
            val engine = FakeEngine()
            val provider = provider(engine)
            val request = GenerationRequest("Synthetic prompt", requiredCapabilities = setOf(Capability.STRUCTURED_OUTPUT))
            assertEquals(FailureReason.INVALID_REQUEST, assertFailsWith<ProviderException> { provider.countTokens(request) }.failure.reason)
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> { provider.stream(request).toList() }.failure.reason,
            )
            assertTrue(engine.calls.isEmpty())
        }

    @Test
    fun runtimeSchemaConstraintsCannotBeSilentlyDiscardedByTheTextSdk() =
        runTest {
            val engine = FakeEngine()
            val provider = provider(engine)
            val constraint =
                dev.ondevice.ai.core
                    .JsonOutputConstraint(dev.ondevice.ai.core.JsonSchemaValue.Boolean)
            val request = GenerationRequest("Synthetic prompt", constraint)
            assertEquals(FailureReason.INVALID_REQUEST, assertFailsWith<ProviderException> { provider.countTokens(request) }.failure.reason)
            assertEquals(
                FailureReason.INVALID_REQUEST,
                assertFailsWith<ProviderException> { provider.stream(request).toList() }.failure.reason,
            )
            assertTrue(engine.calls.isEmpty())
        }

    @Test
    fun negativeNativeCountIsProtocolFailure() =
        runTest {
            val engine = FakeEngine().apply { countBehavior = { -1 } }
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> { provider(engine).countTokens(request) }.failure.reason,
            )
        }

    @Test
    fun engineFailuresMapToSafeTypedFailures() =
        runTest {
            val cases =
                mapOf(
                    MlKitError.UNAVAILABLE to FailureReason.UNAVAILABLE,
                    MlKitError.BUSY to FailureReason.RATE_LIMITED,
                    MlKitError.QUOTA_EXHAUSTED to FailureReason.QUOTA_EXHAUSTED,
                    MlKitError.BACKGROUND_RESTRICTED to FailureReason.UNAVAILABLE,
                    MlKitError.DISK_SPACE to FailureReason.UNAVAILABLE,
                    MlKitError.UNSUPPORTED to FailureReason.UNAVAILABLE,
                    MlKitError.INVALID_REQUEST to FailureReason.INVALID_REQUEST,
                    MlKitError.CONTEXT_EXCEEDED to FailureReason.CONTEXT_EXCEEDED,
                    MlKitError.INVALID_OUTPUT to FailureReason.INVALID_OUTPUT,
                    MlKitError.PROTOCOL_VIOLATION to FailureReason.PROTOCOL_VIOLATION,
                )
            for ((error, reason) in cases) {
                val engine = FakeEngine().apply { countBehavior = { throw MlKitEngineException(error) } }
                val failure = assertFailsWith<ProviderException> { provider(engine).countTokens(request) }
                assertEquals(reason, failure.failure.reason)
                assertEquals(ProviderId("android-mlkit"), failure.failure.providerId)
                assertFalse(failure.message.orEmpty().contains(request.prompt))
            }
        }

    @Test
    fun nativeCancellationRemainsCancellation() =
        runTest {
            val engine = FakeEngine().apply { countBehavior = { throw MlKitEngineException(MlKitError.CANCELLED) } }
            assertFailsWith<CancellationException> { provider(engine).countTokens(request) }
        }

    @Test
    fun swallowedCancellationCannotBecomeStatusOrCountResult() =
        runTest {
            val engine = FakeEngine()
            val status =
                async {
                    engine.availabilityBehavior = {
                        currentCoroutineContext().cancel()
                        throw MlKitEngineException(MlKitError.BUSY)
                    }
                    provider(engine).status()
                }
            assertFailsWith<CancellationException> { status.await() }
            val count =
                async {
                    engine.countBehavior = {
                        currentCoroutineContext().cancel()
                        throw MlKitEngineException(MlKitError.BUSY)
                    }
                    provider(engine).countTokens(request)
                }
            assertFailsWith<CancellationException> { count.await() }
        }

    @Test
    fun textDeltasAndStopBecomeExactlyOneCompletedEvent() =
        runTest {
            val engine =
                FakeEngine().apply {
                    streamBehavior = { flowOf(MlKitChunk("Hello"), MlKitChunk(" world", MlKitFinish.STOP)) }
                }
            val events = provider(engine).stream(request).toList()
            assertEquals(listOf(ProviderEvent.TextDelta("Hello"), ProviderEvent.TextDelta(" world"), ProviderEvent.Completed()), events)
            val completed = assertIs<ProviderEvent.Completed>(events.last())
            assertNull(completed.usage.inputTokens)
            assertNull(completed.usage.outputTokens)
        }

    @Test
    fun streamsAreColdAndEachCollectionStartsNativeGeneration() =
        runTest {
            val engine = FakeEngine()
            val stream = provider(engine).stream(request)
            assertTrue(engine.calls.isEmpty())
            stream.toList()
            stream.toList()
            assertEquals(listOf("stream", "stream"), engine.calls)
        }

    @Test
    fun missingStopMarkerCannotBecomeSuccess() =
        runTest {
            val engine = FakeEngine().apply { streamBehavior = { flowOf(MlKitChunk("unfinished")) } }
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> {
                    provider(engine).stream(request).toList()
                }.failure.reason,
            )
        }

    @Test
    fun truncatedOrOtherFinishIsTerminalInvalidOutput() =
        runTest {
            for (finish in listOf(MlKitFinish.MAX_TOKENS, MlKitFinish.OTHER)) {
                val engine = FakeEngine().apply { streamBehavior = { flowOf(MlKitChunk("unfinished", finish)) } }
                val failure = assertFailsWith<ProviderException> { provider(engine).stream(request).toList() }
                assertEquals(FailureReason.INVALID_OUTPUT, failure.failure.reason)
                assertFalse(failure.failure.permitsFallback)
            }
        }

    @Test
    fun knownProtocolViolationStopsNativeCollectionAndCleansUp() =
        runTest {
            var cleaned = false
            val engine =
                FakeEngine().apply {
                    streamBehavior = {
                        flow {
                            try {
                                emit(MlKitChunk("valid", MlKitFinish.STOP))
                                emit(MlKitChunk("late"))
                                awaitCancellation()
                            } finally {
                                cleaned = true
                            }
                        }
                    }
                }
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> {
                    provider(engine).stream(request).toList()
                }.failure.reason,
            )
            assertTrue(cleaned)
        }

    @Test
    fun collectorExceptionsRemainTransparent() =
        runTest {
            val failure = ProviderException(ProviderFailure(ProviderId("consumer"), FailureReason.BLOCKED))
            val engine = FakeEngine()
            val thrown =
                assertFailsWith<ProviderException> {
                    provider(engine).stream(request).collect { throw failure }
                }
            assertSame(failure, thrown)
        }

    @Test
    fun unexpectedEngineDefectsPropagate() =
        runTest {
            val defect = IllegalStateException("synthetic defect")
            val engine = FakeEngine().apply { streamBehavior = { throw defect } }
            assertSame(defect, assertFailsWith<IllegalStateException> { provider(engine).stream(request).toList() })
        }

    @Test
    fun cancellingCollectionRunsNativeCleanupAndReleasesSerializationLock() =
        runTest {
            var cleaned = false
            val started = CompletableDeferred<Unit>()
            val engine =
                FakeEngine().apply {
                    streamBehavior = {
                        flow {
                            try {
                                started.complete(Unit)
                                awaitCancellation()
                            } finally {
                                cleaned = true
                            }
                        }
                    }
                }
            val provider = provider(engine)
            val generation = launch { provider.stream(request).toList() }
            started.await()
            val count = async { provider.countTokens(request) }
            runCurrent()
            assertFalse(count.isCompleted)
            generation.cancel()
            generation.join()
            assertTrue(cleaned)
            assertEquals(5, count.await().tokens)
        }

    @Test
    fun takingFirstChunkCancelsNativeCollection() =
        runTest {
            var cleaned = false
            val engine =
                FakeEngine().apply {
                    streamBehavior = {
                        flow {
                            try {
                                emit(MlKitChunk("first"))
                                awaitCancellation()
                            } finally {
                                cleaned = true
                            }
                        }
                    }
                }
            assertIs<ProviderEvent.TextDelta>(provider(engine).stream(request).first())
            assertTrue(cleaned)
        }

    @Test
    fun foregroundLossInterruptsStreamBeforeAnotherChunk() =
        runTest {
            var allowed = true
            var cleaned = false
            val engine =
                FakeEngine().apply {
                    streamBehavior = {
                        flow {
                            try {
                                emit(MlKitChunk("first"))
                                allowed = false
                                emit(MlKitChunk("hidden", MlKitFinish.STOP))
                            } finally {
                                cleaned = true
                            }
                        }
                    }
                }
            val events = mutableListOf<ProviderEvent>()
            assertFailsWith<ProviderException> { provider(engine, allowed = { allowed }).stream(request).collect { events += it } }
            assertEquals(listOf<ProviderEvent>(ProviderEvent.TextDelta("first")), events)
            assertTrue(cleaned)
        }

    @Test
    fun closeIsIdempotentAndOnlyClosesAnOwnedClient() =
        runTest {
            for (ownsClient in listOf(false, true)) {
                val engine = FakeEngine()
                val provider = MlKitProvider(engine, { true }, ownsClient)
                provider.close()
                provider.close()
                assertEquals(if (ownsClient) listOf("close") else emptyList(), engine.calls)
                assertIs<ProviderAvailability.Unavailable>(provider.status().availability)
                assertFailsWith<ProviderException> { provider.countTokens(request) }
            }
        }

    @Test
    fun closeWaitsUntilActiveGenerationReleasesResources() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val engine =
                FakeEngine().apply {
                    streamBehavior = {
                        flow {
                            started.complete(Unit)
                            awaitCancellation()
                        }
                    }
                }
            val provider = MlKitProvider(engine, { true }, true)
            val generation = launch { provider.stream(request).toList() }
            started.await()
            val close = launch { provider.close() }
            runCurrent()
            assertFalse(close.isCompleted)
            generation.cancel()
            generation.join()
            close.join()
            assertEquals(listOf("stream", "close"), engine.calls)
        }

    @Test
    fun closeRunsInAnAlreadyCancelledCoroutine() =
        runTest {
            val engine = FakeEngine()
            val provider = MlKitProvider(engine, { true }, true)
            val closing =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    provider.close()
                }
            closing.join()
            assertTrue(closing.isCancelled)
            assertEquals(listOf("close"), engine.calls)
        }

    @Test
    fun failedReleaseCanBeRetriedWithoutReopeningProvider() =
        runTest {
            var fails = true
            val engine = FakeEngine().apply { closeBehavior = { if (fails) error("synthetic release failure") } }
            val provider = MlKitProvider(engine, { true }, true)
            assertFailsWith<IllegalStateException> { provider.close() }
            assertIs<ProviderAvailability.Unavailable>(provider.status().availability)
            fails = false
            provider.close()
            provider.close()
            assertEquals(listOf("close", "close"), engine.calls)
        }

    @Test
    fun explicitDownloadIsColdAndDoesNotRunDuringOtherOperations() =
        runTest {
            val engine =
                FakeEngine().apply {
                    downloadBehavior = {
                        flowOf(MlKitDownload.Started(100), MlKitDownload.Progress(50), MlKitDownload.Completed)
                    }
                }
            val provider = provider(engine)
            val download = provider.download()
            provider.status()
            provider.countTokens(request)
            assertEquals(listOf("status", "capacity", "count"), engine.calls)
            assertEquals(
                listOf(MlKitDownloadEvent.Started(100), MlKitDownloadEvent.Progress(50), MlKitDownloadEvent.Completed),
                download.toList(),
            )
        }

    @Test
    fun failedOrMalformedDownloadsHaveOneSafeFailure() =
        runTest {
            val scenarios =
                listOf<() -> Flow<MlKitDownload>>(
                    { flowOf(MlKitDownload.Started(null)) },
                    { flowOf(MlKitDownload.Progress(-1)) },
                    { flowOf(MlKitDownload.Completed, MlKitDownload.Progress(1)) },
                )
            for (scenario in scenarios) {
                val engine = FakeEngine().apply { downloadBehavior = scenario }
                val events = provider(engine).download().toList()
                assertIs<MlKitDownloadEvent.Failed>(events.last())
                assertEquals(1, events.count { it is MlKitDownloadEvent.Failed })
                assertTrue(events.none { it is MlKitDownloadEvent.Completed })
                assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<MlKitDownloadEvent.Failed>(events.last()).failure.reason)
            }
        }

    @Test
    fun nativeDownloadFailureIsMappedAndConsumerFailureIsNotReinterpreted() =
        runTest {
            val engine = FakeEngine().apply { downloadBehavior = { flow { throw MlKitEngineException(MlKitError.QUOTA_EXHAUSTED) } } }
            val event = assertIs<MlKitDownloadEvent.Failed>(provider(engine).download().toList().single())
            assertEquals(FailureReason.QUOTA_EXHAUSTED, event.failure.reason)
            val consumerFailure = ProviderException(ProviderFailure(ProviderId("consumer"), FailureReason.BLOCKED))
            assertSame(
                consumerFailure,
                assertFailsWith<ProviderException> { provider(engine).download().collect { throw consumerFailure } },
            )
        }

    @Test
    fun cancellationOfDownloadCleansUpAndPropagates() =
        runTest {
            var cleaned = false
            val engine =
                FakeEngine().apply {
                    downloadBehavior = {
                        flow {
                            try {
                                emit(MlKitDownload.Progress(1))
                                awaitCancellation()
                            } finally {
                                cleaned = true
                            }
                        }
                    }
                }
            val operation = launch(start = CoroutineStart.UNDISPATCHED) { provider(engine).download().toList() }
            operation.cancel()
            operation.join()
            assertTrue(operation.isCancelled)
            assertTrue(cleaned)
        }

    @Test
    fun sdkRequestUsesExactPromptAndOutputReserve() {
        val native = request.toSdkRequest()
        assertEquals(42, native.maxOutputTokens)
        assertEquals(1, native.candidateCount)
        assertFalse(native.enableThinking)
        assertEquals(
            request.prompt,
            assertIs<TextPart>(
                native.contents
                    .single()
                    .parts
                    .single(),
            ).textString,
        )
        assertEquals(
            MlKitError.INVALID_REQUEST,
            assertFailsWith<MlKitEngineException> { GenerationRequest("test", 4_097).toSdkRequest() }.error,
        )
    }

    @Test
    fun sdkErrorCodesMapConservatively() {
        val cases =
            mapOf(
                GenAiException.ErrorCode.CANCELLED to MlKitError.CANCELLED,
                GenAiException.ErrorCode.NOT_AVAILABLE to MlKitError.UNAVAILABLE,
                GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE to MlKitError.UNAVAILABLE,
                GenAiException.ErrorCode.BUSY to MlKitError.BUSY,
                GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED to MlKitError.QUOTA_EXHAUSTED,
                GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED to MlKitError.BACKGROUND_RESTRICTED,
                GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE to MlKitError.DISK_SPACE,
                GenAiException.ErrorCode.NOT_SUPPORTED to MlKitError.UNSUPPORTED,
                GenAiException.ErrorCode.AICORE_INCOMPATIBLE to MlKitError.UNSUPPORTED,
                GenAiException.ErrorCode.REQUEST_TOO_LARGE to MlKitError.CONTEXT_EXCEEDED,
                GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR to MlKitError.INVALID_REQUEST,
                GenAiException.ErrorCode.REQUEST_TOO_SMALL to MlKitError.INVALID_REQUEST,
                GenAiException.ErrorCode.INVALID_INPUT_IMAGE to MlKitError.INVALID_REQUEST,
                GenAiException.ErrorCode.CACHE_PROCESSING_ERROR to MlKitError.INVALID_REQUEST,
                GenAiException.ErrorCode.STRUCTURED_OUTPUT_REQUEST_ERROR to MlKitError.INVALID_REQUEST,
                GenAiException.ErrorCode.RESPONSE_GENERATION_ERROR to MlKitError.INVALID_OUTPUT,
                GenAiException.ErrorCode.RESPONSE_PROCESSING_ERROR to MlKitError.INVALID_OUTPUT,
                Int.MAX_VALUE to MlKitError.INVALID_OUTPUT,
            )
        for ((code, error) in cases) assertEquals(error, safeMlKitError(code))
    }

    @Test
    fun nativeSdkBoundaryCallsRealApiShapesWithoutAndroidHardware() =
        runTest {
            var translated: GenerateContentRequest? = null
            var closes = 0
            val sdk =
                sdkClient { method, arguments ->
                    when (method) {
                        "checkStatus" -> FeatureStatus.AVAILABLE
                        "getTokenLimit" -> 4_096
                        "countTokens" -> {
                            translated = arguments[0] as GenerateContentRequest
                            CountTokensResponse(7)
                        }
                        "close" -> {
                            closes++
                            Unit
                        }
                        else -> error("Unexpected SDK call $method")
                    }
                }
            val engine = SdkMlKitEngine(sdk)
            assertEquals(MlKitAvailability.AVAILABLE, engine.status())
            assertEquals(4_096, engine.tokenLimit())
            assertEquals(7, engine.countTokens(request))
            assertEquals(42, translated?.maxOutputTokens)
            engine.close()
            assertEquals(1, closes)
            val borrowed = MlKitProvider(sdk, executionAllowed = { true })
            borrowed.close()
            assertEquals(1, closes)
        }

    @Test
    fun sdkExceptionsLosePrivateMessagesAndCauses() =
        runTest {
            val sdk =
                sdkClient { _, arguments ->
                    @Suppress("UNCHECKED_CAST")
                    val continuation = arguments.last() as Continuation<Any?>
                    continuation.resumeWith(Result.failure(GenAiException("private prompt", null, GenAiException.ErrorCode.BUSY)))
                    COROUTINE_SUSPENDED
                }
            val error = assertFailsWith<MlKitEngineException> { SdkMlKitEngine(sdk).status() }
            assertEquals(MlKitError.BUSY, error.error)
            assertNull(error.cause)
            assertFalse(error.message.orEmpty().contains("private prompt"))
        }

    private fun provider(
        engine: FakeEngine,
        allowed: () -> Boolean = { true },
        id: ProviderId = ProviderId("android-mlkit"),
    ): MlKitProvider = MlKitProvider(engine, allowed, false, id)
}

private class FakeEngine : MlKitEngine {
    val calls = mutableListOf<String>()
    var capacity = 4_096
    var availabilityBehavior: suspend () -> MlKitAvailability = { MlKitAvailability.AVAILABLE }
    var countBehavior: suspend (GenerationRequest) -> Int = { 5 }
    var streamBehavior: (GenerationRequest) -> Flow<MlKitChunk> = { flowOf(MlKitChunk("hello", MlKitFinish.STOP)) }
    var downloadBehavior: () -> Flow<MlKitDownload> = { flowOf(MlKitDownload.Completed) }
    var closeBehavior: () -> Unit = {}

    override suspend fun status(): MlKitAvailability {
        calls += "status"
        return availabilityBehavior()
    }

    override suspend fun tokenLimit(): Int {
        calls += "capacity"
        return capacity
    }

    override suspend fun countTokens(request: GenerationRequest): Int {
        calls += "count"
        return countBehavior(request)
    }

    override fun stream(request: GenerationRequest): Flow<MlKitChunk> =
        flow {
            calls += "stream"
            streamBehavior(request).collect { emit(it) }
        }

    override fun download(): Flow<MlKitDownload> =
        flow {
            calls += "download"
            downloadBehavior().collect { emit(it) }
        }

    override fun close() {
        calls += "close"
        closeBehavior()
    }
}

private fun sdkClient(call: (String, Array<out Any?>) -> Any?): GenerativeModel =
    Proxy.newProxyInstance(GenerativeModel::class.java.classLoader, arrayOf(GenerativeModel::class.java)) { _, method, args ->
        call(method.name, args ?: emptyArray())
    } as GenerativeModel
