package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenCount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionConcurrencyTest {
    @Test
    fun concurrentHandlesCommitOneVersionAndReportConflictWithoutGenerationRetry() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val gate = CompletableDeferred<Unit>()
            val loser =
                RaceProvider().apply {
                    generator =
                        {
                            flow {
                                gate.await()
                                emit(ProviderEvent.TextDelta("loser"))
                                emit(ProviderEvent.Completed())
                            }
                        }
                }
            val winner = RaceProvider()
            val first = ChatSession(id, store, listOf(loser), processingDispatcher = dispatcher)
            val second = ChatSession(id, store, listOf(winner), processingDispatcher = dispatcher)
            first.create()
            val pending = async { first.send("first", ChatTurnId("first")) }
            runCurrent()
            val committed = assertIs<SessionResult.Success<ChatResponse>>(second.send("second", ChatTurnId("second"))).value
            gate.complete(Unit)
            assertEquals(SessionFailure.Conflict(committed.version), assertIs<SessionResult.Failure>(pending.await()).error)
            assertEquals(listOf("second"), store.load(id)!!.turns.map { it.userText })
            assertEquals(1, loser.generated)
            assertEquals(1, winner.generated)
        }

    @Test
    fun concurrentMatchingTurnIdsReplayTheCanonicalWinningResponse() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val gate = CompletableDeferred<Unit>()
            val slow =
                RaceProvider().apply {
                    generator =
                        {
                            flow {
                                gate.await()
                                emit(ProviderEvent.TextDelta("discard me"))
                                emit(ProviderEvent.Completed())
                            }
                        }
                }
            val first = ChatSession(id, store, listOf(slow), processingDispatcher = dispatcher)
            val second = ChatSession(id, store, listOf(RaceProvider()), processingDispatcher = dispatcher)
            first.create()
            val pending = async { first.send("same request", turnId) }
            runCurrent()
            val winner = assertIs<SessionResult.Success<ChatResponse>>(second.send("same request", turnId)).value
            gate.complete(Unit)
            val replay = assertIs<SessionResult.Success<ChatResponse>>(pending.await()).value
            assertTrue(replay.replayed)
            assertEquals(winner.turn, replay.turn)
            assertEquals(1, store.load(id)!!.turns.size)
        }

    @Test
    fun previewDoesNotPublishCanonicalHistoryAndCompletionWaitsForCommit() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backing = MemorySessionStore(dispatcher)
            val gate = CompletableDeferred<Unit>()
            val store =
                object : SessionStore by backing {
                    override suspend fun append(
                        id: SessionId,
                        expected: SessionVersion,
                        turn: ChatTurn,
                    ): SessionWriteResult {
                        gate.await()
                        return backing.append(id, expected, turn)
                    }
                }
            val session = ChatSession(id, store, listOf(RaceProvider()), processingDispatcher = dispatcher)
            session.create()
            val events = mutableListOf<ChatEvent>()
            val job = launch { session.stream("question", turnId).collect { events += it } }
            runCurrent()
            assertTrue(events.any { it is ChatEvent.TextUpdated })
            assertFalse(events.any { it is ChatEvent.Completed })
            assertTrue(assertIs<SessionResult.Success<SessionSnapshot>>(session.snapshot()).value.turns.isEmpty())
            gate.complete(Unit)
            job.join()
            assertIs<ChatEvent.Completed>(events.last())
            assertEquals(1, backing.load(id)!!.turns.size)
        }

    @Test
    fun cancellationAfterProviderCompletionBeforeStreamClosureCannotCommit() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            var cleaned = false
            val provider =
                RaceProvider().apply {
                    generator =
                        {
                            flow {
                                try {
                                    emit(ProviderEvent.TextDelta("partial lifecycle"))
                                    emit(ProviderEvent.Completed())
                                    awaitCancellation()
                                } finally {
                                    cleaned =
                                        true
                                }
                            }
                        }
                }
            val session = ChatSession(id, store, listOf(provider), processingDispatcher = dispatcher)
            session.create()
            var result: SessionResult<ChatResponse>? = null
            val job = launch { result = session.send("question", turnId) }
            runCurrent()
            job.cancelAndJoin()
            assertTrue(cleaned)
            assertNull(result)
            assertTrue(store.load(id)!!.turns.isEmpty())
        }

    @Test
    fun cancellationAtCommittedAppendDoesNotHangAndExplicitRetryReplays() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backing = MemorySessionStore(dispatcher)
            var cancelAfterCommit = true
            val store =
                object : SessionStore by backing {
                    override suspend fun append(
                        id: SessionId,
                        expected: SessionVersion,
                        turn: ChatTurn,
                    ): SessionWriteResult {
                        val result = backing.append(id, expected, turn)
                        if (cancelAfterCommit) currentCoroutineContext().cancel()
                        return result
                    }
                }
            val provider = RaceProvider()
            val session = ChatSession(id, store, listOf(provider), processingDispatcher = dispatcher)
            session.create()
            var result: SessionResult<ChatResponse>? = null
            val job = launch(dispatcher) { result = session.send("question", turnId) }
            runCurrent()
            job.join()
            assertTrue(job.isCancelled)
            assertNull(result)
            assertEquals(1, backing.load(id)!!.turns.size)
            cancelAfterCommit = false
            assertTrue(assertIs<SessionResult.Success<ChatResponse>>(session.send("question", turnId)).value.replayed)
            assertEquals(1, provider.generated)
        }

    @Test
    fun blockedCollectorAbortsAtBufferBoundAndDoesNotRetainOperationMutex() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val provider =
                RaceProvider().apply {
                    generator = {
                        flow {
                            repeat(10) { emit(ProviderEvent.TextDelta("x")) }
                            emit(ProviderEvent.Completed())
                        }
                    }
                }
            val session =
                ChatSession(id, store, listOf(provider), options = ChatOptions(eventBufferCapacity = 1), processingDispatcher = dispatcher)
            session.create()
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<ChatEvent>()
            val first =
                launch {
                    session.stream("blocked", turnId).collect {
                        events += it
                        if (events.size == 1) release.await()
                    }
                }
            runCurrent()
            assertTrue(store.load(id)!!.turns.isEmpty())
            provider.generator = {
                flow {
                    emit(ProviderEvent.TextDelta("next"))
                    emit(ProviderEvent.Completed())
                }
            }
            assertIs<SessionResult.Success<ChatResponse>>(session.send("next", ChatTurnId("next")))
            release.complete(Unit)
            first.join()
            assertEquals(SessionFailure.SlowConsumer, assertIs<ChatEvent.Failed>(events.last()).error)
            assertEquals(listOf("next"), store.load(id)!!.turns.map { it.userText })
        }

    @Test
    fun completionCollectorCanReenterTheSameHandle() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val session = ChatSession(id, store, listOf(RaceProvider()), processingDispatcher = dispatcher)
            session.create()
            session.stream("first", turnId).collect {
                if (it is ChatEvent.Completed) assertIs<SessionResult.Success<ChatResponse>>(session.send("second", ChatTurnId("second")))
            }
            assertEquals(listOf("first", "second"), store.load(id)!!.turns.map { it.userText })
        }

    @Test
    fun staleCompressionCannotRestoreMemoryClearedByAnotherHandle() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val session = ChatSession(id, store, listOf(RaceProvider()), processingDispatcher = dispatcher)
            val other = ChatSession(id, store, emptyList(), processingDispatcher = dispatcher)
            session.create()
            session.send("source", turnId)
            val gate = CompletableDeferred<Unit>()
            val provider =
                RaceProvider().apply {
                    generator =
                        {
                            flow {
                                gate.await()
                                emit(ProviderEvent.TextDelta("stale summary"))
                                emit(ProviderEvent.Completed())
                            }
                        }
                }
            val compressor = LocalSessionCompressor(listOf(provider), CompressionOptions(keepRecentTurns = 0), dispatcher)
            val pending = async { session.compress(compressor) }
            runCurrent()
            val cleared = assertIs<SessionResult.Success<SessionSnapshot>>(other.clearSummary()).value
            gate.complete(Unit)
            assertEquals(SessionFailure.Conflict(cleared.version), assertIs<SessionResult.Failure>(pending.await()).error)
            assertNull(store.load(id)!!.summary)
        }

    @Test
    fun descriptorMutationDuringCountIsProtocolFailureBeforeGeneration() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val provider =
                RaceProvider().apply {
                    counter = {
                        descriptor = descriptor.copy(location = ExecutionLocation.REMOTE)
                        TokenCount(1)
                    }
                }
            val session = ChatSession(id, store, listOf(provider), processingDispatcher = dispatcher)
            session.create()
            val failure = assertIs<SessionFailure.Inference>(assertIs<SessionResult.Failure>(session.send("private", turnId)).error)
            assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<InferenceFailure.Provider>(failure.error).failure.reason)
            assertEquals(0, provider.generated)
            assertTrue(store.load(id)!!.turns.isEmpty())
        }

    private val id = SessionId("race-session")
    private val turnId = ChatTurnId("race-turn")
}

private class RaceProvider : InferenceProvider {
    override var descriptor = ProviderDescriptor(ProviderId("race-local"), ExecutionLocation.ON_DEVICE)
    var generated = 0
    var counter: suspend (GenerationRequest) -> TokenCount = { TokenCount(1) }
    var generator: (
        GenerationRequest,
    ) -> Flow<ProviderEvent> = {
        flow {
            emit(ProviderEvent.TextDelta("answer"))
            emit(ProviderEvent.Completed())
        }
    }

    override suspend fun status(): ProviderStatus = ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(32_768))

    override suspend fun countTokens(request: GenerationRequest): TokenCount = counter(request)

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
        generated++
        return generator(request)
    }
}
