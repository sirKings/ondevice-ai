package dev.ondevice.ai.runtime

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.routing.preferLocal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HybridAiTest {
    @Test
    fun generateReturnsCompletedTextAndReportedUsage() =
        runTest {
            val provider = ScriptedProvider("local")
            provider.streamAction = {
                flow {
                    emit(ProviderEvent.TextDelta("Hello"))
                    emit(ProviderEvent.TextDelta(" world"))
                    emit(ProviderEvent.Completed(TokenUsage(3, 2)))
                }
            }

            val result = success(HybridAi(listOf(provider)) { "request" }.generate("Hi"))

            assertEquals("Hello world", result.text)
            assertEquals(TokenUsage(3, 2), result.usage)
            assertEquals("request", result.attempt.requestId)
            assertEquals(1, result.attempt.number)
            assertEquals(provider.descriptor, result.attempt.provider)
            assertEquals(1, provider.streamCalls)
        }

    @Test
    fun streamIsColdAndEachCollectionGetsANewRequestIdentity() =
        runTest {
            val provider = ScriptedProvider("local")
            var identities = 0
            val client = HybridAi(listOf(provider)) { "request-${++identities}" }
            val stream = client.stream("Hi")
            assertEquals(0, provider.statusCalls)
            assertEquals(0, provider.streamCalls)
            assertEquals(0, identities)

            val first = stream.toList()
            val second = stream.toList()

            assertEquals("request-1", assertIs<InferenceEvent.AttemptStarted>(first.first()).attempt.requestId)
            assertEquals("request-2", assertIs<InferenceEvent.AttemptStarted>(second.first()).attempt.requestId)
            assertEquals(2, provider.statusCalls)
            assertEquals(2, provider.countCalls)
            assertEquals(2, provider.streamCalls)
        }

    @Test
    fun defaultClientCreatesDistinctNonblankIdentitiesForSuccessfulExecutions() =
        runTest {
            val provider = ScriptedProvider("local")
            val stream = HybridAi(listOf(provider)).stream("Hi")

            val first = assertIs<InferenceEvent.Completed>(stream.toList().last()).response
            val second = assertIs<InferenceEvent.Completed>(stream.toList().last()).response

            assertTrue(first.attempt.requestId.isNotBlank())
            assertTrue(second.attempt.requestId.isNotBlank())
            assertTrue(first.attempt.requestId != second.attempt.requestId)
            assertEquals("Hello", first.text)
            assertEquals("Hello", second.text)
        }

    @Test
    fun emptyRegistryProducesOneTypedFailure() =
        runTest {
            val events = HybridAi(emptyList()) { "request" }.stream("Hi").toList()

            assertEquals(1, events.size)
            val event = assertIs<InferenceEvent.Failed>(events.single())
            assertEquals("request", event.requestId)
            assertTrue(assertIs<InferenceFailure.NoEligibleProvider>(event.error).rejections.isEmpty())
        }

    @Test
    fun defaultPolicyDoesNotProbeCountOrExecuteRemoteProviders() =
        runTest {
            val pcc = ScriptedProvider("apple-pcc", ExecutionLocation.REMOTE)
            val gemini = ScriptedProvider("gemini", ExecutionLocation.REMOTE)

            val result = HybridAi(listOf(pcc, gemini)).generate("Private notes")

            assertIs<InferenceFailure.NoEligibleProvider>(assertIs<InferenceResult.Failure>(result).error)
            for (provider in listOf(pcc, gemini)) {
                assertEquals(0, provider.statusCalls)
                assertEquals(0, provider.countCalls)
                assertEquals(0, provider.streamCalls)
            }
        }

    @Test
    fun transientFailureBeforeOutputFallsBackWithExplicitAttemptBoundary() =
        runTest {
            val local = ScriptedProvider("local").failing(FailureReason.NETWORK)
            val gemini = ScriptedProvider("gemini", ExecutionLocation.REMOTE)
            val client = HybridAi(listOf(local, gemini)) { "request" }

            val events =
                client
                    .stream(
                        "Hi",
                        preferLocal(setOf(gemini.descriptor.id)),
                    ).toList()

            val starts = events.filterIsInstance<InferenceEvent.AttemptStarted>()
            assertEquals(listOf(local.descriptor, gemini.descriptor), starts.map { it.attempt.provider })
            assertEquals(listOf(1, 2), starts.map { it.attempt.number })
            assertEquals(setOf("request"), starts.map { it.attempt.requestId }.toSet())
            assertTrue(events.filterIsInstance<InferenceEvent.AttemptFailed>().single().willFallback)
            assertEquals("Hello", assertIs<InferenceEvent.Completed>(events.last()).response.text)
            assertEquals(1, local.streamCalls)
            assertEquals(1, gemini.streamCalls)
            assertEquals(1, local.statusCalls)
        }

    @Test
    fun partialOutputPreventsFallbackEvenWhenLaterSnapshotClearsIt() =
        runTest {
            val local = ScriptedProvider("local")
            local.streamAction = {
                flow {
                    emit(ProviderEvent.TextDelta("Partial"))
                    emit(ProviderEvent.TextSnapshot(""))
                    emit(ProviderEvent.Failed(local.failure(FailureReason.NETWORK)))
                }
            }
            val second = ScriptedProvider("second")

            val events = HybridAi(listOf(local, second)).stream("Hi").toList()

            assertEquals(listOf("Partial", ""), events.filterIsInstance<InferenceEvent.TextUpdated>().map { it.text })
            assertFalse(events.filterIsInstance<InferenceEvent.AttemptFailed>().single().willFallback)
            assertProviderFailure(events, FailureReason.NETWORK)
            assertEquals(0, second.statusCalls)
            assertEquals(0, second.streamCalls)
        }

    @Test
    fun emptyOutputDoesNotPreventFallback() =
        runTest {
            val first = ScriptedProvider("first")
            first.streamAction = {
                flow {
                    emit(ProviderEvent.TextDelta(""))
                    emit(ProviderEvent.TextSnapshot(""))
                    emit(ProviderEvent.Failed(first.failure(FailureReason.UNAVAILABLE)))
                }
            }
            val second = ScriptedProvider("second")

            val events = HybridAi(listOf(first, second)).stream("Hi").toList()

            assertTrue(events.filterIsInstance<InferenceEvent.AttemptFailed>().single().willFallback)
            assertIs<InferenceEvent.Completed>(events.last())
            assertEquals(1, second.streamCalls)
        }

    @Test
    fun terminalFailuresNeverFallBack() =
        runTest {
            for (reason in listOf(
                FailureReason.AUTHENTICATION_FAILED,
                FailureReason.BLOCKED,
                FailureReason.INVALID_OUTPUT,
                FailureReason.CONTEXT_EXCEEDED,
                FailureReason.INVALID_REQUEST,
                FailureReason.PROTOCOL_VIOLATION,
            )) {
                val first = ScriptedProvider("first").failing(reason)
                val second = ScriptedProvider("second")

                val events = HybridAi(listOf(first, second)).stream("Hi").toList()

                assertProviderFailure(events, reason)
                assertFalse(events.filterIsInstance<InferenceEvent.AttemptFailed>().single().willFallback)
                assertEquals(0, second.statusCalls)
                assertEquals(0, second.streamCalls)
            }
        }

    @Test
    fun attemptLimitStopsBeforeAnotherEligibleProvider() =
        runTest {
            val first = ScriptedProvider("first").failing(FailureReason.RATE_LIMITED)
            val second = ScriptedProvider("second").failing(FailureReason.QUOTA_EXHAUSTED)
            val third = ScriptedProvider("third")

            val events = HybridAi(listOf(first, second, third)).stream("Hi", localOnly(maxAttempts = 2)).toList()

            assertEquals(2, events.filterIsInstance<InferenceEvent.AttemptStarted>().size)
            assertEquals(listOf(true, false), events.filterIsInstance<InferenceEvent.AttemptFailed>().map { it.willFallback })
            assertProviderFailure(events, FailureReason.QUOTA_EXHAUSTED)
            assertEquals(0, third.statusCalls)
        }

    @Test
    fun exhaustedCandidatesReportLastOperationalFailureWithoutClaimingFallback() =
        runTest {
            val provider = ScriptedProvider("local").failing(FailureReason.UNAVAILABLE)

            val events = HybridAi(listOf(provider)).stream("Hi").toList()

            assertProviderFailure(events, FailureReason.UNAVAILABLE)
            assertFalse(events.filterIsInstance<InferenceEvent.AttemptFailed>().single().willFallback)
            assertEquals(1, provider.statusCalls)
            assertEquals(1, provider.streamCalls)
        }

    @Test
    fun fatalRemotePreflightFailureTerminatesBeforeAnyInferenceAttempt() =
        runTest {
            for (stage in listOf("status", "count")) {
                for (reason in listOf(FailureReason.BLOCKED, FailureReason.AUTHENTICATION_FAILED)) {
                    val first = ScriptedProvider("first", ExecutionLocation.REMOTE)
                    val second = ScriptedProvider("second", ExecutionLocation.REMOTE)
                    if (stage == "status") {
                        first.statusAction = { throw ProviderException(first.failure(reason)) }
                    } else {
                        first.countAction = { throw ProviderException(first.failure(reason)) }
                    }

                    val events =
                        HybridAi(listOf(first, second))
                            .stream(
                                "Hi",
                                preferLocal(setOf(first.descriptor.id, second.descriptor.id)),
                            ).toList()

                    assertEquals(1, events.size)
                    assertEquals(first.descriptor.id, assertProviderFailure(events, reason).providerId)
                    assertEquals(0, first.streamCalls)
                    assertEquals(0, second.statusCalls)
                }
            }
        }

    @Test
    fun fatalPreflightFailureDuringFallbackReportsTheNewFailure() =
        runTest {
            val local = ScriptedProvider("local").failing(FailureReason.UNAVAILABLE)
            val remote = ScriptedProvider("remote", ExecutionLocation.REMOTE)
            remote.countAction = { throw ProviderException(remote.failure(FailureReason.AUTHENTICATION_FAILED)) }
            val other = ScriptedProvider("other", ExecutionLocation.REMOTE)

            val events =
                HybridAi(listOf(local, remote, other))
                    .stream(
                        "Hi",
                        preferLocal(setOf(remote.descriptor.id, other.descriptor.id)),
                    ).toList()

            assertEquals(remote.descriptor.id, assertProviderFailure(events, FailureReason.AUTHENTICATION_FAILED).providerId)
            assertEquals(
                local.descriptor.id,
                events
                    .filterIsInstance<InferenceEvent.AttemptFailed>()
                    .single()
                    .failure.providerId,
            )
            assertFalse(events.filterIsInstance<InferenceEvent.AttemptFailed>().single().willFallback)
            assertEquals(0, remote.streamCalls)
            assertEquals(0, other.statusCalls)
        }

    @Test
    fun snapshotsReplaceTextAndDeltasAppendWhileDuplicatesAreSuppressed() =
        runTest {
            val provider = ScriptedProvider("local")
            provider.streamAction = {
                flow {
                    emit(ProviderEvent.TextSnapshot(""))
                    emit(ProviderEvent.TextDelta(""))
                    emit(ProviderEvent.TextSnapshot("A"))
                    emit(ProviderEvent.TextSnapshot("A"))
                    emit(ProviderEvent.TextDelta("B"))
                    emit(ProviderEvent.TextSnapshot("Revised"))
                    emit(ProviderEvent.TextSnapshot(""))
                    emit(ProviderEvent.Completed())
                }
            }

            val events = HybridAi(listOf(provider)).stream("Hi").toList()

            assertEquals(listOf("A", "AB", "Revised", ""), events.filterIsInstance<InferenceEvent.TextUpdated>().map { it.text })
            assertEquals("", assertIs<InferenceEvent.Completed>(events.last()).response.text)
        }

    @Test
    fun missingUsageStaysUnknownInsteadOfUsingChunkCounts() =
        runTest {
            val response = success(HybridAi(listOf(ScriptedProvider("local"))).generate("Hi"))

            assertNull(response.usage.inputTokens)
            assertNull(response.usage.outputTokens)
        }

    @Test
    fun absentTerminalEventIsAProtocolFailure() =
        runTest {
            for (withText in listOf(false, true)) {
                val first = ScriptedProvider("first")
                first.streamAction = { flow { if (withText) emit(ProviderEvent.TextDelta("Incomplete")) } }
                val second = ScriptedProvider("second")

                val events = HybridAi(listOf(first, second)).stream("Hi").toList()

                assertProviderFailure(events, FailureReason.PROTOCOL_VIOLATION)
                assertEquals(0, second.streamCalls)
            }
        }

    @Test
    fun eventsAfterAnyTerminalAreProtocolFailuresAndCannotLeakSuccess() =
        runTest {
            val endings =
                listOf(
                    listOf(ProviderEvent.Completed(), ProviderEvent.Completed()),
                    listOf(ProviderEvent.Completed(), ProviderEvent.TextDelta("Late")),
                    listOf(ProviderEvent.Completed(), ProviderEvent.Failed(ProviderFailure(ProviderId("local"), FailureReason.NETWORK))),
                    listOf(ProviderEvent.Failed(ProviderFailure(ProviderId("local"), FailureReason.NETWORK)), ProviderEvent.Completed()),
                )
            for (ending in endings) {
                val provider = ScriptedProvider("local")
                provider.streamAction = { flow { for (event in ending) emit(event) } }

                val events = HybridAi(listOf(provider)).stream("Hi").toList()

                assertProviderFailure(events, FailureReason.PROTOCOL_VIOLATION)
                assertTrue(events.none { it is InferenceEvent.Completed })
                assertTrue(events.none { it is InferenceEvent.TextUpdated })
            }
        }

    @Test
    fun failureCannotImpersonateAnotherProvider() =
        runTest {
            val first = ScriptedProvider("first")
            first.streamAction = {
                flow { emit(ProviderEvent.Failed(ProviderFailure(ProviderId("other"), FailureReason.NETWORK))) }
            }
            val second = ScriptedProvider("second")

            val events = HybridAi(listOf(first, second)).stream("Hi").toList()

            val failure = assertProviderFailure(events, FailureReason.PROTOCOL_VIOLATION)
            assertEquals(first.descriptor.id, failure.providerId)
            assertEquals(0, second.streamCalls)
        }

    @Test
    fun knownProtocolViolationStopsAndClosesAnOtherwiseHangingProvider() =
        runTest {
            val traces =
                listOf(
                    listOf(ProviderEvent.Completed(), ProviderEvent.TextDelta("Late")),
                    listOf(ProviderEvent.Failed(ProviderFailure(ProviderId("other"), FailureReason.NETWORK))),
                )
            for (trace in traces) {
                val provider = ScriptedProvider("local")
                var closed = false
                provider.streamAction = {
                    flow {
                        try {
                            for (event in trace) emit(event)
                            awaitCancellation()
                        } finally {
                            closed = true
                        }
                    }
                }

                val events =
                    withTimeout(1_000) {
                        HybridAi(listOf(provider)).stream("Hi").toList()
                    }

                assertProviderFailure(events, FailureReason.PROTOCOL_VIOLATION)
                assertTrue(closed)
                assertTrue(events.none { it is InferenceEvent.Completed })
            }
        }

    @Test
    fun expectedExceptionFromFlowCreationCanFallBack() =
        runTest {
            val first = ScriptedProvider("first")
            first.streamAction = { throw ProviderException(first.failure(FailureReason.NETWORK)) }
            val second = ScriptedProvider("second")

            val result = success(HybridAi(listOf(first, second)).generate("Hi"))

            assertEquals(second.descriptor, result.attempt.provider)
        }

    @Test
    fun expectedExceptionDuringCollectionCanFallBack() =
        runTest {
            val first = ScriptedProvider("first")
            first.streamAction = { flow { throw ProviderException(first.failure(FailureReason.UNAVAILABLE)) } }
            val second = ScriptedProvider("second")

            val result = success(HybridAi(listOf(first, second)).generate("Hi"))

            assertEquals(second.descriptor, result.attempt.provider)
        }

    @Test
    fun expectedExceptionAfterCompletionBecomesProtocolFailure() =
        runTest {
            val provider = ScriptedProvider("local")
            provider.streamAction = {
                flow {
                    emit(ProviderEvent.Completed())
                    throw ProviderException(provider.failure(FailureReason.NETWORK))
                }
            }

            val events = HybridAi(listOf(provider)).stream("Hi").toList()

            assertProviderFailure(events, FailureReason.PROTOCOL_VIOLATION)
            assertTrue(events.none { it is InferenceEvent.Completed })
        }

    @Test
    fun programmingErrorsPropagateWithoutFallbackOrFalseCompletion() =
        runTest {
            val error = IllegalStateException("adapter bug")
            val first = ScriptedProvider("first")
            first.streamAction = {
                flow {
                    emit(ProviderEvent.Completed())
                    throw error
                }
            }
            val second = ScriptedProvider("second")
            val events = mutableListOf<InferenceEvent>()

            val thrown =
                assertFailsWith<IllegalStateException> {
                    HybridAi(listOf(first, second)).stream("Hi").collect { events += it }
                }

            assertSame(error, thrown)
            assertTrue(events.none { it is InferenceEvent.Completed || it is InferenceEvent.Failed })
            assertEquals(0, second.statusCalls)
        }

    @Test
    fun downstreamProviderExceptionIsNeverMistakenForBackendFailure() =
        runTest {
            val first = ScriptedProvider("first")
            val second = ScriptedProvider("second")
            val error = ProviderException(first.failure(FailureReason.NETWORK))

            val thrown =
                assertFailsWith<ProviderException> {
                    HybridAi(listOf(first, second)).stream("Hi").collect { event ->
                        if (event is InferenceEvent.TextUpdated) throw error
                    }
                }

            assertSame(error, thrown)
            assertEquals(0, second.statusCalls)
            assertEquals(0, second.streamCalls)
        }

    @Test
    fun downstreamExceptionAtAttemptBoundaryPreventsProviderExecution() =
        runTest {
            val first = ScriptedProvider("first")
            val error = IllegalArgumentException("consumer bug")

            val thrown =
                assertFailsWith<IllegalArgumentException> {
                    HybridAi(listOf(first)).stream("Hi").collect { throw error }
                }

            assertSame(error, thrown)
            assertEquals(0, first.streamCalls)
        }

    @Test
    fun takeAtAttemptBoundaryStopsWithoutStartingInference() =
        runTest {
            val provider = ScriptedProvider("local")

            val events = HybridAi(listOf(provider)).stream("Hi").take(1).toList()

            assertIs<InferenceEvent.AttemptStarted>(events.single())
            assertEquals(0, provider.streamCalls)
        }

    @Test
    fun firstTextCancelsAndClosesProviderWithoutFallback() =
        runTest {
            val first = ScriptedProvider("first")
            var closed = false
            first.streamAction = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("First"))
                        awaitCancellation()
                    } finally {
                        closed = true
                    }
                }
            }
            val second = ScriptedProvider("second")

            val event = HybridAi(listOf(first, second)).stream("Hi").first { it is InferenceEvent.TextUpdated }

            assertEquals("First", assertIs<InferenceEvent.TextUpdated>(event).text)
            assertTrue(closed)
            assertEquals(0, second.statusCalls)
        }

    @Test
    fun cancellationAtEverySuspendingProviderStagePropagatesWithoutFallback() =
        runTest {
            for (stage in listOf("status", "count", "generation")) {
                val first = ScriptedProvider("first")
                var closed = false
                when (stage) {
                    "status" ->
                        first.statusAction = {
                            try {
                                awaitCancellation()
                            } finally {
                                closed = true
                            }
                        }
                    "count" ->
                        first.countAction = {
                            try {
                                awaitCancellation()
                            } finally {
                                closed = true
                            }
                        }
                    else ->
                        first.streamAction = {
                            flow {
                                try {
                                    awaitCancellation()
                                } finally {
                                    closed = true
                                }
                            }
                        }
                }
                val second = ScriptedProvider("second")
                val events = mutableListOf<InferenceEvent>()
                val job =
                    launch {
                        HybridAi(listOf(first, second)).stream("Hi").collect { events += it }
                    }
                runCurrent()

                job.cancelAndJoin()

                assertTrue(job.isCancelled)
                assertTrue(closed)
                assertTrue(events.none { it is InferenceEvent.Completed || it is InferenceEvent.Failed })
                assertEquals(0, second.statusCalls)
                assertEquals(0, second.streamCalls)
            }
        }

    @Test
    fun downstreamCancellationPropagatesWithoutFallback() =
        runTest {
            val first = ScriptedProvider("first")
            val second = ScriptedProvider("second")
            val cancellation = CancellationException("consumer cancelled")

            val thrown =
                assertFailsWith<CancellationException> {
                    HybridAi(listOf(first, second)).stream("Hi").collect { event ->
                        if (event is InferenceEvent.TextUpdated) throw cancellation
                    }
                }

            assertSame(cancellation, thrown)
            assertEquals(0, second.statusCalls)
        }

    @Test
    fun nonCooperativeSelfCancellationCannotLeakCompletionOrFailure() =
        runTest {
            for (stage in listOf("status", "count", "generation")) {
                val first = ScriptedProvider("first")
                when (stage) {
                    "status" ->
                        first.statusAction = {
                            currentCoroutineContext().cancel()
                            ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(4096))
                        }
                    "count" ->
                        first.countAction = {
                            currentCoroutineContext().cancel()
                            TokenCount(3)
                        }
                    else ->
                        first.streamAction = {
                            flow {
                                emit(ProviderEvent.Completed())
                                currentCoroutineContext().cancel()
                            }
                        }
                }
                val second = ScriptedProvider("second")
                val events = mutableListOf<InferenceEvent>()
                val job =
                    launch {
                        HybridAi(listOf(first, second)).stream("Hi").collect { events += it }
                    }

                job.join()

                assertTrue(job.isCancelled)
                assertTrue(events.none { it is InferenceEvent.Completed || it is InferenceEvent.Failed })
                assertEquals(0, second.statusCalls)
            }
        }

    @Test
    fun blankCustomRequestIdentityFailsBeforeProviderOperations() =
        runTest {
            val provider = ScriptedProvider("local")

            assertFailsWith<IllegalArgumentException> {
                HybridAi(listOf(provider)) { " " }.generate("Hi")
            }

            assertEquals(0, provider.statusCalls)
        }

    @Test
    fun requestOverloadPassesCallerOptionsToTheProvider() =
        runTest {
            val provider = ScriptedProvider("local")
            val request = GenerationRequest("Prompt", maxOutputTokens = 24)
            var seen: GenerationRequest? = null
            provider.streamAction = {
                seen = it
                flow { emit(ProviderEvent.Completed()) }
            }

            HybridAi(listOf(provider)).generate(request)

            assertSame(request, seen)
        }
}

