package dev.ondevice.ai.gemini.firebase

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaValue
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.routing.preferLocal
import dev.ondevice.ai.runtime.HybridAi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FirebaseGeminiProviderTest {
    @Test
    fun missingFirebaseConfigurationIsUnavailableWithoutCreatingSdkWork() =
        runTest {
            val provider = FirebaseGeminiProvider(firebaseApp = null)
            val status = provider.status()
            assertEquals(ExecutionLocation.REMOTE, provider.descriptor.location)
            assertEquals("gemini-firebase", provider.descriptor.id.value)
            assertIs<ProviderAvailability.Unavailable>(status.availability)
            assertEquals(8192, status.capabilities.contextWindowTokens)
            assertEquals(1024, status.capabilities.maxOutputTokens)
            assertEquals(setOf(Capability.TEXT_GENERATION, Capability.STREAMING), status.capabilities.features)
            assertEquals(FailureReason.UNAVAILABLE, assertFailsWith<ProviderException> { provider.countTokens(request()) }.failure.reason)
            assertFailure(provider.stream(request()).toList(), FailureReason.UNAVAILABLE)
            provider.close()
            provider.close()
            assertEquals("FirebaseGeminiProvider", provider.toString())
        }

    @Test
    fun modelIdentifiersAndCapabilityLimitsAreValidatedEvenWithoutFirebaseConfiguration() {
        for (name in listOf("", "../model", "https://example.com/model", "gemini/model")) {
            assertFailsWith<IllegalArgumentException> { FirebaseGeminiProvider(firebaseApp = null, modelName = name) }
        }
        assertFailsWith<IllegalArgumentException> { FirebaseGeminiProvider(firebaseApp = null, contextWindowTokens = 0) }
        assertFailsWith<IllegalArgumentException> { FirebaseGeminiProvider(firebaseApp = null, maxOutputTokens = 8193) }
    }

    @Test
    fun defaultRoutingNeverCallsTheRemoteBackend() =
        runTest {
            val backend = FakeFirebaseBackend()
            val provider = provider(backend)
            assertIs<ProviderAvailability.Available>(provider.status().availability)
            val result = HybridAi(listOf(provider)).generate("Private local text")
            assertIs<InferenceFailure.NoEligibleProvider>(assertIs<InferenceResult.Failure>(result).error)
            assertTrue(backend.counts.isEmpty())
            assertTrue(backend.generations.isEmpty())
        }

    @Test
    fun authorizedRuntimeUsesExactRemoteCountingAndTheRequestOutputCap() =
        runTest {
            val backend = FakeFirebaseBackend()
            val provider = provider(backend)
            val count = provider.countTokens(request(19))
            assertEquals(3, count.tokens)
            assertEquals(TokenAccuracy.EXACT, count.accuracy)
            val result = HybridAi(listOf(provider)).generate(request(17), preferLocal(setOf(provider.descriptor.id)))
            val response = assertIs<InferenceResult.Success<TextResponse>>(result).value
            assertEquals("Hello", response.text)
            assertEquals(listOf("Question" to 19, "Question" to 17), backend.counts)
            assertEquals(listOf("Question" to 17), backend.generations)
        }

    @Test
    fun countingRejectsNegativeCountsAndPreservesValidZeroCounts() =
        runTest {
            val backend = FakeFirebaseBackend()
            val provider = provider(backend)
            backend.countAction = { -1 }
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> { provider.countTokens(request()) }.failure.reason,
            )
            backend.countAction = { 0 }
            assertEquals(0, provider.countTokens(request()).tokens)
        }

    @Test
    fun nativeConstraintsUnsupportedCapabilitiesAndExcessiveOutputFailBeforeBackendCalls() =
        runTest {
            val backend = FakeFirebaseBackend()
            val provider = provider(backend)
            val requests =
                listOf(
                    GenerationRequest("Question", JsonOutputConstraint(JsonSchemaValue.Boolean), 8),
                    request(1025),
                    GenerationRequest("Question", 8, setOf(Capability.EMBEDDINGS)),
                )
            for (request in requests) {
                assertEquals(
                    FailureReason.INVALID_REQUEST,
                    assertFailsWith<ProviderException> { provider.countTokens(request) }.failure.reason,
                )
                assertFailure(provider.stream(request).toList(), FailureReason.INVALID_REQUEST)
            }
            assertTrue(backend.counts.isEmpty())
            assertTrue(backend.generations.isEmpty())
        }

    @Test
    fun streamsAreColdAndRepeatedCollectionStartsFreshBackendWork() =
        runTest {
            val backend = FakeFirebaseBackend()
            val stream = provider(backend).stream(request())
            assertTrue(backend.generations.isEmpty())
            repeat(2) {
                val events = stream.toList()
                assertEquals("Hello", events.filterIsInstance<ProviderEvent.TextDelta>().joinToString("") { it.text })
                assertIs<ProviderEvent.Completed>(events.last())
            }
            assertEquals(2, backend.generations.size)
            assertTrue(backend.counts.isEmpty())
        }

    @Test
    fun deltasAreNotSpacedOrDuplicatedAndUsageUsesTheLatestReportedValues() =
        runTest {
            val backend = FakeFirebaseBackend()
            backend.chunks = {
                flow {
                    emit(chunk("He", usage = FirebaseGeminiUsage(3, 1)))
                    emit(chunk("llo", usage = FirebaseGeminiUsage(3, 2)))
                    emit(chunk(finish = FirebaseGeminiFinish.STOP, usage = FirebaseGeminiUsage(5, null)))
                    emit(FirebaseGeminiChunk(usage = FirebaseGeminiUsage(null, 3)))
                }
            }
            val events = provider(backend).stream(request()).toList()
            assertEquals(listOf("He", "llo"), events.filterIsInstance<ProviderEvent.TextDelta>().map { it.text })
            assertEquals(TokenUsage(5, 3), assertIs<ProviderEvent.Completed>(events.last()).usage)
        }

    @Test
    fun stopIsHeldUntilTheSdkStreamClosesNormally() =
        runTest {
            val backend = FakeFirebaseBackend()
            val eof = CompletableDeferred<Unit>()
            backend.chunks = {
                flow {
                    emit(chunk("Hello", FirebaseGeminiFinish.STOP))
                    eof.await()
                }
            }
            val events = mutableListOf<ProviderEvent>()
            val collecting = launch { provider(backend).stream(request()).collect { events += it } }
            try {
                runCurrent()
                assertEquals(listOf<ProviderEvent>(ProviderEvent.TextDelta("Hello")), events)
                assertFalse(collecting.isCompleted)
                eof.complete(Unit)
                collecting.join()
                assertIs<ProviderEvent.Completed>(events.last())
            } finally {
                eof.complete(Unit)
                collecting.cancelAndJoin()
            }
        }

    @Test
    fun backendFailureAfterStopNeverProducesCompletion() =
        runTest {
            val backend = FakeFirebaseBackend()
            val observed = CompletableDeferred<Unit>()
            backend.chunks = {
                flow {
                    emit(chunk("Hello", FirebaseGeminiFinish.STOP))
                    observed.await()
                    throw FirebaseGeminiBackendException(FailureReason.NETWORK)
                }
            }
            val events = mutableListOf<ProviderEvent>()
            provider(backend).stream(request()).collect { event ->
                events += event
                if (event is ProviderEvent.TextDelta) observed.complete(Unit)
            }
            assertEquals(ProviderEvent.TextDelta("Hello"), events.first())
            assertFailure(events, FailureReason.NETWORK)
        }

    @Test
    fun emptyWhitespaceAndTruncatedResponsesCannotSucceed() =
        runTest {
            val cases =
                listOf(
                    emptyList<FirebaseGeminiChunk>() to FailureReason.PROTOCOL_VIOLATION,
                    listOf(chunk("Partial")) to FailureReason.PROTOCOL_VIOLATION,
                    listOf(FirebaseGeminiChunk()) to FailureReason.PROTOCOL_VIOLATION,
                    listOf(chunk(finish = FirebaseGeminiFinish.STOP)) to FailureReason.INVALID_OUTPUT,
                    listOf(chunk(" \n\t", FirebaseGeminiFinish.STOP)) to FailureReason.INVALID_OUTPUT,
                    listOf(chunk("Truncated", FirebaseGeminiFinish.INVALID)) to FailureReason.INVALID_OUTPUT,
                )
            for ((chunks, reason) in cases) {
                val backend = FakeFirebaseBackend().apply { this.chunks = { flow { chunks.forEach { emit(it) } } } }
                assertFailure(provider(backend).stream(request()).toList(), reason)
            }
        }

    @Test
    fun blockedPromptsAndBlockedFinishesFailWithoutExposingBlockedChunkText() =
        runTest {
            val cases =
                listOf(
                    listOf(FirebaseGeminiChunk(blocked = true)),
                    listOf(chunk("Visible"), FirebaseGeminiChunk(blocked = true)),
                    listOf(chunk("Do not expose", FirebaseGeminiFinish.BLOCKED)),
                    listOf(chunk("Visible"), chunk("Do not expose", FirebaseGeminiFinish.BLOCKED)),
                )
            for (chunks in cases) {
                val backend = FakeFirebaseBackend().apply { this.chunks = { flow { chunks.forEach { emit(it) } } } }
                val events = provider(backend).stream(request()).toList()
                assertFailure(events, FailureReason.BLOCKED)
                assertFalse(events.filterIsInstance<ProviderEvent.TextDelta>().any { "Do not expose" in it.text })
            }
        }

    @Test
    fun multipleCandidatesNonTextInvalidUnicodeAndWrongExecutionSourceFailClosed() =
        runTest {
            val cases =
                listOf(
                    FirebaseGeminiChunk(candidates = listOf(FirebaseGeminiCandidate("one"), FirebaseGeminiCandidate("two"))) to
                        FailureReason.PROTOCOL_VIOLATION,
                    FirebaseGeminiChunk(candidates = listOf(FirebaseGeminiCandidate("tool", invalidContent = true))) to
                        FailureReason.INVALID_OUTPUT,
                    chunk("\uD800", FirebaseGeminiFinish.STOP) to FailureReason.INVALID_OUTPUT,
                    chunk("\uDC00", FirebaseGeminiFinish.STOP) to FailureReason.INVALID_OUTPUT,
                    chunk("Hello", FirebaseGeminiFinish.STOP).copy(fromCloud = false) to FailureReason.PROTOCOL_VIOLATION,
                )
            for ((chunk, reason) in cases) {
                val backend = FakeFirebaseBackend().apply { chunks = { flow { emit(chunk) } } }
                assertFailure(provider(backend).stream(request()).toList(), reason)
            }
        }

    @Test
    fun candidateDataAfterStopIsAProtocolFailure() =
        runTest {
            val backend = FakeFirebaseBackend()
            backend.chunks = {
                flow {
                    emit(chunk("Hello", FirebaseGeminiFinish.STOP))
                    emit(chunk("Unexpected extra answer"))
                }
            }
            assertFailure(provider(backend).stream(request()).toList(), FailureReason.PROTOCOL_VIOLATION)
        }

    @Test
    fun reportedUsageMustBeNonnegativeAndRespectTheRequestedOutputLimit() =
        runTest {
            for (usage in listOf(FirebaseGeminiUsage(-1, 1), FirebaseGeminiUsage(1, -1), FirebaseGeminiUsage(1, 9))) {
                val backend = FakeFirebaseBackend().apply { chunks = { flow { emit(chunk("Hello", FirebaseGeminiFinish.STOP, usage)) } } }
                assertFailure(provider(backend).stream(request(8)).toList(), FailureReason.PROTOCOL_VIOLATION)
            }
        }

    @Test
    fun responseLimitsCountCharactersAndUtf8BytesAcrossChunks() =
        runTest {
            val backend = FakeFirebaseBackend()
            backend.chunks = {
                flow {
                    emit(chunk("éé"))
                    emit(chunk("é", FirebaseGeminiFinish.STOP))
                }
            }
            assertIs<ProviderEvent.Completed>(provider(backend, characters = 3, bytes = 6).stream(request()).toList().last())
            assertFailure(provider(backend, characters = 2, bytes = 100).stream(request()).toList(), FailureReason.INVALID_OUTPUT)
            assertFailure(provider(backend, characters = 100, bytes = 5).stream(request()).toList(), FailureReason.INVALID_OUTPUT)
        }

    @Test
    fun eventLimitAlsoBoundsMetadataOnlyAndEmptyThoughtStyleChunks() =
        runTest {
            val backend = FakeFirebaseBackend()
            backend.chunks = {
                flow {
                    repeat(3) { emit(FirebaseGeminiChunk(usage = FirebaseGeminiUsage(3, null))) }
                }
            }
            assertFailure(provider(backend, chunks = 2).stream(request()).toList(), FailureReason.PROTOCOL_VIOLATION)
            backend.chunks = {
                flow {
                    repeat(3) { emit(chunk()) }
                    emit(chunk("Hello", FirebaseGeminiFinish.STOP))
                }
            }
            val events = provider(backend, chunks = 2).stream(request()).toList()
            assertFailure(events, FailureReason.PROTOCOL_VIOLATION)
            assertTrue(events.none { it is ProviderEvent.TextDelta })
        }

    @Test
    fun expectedBackendFailuresUseContentFreeDomainFailuresForCountingAndStreaming() =
        runTest {
            for (reason in listOf(
                FailureReason.AUTHENTICATION_FAILED,
                FailureReason.BLOCKED,
                FailureReason.QUOTA_EXHAUSTED,
                FailureReason.NETWORK,
            )) {
                val backend = FakeFirebaseBackend()
                backend.countAction = { throw FirebaseGeminiBackendException(reason) }
                backend.chunks = { flow { throw FirebaseGeminiBackendException(reason) } }
                val provider = provider(backend)
                val failure = assertFailsWith<ProviderException> { provider.countTokens(request()) }
                assertEquals(reason, failure.failure.reason)
                assertFalse("Question" in failure.message.orEmpty())
                assertFailure(provider.stream(request()).toList(), reason)
            }
        }

    @Test
    fun processingUsesTheWorkerDispatcherWithoutChangingCollectorContext() =
        runTest {
            val backend = FakeFirebaseBackend()
            val worker = StandardTestDispatcher(testScheduler, "firebase-worker")
            val provider = FirebaseGeminiProvider(backend = backend, processingDispatcher = worker)
            val caller = currentCoroutineContext()[ContinuationInterceptor]
            provider.countTokens(request())
            provider.stream(request()).collect { assertSame(caller, currentCoroutineContext()[ContinuationInterceptor]) }
            assertEquals(2, backend.contexts.size)
            backend.contexts.forEach { assertSame(worker, it) }
        }

    @Test
    fun cancellationWaitsForBackendDrainWithoutCompletingTheResponse() =
        runTest {
            val backend = FakeFirebaseBackend()
            val draining = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var drained = false
            backend.chunks = {
                flow {
                    try {
                        emit(chunk("Partial"))
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            draining.complete(Unit)
                            release.await()
                            drained = true
                        }
                    }
                }
            }
            val events = mutableListOf<ProviderEvent>()
            val collecting = launch { provider(backend).stream(request()).collect { events += it } }
            try {
                runCurrent()
                collecting.cancel()
                runCurrent()
                assertTrue(draining.isCompleted)
                assertFalse(drained)
                assertFalse(collecting.isCompleted)
                release.complete(Unit)
                collecting.join()
                assertTrue(drained)
                assertTrue(events.none { it is ProviderEvent.Completed || it is ProviderEvent.Failed })
            } finally {
                release.complete(Unit)
                collecting.cancelAndJoin()
            }
        }

    @Test
    fun unexpectedBackendAndCollectorExceptionsPropagateUnchanged() =
        runTest {
            val backend = FakeFirebaseBackend()
            val provider = provider(backend)
            val failure = FirebaseTestFailure()
            backend.countAction = { throw failure }
            assertSame(failure, assertFailsWith<FirebaseTestFailure> { provider.countTokens(request()) })
            backend.chunks = { flow { throw failure } }
            assertSame(failure, assertFailsWith<FirebaseTestFailure> { provider.stream(request()).toList() })
            var drained = false
            backend.chunks = {
                flow {
                    try {
                        emit(chunk("Hello"))
                        awaitCancellation()
                    } finally {
                        drained = true
                    }
                }
            }
            assertSame(
                failure,
                assertFailsWith<FirebaseTestFailure> { provider.stream(request()).collect { throw failure } },
            )
            assertTrue(drained)
        }

    @Test
    fun closeRejectsNewRequestsAndPreviouslyCreatedColdStreamsWithoutClosingTheBackend() =
        runTest {
            val backend = FakeFirebaseBackend()
            val provider = provider(backend)
            val cold = provider.stream(request())
            provider.close()
            provider.close()
            assertIs<ProviderAvailability.Unavailable>(provider.status().availability)
            assertEquals(FailureReason.UNAVAILABLE, assertFailsWith<ProviderException> { provider.countTokens(request()) }.failure.reason)
            assertFailure(cold.toList(), FailureReason.UNAVAILABLE)
            assertTrue(backend.counts.isEmpty())
            assertTrue(backend.generations.isEmpty())
        }

    private fun TestScope.provider(
        backend: FakeFirebaseBackend,
        characters: Int = 262_144,
        bytes: Int = 1_048_576,
        chunks: Int = 8192,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): FirebaseGeminiProvider =
        FirebaseGeminiProvider(
            backend = backend,
            processingDispatcher = dispatcher,
            maximumResponseCharacters = characters,
            maximumResponseBytes = bytes,
            maximumResponseChunks = chunks,
        )

    private fun assertFailure(
        events: List<ProviderEvent>,
        reason: FailureReason,
    ) {
        assertTrue(events.none { it is ProviderEvent.Completed })
        assertEquals(reason, assertIs<ProviderEvent.Failed>(events.last()).failure.reason)
    }
}

