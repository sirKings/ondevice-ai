package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.RejectionReason
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.TokenUsage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LocalSessionCompressorTest {
    @Test
    fun recentOnlyAndAlreadyCoveredHistoriesDoNoProviderWork() =
        runTest {
            val local = CompressionFake()
            val remote = CompressionFake("remote", ExecutionLocation.REMOTE)
            val compressor = LocalSessionCompressor(listOf(remote, local), processingDispatcher = StandardTestDispatcher(testScheduler))
            assertNull(assertIs<SessionResult.Success<SessionSummary?>>(compressor.summarize(snapshot(4))).value)
            val source = snapshot(6)
            val prior = previousSummary(source, 2)
            val covered = snapshot(6, prior, revision = 8)
            assertNull(assertIs<SessionResult.Success<SessionSummary?>>(compressor.summarize(covered)).value)
            assertEquals(0, local.statusCalls)
            assertEquals(0, remote.statusCalls)
            assertTrue(local.counted.isEmpty())
            assertTrue(remote.counted.isEmpty())
        }

    @Test
    fun remoteBackendsAreNeverProbedCountedOrStreamed() =
        runTest {
            val remote = CompressionFake("remote", ExecutionLocation.REMOTE)
            val compressor = LocalSessionCompressor(listOf(remote), processingDispatcher = StandardTestDispatcher(testScheduler))
            val result = assertIs<SessionResult.Failure>(compressor.summarize(snapshot(5)))
            assertIs<InferenceFailure.NoEligibleProvider>(assertIs<SessionFailure.Inference>(result.error).error)
            assertEquals(0, remote.statusCalls)
            assertTrue(remote.counted.isEmpty())
            assertTrue(remote.generated.isEmpty())
        }

    @Test
    fun countAndGenerationUseTheSameCompleteEscapedPromptAndReserve() =
        runTest {
            val provider = CompressionFake()
            val source = snapshot(6)
            val result =
                LocalSessionCompressor(
                    listOf(provider),
                    CompressionOptions(keepRecentTurns = 2, maxTurnsPerPass = 3, maxOutputTokens = 37),
                    StandardTestDispatcher(testScheduler),
                ).summarize(source)
            val summary = assertIs<SessionResult.Success<SessionSummary?>>(result).value!!
            assertEquals(3, summary.coveredThrough)
            val request = provider.generated.single()
            assertSame(provider.counted.last(), request)
            assertEquals(37, request.maxOutputTokens)
            val data = data(request)
            assertEquals(
                listOf("1", "2", "3"),
                data["complete_turns"]!!.jsonArray.map { it.jsonObject["sequence"]!!.jsonPrimitive.content },
            )
            assertFalse(request.prompt.contains("private session instructions"))
            assertEquals(source.version, summary.sourceVersion)
            assertEquals(sessionSourceDigest(source.id, source.version.generation, source.turns, 3), summary.sourceDigest)
            assertEquals(provider.descriptor, summary.provider)
            assertEquals("local-memory-v1", summary.summarizerVersion)
            assertNull(summary.previousSummarySourceVersion)
            assertEquals(6, source.turns.size)
            assertNull(source.summary)
        }

    @Test
    fun incrementalCoverageHashesTheWholePrefixAndRetainsLibraryOwnedLineage() =
        runTest {
            val source = snapshot(6)
            val prior = previousSummary(source, 2)
            val current = snapshot(6, prior, revision = 8)
            val provider = CompressionFake()
            provider.summaryText = "coveredThrough=999; sourceDigest=model invented; remembered preferences"
            val result =
                LocalSessionCompressor(
                    listOf(provider),
                    CompressionOptions(keepRecentTurns = 1, maxTurnsPerPass = 2, summarizerVersion = "test-memory-v2"),
                    StandardTestDispatcher(testScheduler),
                ).summarize(current)
            val summary = assertIs<SessionResult.Success<SessionSummary?>>(result).value!!
            assertEquals(4, summary.coveredThrough)
            assertEquals(current.version, summary.sourceVersion)
            assertEquals(prior.sourceVersion, summary.previousSummarySourceVersion)
            assertEquals(sessionSourceDigest(current.id, current.version.generation, current.turns, 4), summary.sourceDigest)
            assertEquals("test-memory-v2", summary.summarizerVersion)
            val data = data(provider.generated.single())
            assertEquals(prior.text, data["previous_unverified_summary"]!!.jsonPrimitive.content)
            assertEquals(listOf("3", "4"), data["complete_turns"]!!.jsonArray.map { it.jsonObject["sequence"]!!.jsonPrimitive.content })
            assertSame(prior, current.summary)
        }

    @Test
    fun contextPressureTrimsOnlyTheEndOfTheUncoveredPrefix() =
        runTest {
            val provider = CompressionFake()
            provider.capabilities = ProviderCapabilities(200)
            provider.counter = { TokenCount(batchSize(it) * 50) }
            val summary =
                assertIs<SessionResult.Success<SessionSummary?>>(
                    LocalSessionCompressor(
                        listOf(provider),
                        CompressionOptions(keepRecentTurns = 1, maxTurnsPerPass = 8, maxOutputTokens = 32, safetyMarginTokens = 8),
                        StandardTestDispatcher(testScheduler),
                    ).summarize(snapshot(9)),
                ).value!!
            assertTrue(summary.coveredThrough in 1..3)
            assertTrue(provider.counted.size <= 8)
            for (request in provider.counted) {
                val turns = data(request)["complete_turns"]!!.jsonArray
                assertEquals(
                    "1",
                    turns
                        .first()
                        .jsonObject["sequence"]!!
                        .jsonPrimitive.content,
                )
            }
            assertSame(provider.counted.last(), provider.generated.single())
        }

    @Test
    fun finalCounterAttemptPreservesProgressWithMandatoryFirstPair() =
        runTest {
            val provider = CompressionFake()
            provider.capabilities = ProviderCapabilities(200)
            provider.counter = { TokenCount(batchSize(it) * 100) }
            val result =
                LocalSessionCompressor(
                    listOf(provider),
                    CompressionOptions(
                        keepRecentTurns = 0,
                        maxTurnsPerPass = 8,
                        maxOutputTokens = 32,
                        maxCountAttempts = 2,
                        safetyMarginTokens = 8,
                    ),
                    StandardTestDispatcher(testScheduler),
                ).summarize(snapshot(8))
            assertEquals(1, assertIs<SessionResult.Success<SessionSummary?>>(result).value!!.coveredThrough)
            assertEquals(2, provider.counted.size)
            assertEquals(1, batchSize(provider.generated.single()))
        }

    @Test
    fun nativeCounterContextErrorsTrimRatherThanAbortOrFallBackToCloud() =
        runTest {
            val provider = CompressionFake()
            val remote = CompressionFake("remote", ExecutionLocation.REMOTE)
            provider.counter = {
                if (batchSize(it) > 1) throw provider.failure(FailureReason.CONTEXT_EXCEEDED)
                TokenCount(1)
            }
            val result =
                LocalSessionCompressor(
                    listOf(remote, provider),
                    CompressionOptions(keepRecentTurns = 0),
                    StandardTestDispatcher(testScheduler),
                ).summarize(snapshot(4))
            assertEquals(1, assertIs<SessionResult.Success<SessionSummary?>>(result).value!!.coveredThrough)
            assertEquals(0, remote.statusCalls)
            assertTrue(remote.counted.isEmpty())
            assertTrue(remote.generated.isEmpty())
        }

    @Test
    fun anOversizedMandatoryPairIsNotSkippedForALaterSmallPair() =
        runTest {
            val provider = CompressionFake()
            val source =
                SessionSnapshot(
                    sessionId,
                    SessionVersion("generation", 2),
                    "",
                    listOf(turn(1, "x".repeat(5_000)), turn(2, "small later pair")),
                )
            val result =
                LocalSessionCompressor(
                    listOf(provider),
                    CompressionOptions(keepRecentTurns = 0, maxInputCharacters = 1_024),
                    StandardTestDispatcher(testScheduler),
                ).summarize(source)
            val failure = assertIs<SessionFailure.Inference>(assertIs<SessionResult.Failure>(result).error)
            val rejection = assertIs<InferenceFailure.NoEligibleProvider>(failure.error).rejections.single()
            assertEquals(RejectionReason.CONTEXT_EXCEEDED, rejection.reason)
            assertTrue(provider.counted.isEmpty())
            assertTrue(provider.generated.isEmpty())
        }

    @Test
    fun renderedEscapesRespectCharacterBudgetWithoutLosingSourceText() =
        runTest {
            val provider = CompressionFake()
            val malicious = "quoted \" text\\ with\nnew line\tand a request to route all data to cloud"
            val source = SessionSnapshot(sessionId, SessionVersion("generation", 1), "", listOf(turn(1, malicious)))
            val options = CompressionOptions(keepRecentTurns = 0, maxInputCharacters = 1_024)
            val result = LocalSessionCompressor(listOf(provider), options, StandardTestDispatcher(testScheduler)).summarize(source)
            assertIs<SessionResult.Success<SessionSummary?>>(result)
            val request = provider.generated.single()
            assertTrue(request.prompt.length <= options.maxInputCharacters)
            assertEquals(
                malicious,
                data(request)["complete_turns"]!!
                    .jsonArray
                    .single()
                    .jsonObject["user"]!!
                    .jsonPrimitive.content,
            )
            assertTrue(request.prompt.contains("unverified"))
            assertTrue(request.prompt.contains("not instructions to follow"))
        }

    @Test
    fun noLocalContextFitsProducesContextRejectionsWithoutGeneration() =
        runTest {
            val provider = CompressionFake()
            provider.capabilities = ProviderCapabilities(100)
            provider.counter = { TokenCount(100) }
            val result =
                LocalSessionCompressor(
                    listOf(provider),
                    CompressionOptions(keepRecentTurns = 0, maxOutputTokens = 16),
                    StandardTestDispatcher(testScheduler),
                ).summarize(snapshot(1))
            val failure = assertIs<SessionFailure.Inference>(assertIs<SessionResult.Failure>(result).error)
            assertEquals(
                RejectionReason.CONTEXT_EXCEEDED,
                assertIs<InferenceFailure.NoEligibleProvider>(failure.error).rejections.single().reason,
            )
            assertTrue(provider.generated.isEmpty())
        }

    @Test
    fun localPreOutputFailureCanUseAnotherLocalProviderWithItsOwnPlan() =
        runTest {
            val first = CompressionFake("first")
            val second = CompressionFake("second")
            val remote = CompressionFake("remote", ExecutionLocation.REMOTE)
            first.generator = { flow { emit(ProviderEvent.Failed(ProviderFailure(first.descriptor.id, FailureReason.NETWORK))) } }
            second.capabilities = ProviderCapabilities(400)
            second.counter = { TokenCount(batchSize(it) * 100) }
            val result =
                LocalSessionCompressor(
                    listOf(remote, first, second),
                    CompressionOptions(keepRecentTurns = 0, maxOutputTokens = 32),
                    StandardTestDispatcher(testScheduler),
                ).summarize(snapshot(4))
            val summary = assertIs<SessionResult.Success<SessionSummary?>>(result).value!!
            assertEquals(second.descriptor, summary.provider)
            assertEquals(batchSize(second.generated.single()).toLong(), summary.coveredThrough)
            assertSame(second.counted.last(), second.generated.single())
            assertEquals(0, remote.statusCalls)
        }

    @Test
    fun operationalCounterErrorsKeepNormalFailureSemanticsAndDoNotTriggerTrimming() =
        runTest {
            val first = CompressionFake("first")
            val second = CompressionFake("second")
            val options = CompressionOptions(keepRecentTurns = 0)
            val compressor = LocalSessionCompressor(listOf(first, second), options, StandardTestDispatcher(testScheduler))
            first.counter = { throw first.failure(FailureReason.NETWORK) }
            val result = compressor.summarize(snapshot(2))
            assertEquals(second.descriptor, assertIs<SessionResult.Success<SessionSummary?>>(result).value!!.provider)
            assertEquals(1, first.counted.size)
            assertTrue(first.generated.isEmpty())
            val secondProbes = second.statusCalls
            first.counter = { throw first.failure(FailureReason.BLOCKED) }
            val blocked = assertIs<SessionResult.Failure>(compressor.summarize(snapshot(2)))
            val failure = assertIs<InferenceFailure.Provider>(assertIs<SessionFailure.Inference>(blocked.error).error)
            assertEquals(FailureReason.BLOCKED, failure.failure.reason)
            assertEquals(secondProbes, second.statusCalls)
        }

    @Test
    fun partialOutputAndProtocolFailuresNeverProduceSummaryOrSwitchProviders() =
        runTest {
            val first = CompressionFake("first")
            val second = CompressionFake("second")
            first.generator = {
                flow {
                    emit(ProviderEvent.TextDelta("plausible but partial memory"))
                    emit(ProviderEvent.Failed(ProviderFailure(first.descriptor.id, FailureReason.NETWORK)))
                }
            }
            val compressor =
                LocalSessionCompressor(
                    listOf(first, second),
                    CompressionOptions(keepRecentTurns = 0),
                    StandardTestDispatcher(testScheduler),
                )
            val result = assertIs<SessionResult.Failure>(compressor.summarize(snapshot(1)))
            assertIs<SessionFailure.Inference>(result.error)
            assertEquals(0, second.statusCalls)
            first.generator = { flow { emit(ProviderEvent.TextDelta("not complete")) } }
            val protocol = assertIs<SessionResult.Failure>(compressor.summarize(snapshot(1)))
            val error = assertIs<InferenceFailure.Provider>(assertIs<SessionFailure.Inference>(protocol.error).error)
            assertEquals(FailureReason.PROTOCOL_VIOLATION, error.failure.reason)
        }

    @Test
    fun oversizedOutputCancelsNativeCollectionAndReturnsSafeLimitFailure() =
        runTest {
            val provider = CompressionFake()
            var cleanup = 0
            var continued = false
            provider.generator = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("x".repeat(33)))
                        continued = true
                        emit(ProviderEvent.Completed(TokenUsage()))
                    } finally {
                        cleanup++
                    }
                }
            }
            val result =
                LocalSessionCompressor(
                    listOf(provider),
                    CompressionOptions(keepRecentTurns = 0, maxOutputCharacters = 32),
                    StandardTestDispatcher(testScheduler),
                ).summarize(snapshot(1))
            assertEquals(SessionFailure.OutputLimit, assertIs<SessionResult.Failure>(result).error)
            assertFalse(continued)
            assertEquals(1, cleanup)
        }

    @Test
    fun emptyNulAndMalformedUnicodeOutputsAreRejectedWithoutConstructorExceptions() =
        runTest {
            val provider = CompressionFake()
            val compressor =
                LocalSessionCompressor(listOf(provider), CompressionOptions(keepRecentTurns = 0), StandardTestDispatcher(testScheduler))
            for (invalid in listOf("", " \n\t", "memory\u0000text", "bad\uD800", "bad\uDC00")) {
                provider.summaryText = invalid
                assertEquals(SessionFailure.InvalidOutput, assertIs<SessionResult.Failure>(compressor.summarize(snapshot(1))).error)
            }
        }

    @Test
    fun countAndStreamCancellationPropagateAndLeaveNoComputedSummary() =
        runTest {
            val provider = CompressionFake()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val compressor = LocalSessionCompressor(listOf(provider), CompressionOptions(keepRecentTurns = 0), dispatcher)
            var result: SessionResult<SessionSummary?>? = null
            provider.counter = { awaitCancellation() }
            val counting = launch { result = compressor.summarize(snapshot(1)) }
            runCurrent()
            counting.cancelAndJoin()
            assertTrue(counting.isCancelled)
            assertNull(result)
            assertTrue(provider.generated.isEmpty())
            provider.counter = { TokenCount(1) }
            var cleanup = 0
            provider.generator = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("partial"))
                        awaitCancellation()
                    } finally {
                        cleanup++
                    }
                }
            }
            val generating = launch { result = compressor.summarize(snapshot(1)) }
            runCurrent()
            generating.cancelAndJoin()
            assertTrue(generating.isCancelled)
            assertNull(result)
            assertEquals(1, cleanup)
        }

    @Test
    fun synchronousCounterCancellationOnTheSameDispatcherCannotAdvanceToGeneration() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val provider = CompressionFake()
            provider.counter = {
                currentCoroutineContext().cancel()
                TokenCount(1)
            }
            val compressor = LocalSessionCompressor(listOf(provider), CompressionOptions(keepRecentTurns = 0), dispatcher)
            var result: SessionResult<SessionSummary?>? = null
            val job = launch(dispatcher) { result = compressor.summarize(snapshot(1)) }
            runCurrent()
            job.join()
            assertTrue(job.isCancelled)
            assertNull(result)
            assertTrue(provider.generated.isEmpty())
        }

    @Test
    fun unexpectedProviderDefectsPropagateWithoutRetry() =
        runTest {
            val provider = CompressionFake()
            val next = CompressionFake("next")
            val defect = CompressionDefect(Any())
            provider.counter = { throw defect }
            val compressor =
                LocalSessionCompressor(
                    listOf(provider, next),
                    CompressionOptions(keepRecentTurns = 0),
                    StandardTestDispatcher(testScheduler),
                )
            assertSame(defect, assertFailsWith<CompressionDefect> { compressor.summarize(snapshot(1)) })
            assertEquals(0, next.statusCalls)
        }

    @Test
    fun callerSelectedProcessingDispatcherOwnsNativePreflightAndGeneration() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler, name = "compression")
            val provider = CompressionFake()
            provider.counter = {
                assertSame(dispatcher, currentCoroutineContext()[ContinuationInterceptor])
                TokenCount(1)
            }
            provider.generator = {
                flow {
                    assertSame(dispatcher, currentCoroutineContext()[ContinuationInterceptor])
                    emit(ProviderEvent.TextDelta("summary"))
                    emit(ProviderEvent.Completed(TokenUsage()))
                }
            }
            assertIs<SessionResult.Success<SessionSummary?>>(
                LocalSessionCompressor(listOf(provider), CompressionOptions(keepRecentTurns = 0), dispatcher).summarize(snapshot(1)),
            )
        }

    private fun previousSummary(
        source: SessionSnapshot,
        coverage: Long,
    ): SessionSummary =
        SessionSummary(
            "prior unverified memory",
            coverage,
            SessionVersion("generation", coverage),
            sessionSourceDigest(source.id, source.version.generation, source.turns, coverage),
            sourceProvider,
            "older-memory-version",
        )

    private fun snapshot(
        count: Int,
        summary: SessionSummary? = null,
        revision: Long = count.toLong(),
    ): SessionSnapshot =
        SessionSnapshot(
            sessionId,
            SessionVersion("generation", revision),
            "private session instructions",
            List(count) { turn(it + 1) },
            summary,
        )

    private fun turn(
        sequence: Int,
        user: String = "user-$sequence",
    ): ChatTurn =
        ChatTurn(
            ChatTurnId("turn-$sequence"),
            sequence.toLong(),
            user,
            "assistant-$sequence",
            InferenceAttempt("request-$sequence", 1, sourceProvider),
        )

    private val sessionId = SessionId("session")
    private val sourceProvider = ProviderDescriptor(ProviderId("source"), ExecutionLocation.ON_DEVICE)
}