private fun success(result: InferenceResult<TextResponse>): TextResponse = assertIs<InferenceResult.Success<TextResponse>>(result).value

private fun assertProviderFailure(
    events: List<InferenceEvent>,
    reason: FailureReason,
): ProviderFailure {
    val error = assertIs<InferenceEvent.Failed>(events.last()).error
    return assertIs<InferenceFailure.Provider>(error).failure.also { assertEquals(reason, it.reason) }
}

private class ScriptedProvider(
    id: String,
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
) : InferenceProvider {
    override val descriptor: ProviderDescriptor = ProviderDescriptor(ProviderId(id), location)
    var statusCalls: Int = 0
    var countCalls: Int = 0
    var streamCalls: Int = 0
    var statusAction: suspend () -> ProviderStatus = {
        ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(4096))
    }
    var countAction: suspend (GenerationRequest) -> TokenCount = { TokenCount(3) }
    var streamAction: (GenerationRequest) -> Flow<ProviderEvent> = {
        flow {
            emit(ProviderEvent.TextDelta("Hello"))
            emit(ProviderEvent.Completed())
        }
    }

    override suspend fun status(): ProviderStatus {
        statusCalls++
        return statusAction()
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        countCalls++
        return countAction(request)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
        streamCalls++
        return streamAction(request)
    }

    fun failure(reason: FailureReason): ProviderFailure = ProviderFailure(descriptor.id, reason)

    fun failing(reason: FailureReason): ScriptedProvider =
        apply {
            streamAction = { flow { emit(ProviderEvent.Failed(failure(reason))) } }
        }
}