private fun request(outputTokens: Int = 32): GenerationRequest = GenerationRequest("Question", outputTokens)

private fun chunk(
    text: String = "",
    finish: FirebaseGeminiFinish? = null,
    usage: FirebaseGeminiUsage? = null,
): FirebaseGeminiChunk = FirebaseGeminiChunk(listOf(FirebaseGeminiCandidate(text, finish)), usage = usage)

private class FirebaseTestFailure : RuntimeException()

private class FakeFirebaseBackend : FirebaseGeminiBackend {
    val counts = mutableListOf<Pair<String, Int>>()
    val generations = mutableListOf<Pair<String, Int>>()
    val contexts = mutableListOf<ContinuationInterceptor?>()
    var countAction: suspend () -> Int = { 3 }
    var chunks: () -> Flow<FirebaseGeminiChunk> = {
        flow {
            emit(chunk("Hel"))
            emit(chunk("lo", FirebaseGeminiFinish.STOP, FirebaseGeminiUsage(3, 2)))
        }
    }

    override suspend fun countTokens(
        prompt: String,
        maxOutputTokens: Int,
    ): Int {
        counts += prompt to maxOutputTokens
        contexts += currentCoroutineContext()[ContinuationInterceptor]
        return countAction()
    }

    override fun stream(
        prompt: String,
        maxOutputTokens: Int,
    ): Flow<FirebaseGeminiChunk> =
        flow {
            generations += prompt to maxOutputTokens
            contexts += currentCoroutineContext()[ContinuationInterceptor]
            emitAll(chunks())
        }
}