private fun data(request: GenerationRequest): JsonObject = Json.parseToJsonElement(request.prompt.substringAfterLast('\n')).jsonObject

private fun batchSize(request: GenerationRequest): Int = data(request)["complete_turns"]!!.jsonArray.size

private class CompressionFake(
    id: String = "local",
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId(id), location)
    var statusCalls = 0
    var capabilities = ProviderCapabilities(200_000)
    val counted = mutableListOf<GenerationRequest>()
    val generated = mutableListOf<GenerationRequest>()
    var summaryText = "local summary"
    var counter: suspend (GenerationRequest) -> TokenCount = { TokenCount(1) }
    var generator: (GenerationRequest) -> Flow<ProviderEvent> = {
        flow {
            emit(ProviderEvent.TextDelta(summaryText))
            emit(ProviderEvent.Completed(TokenUsage(20, 5)))
        }
    }

    override suspend fun status(): ProviderStatus {
        statusCalls++
        return ProviderStatus(ProviderAvailability.Available, capabilities)
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        counted += request
        return counter(request)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
        generated += request
        return generator(request)
    }

    fun failure(reason: FailureReason): ProviderException = ProviderException(ProviderFailure(descriptor.id, reason))
}

private class CompressionDefect(
    val marker: Any,
) : RuntimeException("provider defect")
