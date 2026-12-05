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
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.RejectionReason
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.TokenUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionTest {
    @Test
    fun createResumeSnapshotAndDeleteDoNotProbeInferenceProviders() =
        runTest {
            val fixture = fixture()
            assertEquals(SessionFailure.NotFound, failure(fixture.session.snapshot()))
            assertEquals(SessionFailure.NotFound, failure(fixture.session.resume()))
            val created = success(fixture.session.create("instructions \"quoted\"\nline"))
            assertEquals(SessionVersion("generation", 0), created.version)
            assertEquals("instructions \"quoted\"\nline", created.instructions)
            assertTrue(created.turns.isEmpty())
            assertNull(created.summary)
            assertEquals(SessionFailure.AlreadyExists, failure(fixture.session.create("replacement")))
            assertSame(created, success(fixture.session.snapshot()))
            val resumed = chat(fixture.store, listOf(fixture.provider), fixture.dispatcher)
            assertSame(created, success(resumed.resume()))
            assertSame(created, success(resumed.snapshot()))
            success(resumed.delete())
            assertNull(fixture.store.load(sessionId))
            assertEquals(SessionFailure.NotFound, failure(resumed.snapshot()))
            assertEquals(SessionFailure.NotFound, failure(resumed.delete()))
            assertEquals(0, fixture.provider.statusCalls)
            assertTrue(fixture.provider.counted.isEmpty())
            assertTrue(fixture.provider.generated.isEmpty())
        }

    @Test
    fun completePairCommitsOnlyAfterTheNativeStreamClosesNormally() =
        runTest {
            val fixture = fixture()
            success(fixture.session.create())
            val terminalEmitted = CompletableDeferred<Unit>()
            val closeNative = CompletableDeferred<Unit>()
            fixture.provider.generator = {
                flow {
                    emit(ProviderEvent.TextDelta("complete-looking response"))
                    emit(ProviderEvent.Completed(TokenUsage(12, 5)))
                    terminalEmitted.complete(Unit)
                    closeNative.await()
                }
            }
            val pending = async { fixture.session.send("user question", ChatTurnId("turn")) }
            runCurrent()
            terminalEmitted.await()
            assertTrue(
                fixture.store
                    .load(sessionId)!!
                    .turns
                    .isEmpty(),
            )
            assertFalse(pending.isCompleted)
            closeNative.complete(Unit)
            val response = success(pending.await())
            val stored = fixture.store.load(sessionId)!!
            assertEquals(1, stored.turns.size)
            assertSame(stored.turns.single(), response.turn)
            assertEquals("user question", response.turn.userText)
            assertEquals("complete-looking response", response.turn.assistantText)
            assertEquals(ChatTurnId("turn"), response.turn.id)
            assertEquals(1L, response.turn.sequence)
            assertEquals(stored.version, response.version)
            assertFalse(response.replayed)
        }

    @Test
    fun responseMetadataPreservesActualUnknownUsageAndSeparatePreflightCounts() =
        runTest {
            val fixture = fixture(ChatOptions(maxOutputTokens = 17))
            success(fixture.session.create())
            fixture.provider.usage = TokenUsage()
            val response = success(fixture.session.send("question", ChatTurnId("turn")))
            assertEquals(fixture.provider.descriptor, response.turn.attempt.provider)
            assertTrue(
                response.turn.attempt.requestId
                    .isNotBlank(),
            )
            assertEquals(1, response.turn.attempt.number)
            assertNull(response.turn.inputTokens)
            assertNull(response.turn.outputTokens)
            val context = assertNotNull(response.context)
            assertEquals(TokenCount(42, TokenAccuracy.EXACT), context.inputTokens)
            assertEquals(0, context.retainedTurnCount)
            assertEquals(0, context.omittedTurnCount)
            assertNull(context.firstRetainedSequence)
            assertFalse(context.summaryUsed)
            assertEquals(
                17,
                fixture.provider.generated
                    .single()
                    .maxOutputTokens,
            )
        }

    @Test
    fun subsequentTurnCountsAndStreamsTheExactPromptWithPriorCompletePair() =
        runTest {
            val fixture = fixture()
            val instructions = "App instructions: quote \"notes\"\nPreserve uncertainty."
            success(fixture.session.create(instructions))
            val firstUser = "First \"question\"\nline"
            fixture.provider.answer = "First answer\nwith details"
            val first = success(fixture.session.send(firstUser, ChatTurnId("first")))
            fixture.provider.answer = "Second answer"
            val second = success(fixture.session.send("Latest question", ChatTurnId("second")))
            val generated = fixture.provider.generated.last()
            assertSame(fixture.provider.counted.last(), generated)
            val prompt = Json.parseToJsonElement(generated.prompt).jsonObject
            assertEquals(instructions, prompt["applicationInstructions"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, prompt["unverifiedDerivedSummary"])
            val history = prompt["history"]!!.jsonArray
            assertEquals(2, history.size)
            assertEquals("user", history[0].jsonObject["role"]!!.jsonPrimitive.content)
            assertEquals(firstUser, history[0].jsonObject["content"]!!.jsonPrimitive.content)
            assertEquals("assistant", history[1].jsonObject["role"]!!.jsonPrimitive.content)
            assertEquals(first.turn.assistantText, history[1].jsonObject["content"]!!.jsonPrimitive.content)
            assertEquals("Latest question", prompt["latestUser"]!!.jsonObject["content"]!!.jsonPrimitive.content)
            val context = assertNotNull(second.context)
            assertEquals(1, context.retainedTurnCount)
            assertEquals(1L, context.firstRetainedSequence)
            assertEquals(
                2,
                fixture.store
                    .load(sessionId)!!
                    .turns.size,
            )
        }

    @Test
    fun ordinaryInferenceFailuresAndPartialOrTruncatedStreamsNeverAppend() =
        runTest {
            val fixture = fixture()
            success(fixture.session.create())
            val provider = fixture.provider
            val cases: List<Pair<FailureReason, (GenerationRequest) -> Flow<ProviderEvent>>> =
                listOf(
                    FailureReason.NETWORK to {
                        flow {
                            emit(
                                ProviderEvent.Failed(ProviderFailure(provider.descriptor.id, FailureReason.NETWORK)),
                            )
                        }
                    },
                    FailureReason.BLOCKED to
                        { flow { throw ProviderException(ProviderFailure(provider.descriptor.id, FailureReason.BLOCKED)) } },
                    FailureReason.NETWORK to {
                        flow {
                            emit(ProviderEvent.TextDelta("partial reply"))
                            emit(ProviderEvent.Failed(ProviderFailure(provider.descriptor.id, FailureReason.NETWORK)))
                        }
                    },
                    FailureReason.PROTOCOL_VIOLATION to { flow { emit(ProviderEvent.TextDelta("truncated without terminal event")) } },
                    FailureReason.PROTOCOL_VIOLATION to {
                        flow {
                            emit(ProviderEvent.TextDelta("terminal was premature"))
                            emit(ProviderEvent.Completed(TokenUsage()))
                            throw ProviderException(ProviderFailure(provider.descriptor.id, FailureReason.NETWORK))
                        }
                    },
                )
            for ((index, item) in cases.withIndex()) {
                provider.generator = item.second
                val error = assertIs<SessionFailure.Inference>(failure(fixture.session.send("question", ChatTurnId("failed-$index"))))
                assertEquals(item.first, assertIs<InferenceFailure.Provider>(error.error).failure.reason)
                val stored = fixture.store.load(sessionId)!!
                assertTrue(stored.turns.isEmpty())
                assertEquals(0L, stored.version.revision)
            }
        }

    @Test
    fun oversizedResponseCancelsTheSourceAndDoesNotBecomeCanonical() =
        runTest {
            val fixture = fixture(ChatOptions(maxResponseCharacters = 4))
            success(fixture.session.create())
            var cleaned = false
            var advanced = false
            fixture.provider.generator = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("12345"))
                        advanced = true
                        emit(ProviderEvent.Completed(TokenUsage()))
                    } finally {
                        cleaned = true
                    }
                }
            }
            assertEquals(SessionFailure.OutputLimit, failure(fixture.session.send("question", ChatTurnId("oversized"))))
            assertTrue(cleaned)
            assertFalse(advanced)
            assertTrue(
                fixture.store
                    .load(sessionId)!!
                    .turns
                    .isEmpty(),
            )
        }

    @Test
    fun malformedNativeTextCannotBecomeCanonical() =
        runTest {
            val fixture = fixture()
            success(fixture.session.create())
            for ((index, text) in listOf("bad\u0000text", "bad\uD800", "bad\uDC00").withIndex()) {
                fixture.provider.answer = text
                assertEquals(SessionFailure.InvalidOutput, failure(fixture.session.send("question", ChatTurnId("invalid-$index"))))
                assertTrue(
                    fixture.store
                        .load(sessionId)!!
                        .turns
                        .isEmpty(),
                )
            }
        }

    @Test
    fun explicitTurnIdReplaysAcrossNewHandlesWithoutAnotherSdkCall() =
        runTest {
            val fixture = fixture()
            success(fixture.session.create())
            val turnId = ChatTurnId("stable-turn")
            val first = success(fixture.session.send("question", turnId))
            val statusCalls = fixture.provider.statusCalls
            val countCalls = fixture.provider.counted.size
            val replayHandle = chat(fixture.store, emptyList(), fixture.dispatcher)
            val replayed = success(replayHandle.send("question", turnId))
            assertTrue(replayed.replayed)
            assertSame(first.turn, replayed.turn)
            assertEquals(first.version, replayed.version)
            assertNull(replayed.context)
            assertEquals(statusCalls, fixture.provider.statusCalls)
            assertEquals(countCalls, fixture.provider.counted.size)
            assertEquals(1, fixture.provider.generated.size)
            assertEquals(
                1,
                fixture.store
                    .load(sessionId)!!
                    .turns.size,
            )
        }

    @Test
    fun sameColdFlowRecollectionReplaysItsOriginalTurnId() =
        runTest {
            val fixture = fixture()
            success(fixture.session.create())
            val operation = fixture.session.stream("question")
            assertEquals(0, fixture.provider.statusCalls)
            assertTrue(fixture.provider.generated.isEmpty())
            val first = operation.toList()
            val replay = operation.toList()
            assertFalse(assertIs<ChatEvent.Completed>(first.last()).response.replayed)
            val repeated = assertIs<ChatEvent.Completed>(replay.single()).response
            assertTrue(repeated.replayed)
            assertEquals(assertIs<ChatEvent.Completed>(first.last()).response.turn.id, repeated.turn.id)
            assertEquals(1, fixture.provider.generated.size)
            assertEquals(
                1,
                fixture.store
                    .load(sessionId)!!
                    .turns.size,
            )
        }

    @Test
    fun reusingAnIdWithDifferentUserTextFailsBeforeInference() =
        runTest {
            val fixture = fixture()
            success(fixture.session.create())
            val turnId = ChatTurnId("stable-turn")
            val first = success(fixture.session.send("original question", turnId))
            val statusCalls = fixture.provider.statusCalls
            assertEquals(SessionFailure.IdempotencyConflict, failure(fixture.session.send("changed question", turnId)))
            assertEquals(statusCalls, fixture.provider.statusCalls)
            assertEquals(1, fixture.provider.generated.size)
            assertSame(
                first.turn,
                fixture.store
                    .load(sessionId)!!
                    .turns
                    .single(),
            )
        }

    @Test
    fun constructorCopiesProviderRegistration() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val local = ChatFakeProvider()
            val remote = ChatFakeProvider("remote", ExecutionLocation.REMOTE)
            val providers = mutableListOf<InferenceProvider>(local)
            val session = chat(store, providers, dispatcher)
            providers.clear()
            providers += remote
            success(session.create())
            success(session.send("question", ChatTurnId("turn")))
            assertEquals(1, local.generated.size)
            assertEquals(0, remote.statusCalls)
            assertTrue(remote.counted.isEmpty())
            assertTrue(remote.generated.isEmpty())
        }

    @Test
    fun localOnlyNeverProbesOrCountsCloudHistoryPrompts() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val store = MemorySessionStore(dispatcher)
            val remote = ChatFakeProvider("apple-pcc", ExecutionLocation.REMOTE)
            val session = chat(store, listOf(remote), dispatcher)
            success(session.create("private instructions"))
            val error = assertIs<SessionFailure.Inference>(failure(session.send("private question", ChatTurnId("turn"))))
            assertEquals(
                RejectionReason.REMOTE_NOT_ALLOWED,
                assertIs<InferenceFailure.NoEligibleProvider>(error.error).rejections.single().reason,
            )
            assertEquals(0, remote.statusCalls)
            assertTrue(remote.counted.isEmpty())
            assertTrue(remote.generated.isEmpty())
            assertTrue(store.load(sessionId)!!.turns.isEmpty())
        }

    @Test
    fun invalidInputsAndInstructionsFailBeforeInferenceOrStorageMutation() =
        runTest {
            val fixture = fixture()
            for (instructions in listOf("\u0000", "\uD800", "\uDC00", "x".repeat(32_769))) {
                assertFailsWith<IllegalArgumentException> { fixture.session.create(instructions) }
                assertNull(fixture.store.load(sessionId))
            }
            success(fixture.session.create())
            for (input in listOf("", " \n", "\u0000", "\uD800", "\uDC00", "x".repeat(65_537))) {
                assertFailsWith<IllegalArgumentException> { fixture.session.send(input, ChatTurnId("unused")) }
            }
            assertEquals(0, fixture.provider.statusCalls)
            assertTrue(fixture.provider.counted.isEmpty())
            assertTrue(fixture.provider.generated.isEmpty())
            assertTrue(
                fixture.store
                    .load(sessionId)!!
                    .turns
                    .isEmpty(),
            )
        }

    @Test
    fun generationBindingRejectsRecreatedRecordsUntilExplicitResume() =
        runTest {
            val fixture = fixture()
            val old = success(fixture.session.create("old instructions"))
            val replacement = chat(fixture.store, listOf(fixture.provider), fixture.dispatcher, generation = "new-generation")
            success(replacement.resume())
            success(replacement.delete())
            val fresh = success(replacement.create("fresh instructions"))
            assertTrue(old.version.generation != fresh.version.generation)
            assertEquals(SessionFailure.Conflict(fresh.version), failure(fixture.session.snapshot()))
            assertEquals(SessionFailure.Conflict(fresh.version), failure(fixture.session.send("stale request", ChatTurnId("stale"))))
            assertEquals(0, fixture.provider.statusCalls)
            assertSame(fresh, success(fixture.session.resume()))
            success(fixture.session.send("new request", ChatTurnId("fresh-turn")))
            val stored = fixture.store.load(sessionId)!!
            assertEquals("new-generation", stored.version.generation)
            assertEquals("fresh instructions", stored.instructions)
            assertEquals("new request", stored.turns.single().userText)
        }

    @Test
    fun expectedStorageFailuresAreSafeDomainResultsWithoutAppending() =
        runTest {
            val fixture = fixture()
            val faulted = ChatFaultStore(fixture.store)
            val session = chat(faulted, listOf(fixture.provider), fixture.dispatcher)
            faulted.failedOperation = "create"
            faulted.reason = SessionStorageFailureReason.CLOSED
            assertEquals(SessionFailure.Storage(SessionStorageFailureReason.CLOSED), failure(session.create()))
            assertNull(fixture.store.load(sessionId))
            faulted.failedOperation = null
            success(session.create())
            faulted.failedOperation = "append"
            faulted.reason = SessionStorageFailureReason.IO
            assertEquals(SessionFailure.Storage(SessionStorageFailureReason.IO), failure(session.send("question", ChatTurnId("turn"))))
            assertTrue(
                fixture.store
                    .load(sessionId)!!
                    .turns
                    .isEmpty(),
            )
            faulted.failedOperation = "load"
            faulted.reason = SessionStorageFailureReason.CORRUPT
            assertEquals(SessionFailure.Storage(SessionStorageFailureReason.CORRUPT), failure(session.snapshot()))
            assertEquals(SessionFailure.Storage(SessionStorageFailureReason.CORRUPT), failure(session.resume()))
            faulted.failedOperation = "delete"
            assertEquals(SessionFailure.Storage(SessionStorageFailureReason.CORRUPT), failure(session.delete()))
            assertNotNull(fixture.store.load(sessionId))
        }

    @Test
    fun unexpectedStorageDefectsPropagateUnchanged() =
        runTest {
            val fixture = fixture()
            val faulted = ChatFaultStore(fixture.store)
            val session = chat(faulted, listOf(fixture.provider), fixture.dispatcher)
            success(session.create())
            val defect = ChatStoreDefect(Any())
            faulted.failedOperation = "load"
            faulted.defect = defect
            assertSame(defect, assertFailsWith<ChatStoreDefect> { session.snapshot() })
            faulted.failedOperation = "append"
            assertSame(defect, assertFailsWith<ChatStoreDefect> { session.send("question", ChatTurnId("turn")) })
            assertTrue(
                fixture.store
                    .load(sessionId)!!
                    .turns
                    .isEmpty(),
            )
        }

    @Test
    fun explicitCompressionAndClearUseSourceVersionsAndRetainAllTurns() =
        runTest {
            val fixture = fixture()
            success(fixture.session.create())
            success(fixture.session.send("one", ChatTurnId("one")))
            success(fixture.session.send("two", ChatTurnId("two")))
            val source = fixture.store.load(sessionId)!!
            fixture.provider.answer = "unverified compressed memory"
            val compressor =
                LocalSessionCompressor(
                    listOf(fixture.provider),
                    CompressionOptions(keepRecentTurns = 1, maxTurnsPerPass = 1),
                    fixture.dispatcher,
                )
            val compressed = success(fixture.session.compress(compressor))
            val summary = assertNotNull(compressed.summary)
            assertEquals(source.version, summary.sourceVersion)
            assertEquals(1L, summary.coveredThrough)
            assertEquals(sessionSourceDigest(sessionId, source.version.generation, source.turns, 1), summary.sourceDigest)
            assertEquals(source.version.revision + 1, compressed.version.revision)
            assertEquals(source.turns, compressed.turns)
            val nativeCalls = fixture.provider.generated.size
            val upToDate = success(fixture.session.compress(compressor))
            assertEquals(compressed.version, upToDate.version)
            assertEquals(nativeCalls, fixture.provider.generated.size)
            val cleared = success(fixture.session.clearSummary())
            assertNull(cleared.summary)
            assertEquals(compressed.version.revision + 1, cleared.version.revision)
            assertEquals(source.turns, cleared.turns)
            assertEquals(nativeCalls, fixture.provider.generated.size)
        }

    private fun TestScope.fixture(options: ChatOptions = ChatOptions()): ChatFixture {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = MemorySessionStore(dispatcher)
        val provider = ChatFakeProvider()
        return ChatFixture(store, provider, chat(store, listOf(provider), dispatcher, options = options), dispatcher)
    }

    private fun chat(
        store: SessionStore,
        providers: List<InferenceProvider>,
        dispatcher: CoroutineDispatcher,
        generation: String = "generation",
        options: ChatOptions = ChatOptions(),
    ): ChatSession =
        ChatSession(sessionId, store, providers, options = options, processingDispatcher = dispatcher, generationIdGenerator = {
            generation
        })

    private fun <T> success(result: SessionResult<T>): T = assertIs<SessionResult.Success<T>>(result).value

    private fun failure(result: SessionResult<*>): SessionFailure = assertIs<SessionResult.Failure>(result).error

    private val sessionId = SessionId("session")
}

private class ChatFixture(
    val store: MemorySessionStore,
    val provider: ChatFakeProvider,
    val session: ChatSession,
    val dispatcher: CoroutineDispatcher,
)

private class ChatFakeProvider(
    id: String = "local",
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId(id), location)
    var statusCalls = 0
    val counted = mutableListOf<GenerationRequest>()
    val generated = mutableListOf<GenerationRequest>()
    var answer = "assistant response"
    var usage = TokenUsage(12, 3)
    var generator: (GenerationRequest) -> Flow<ProviderEvent> = {
        flow {
            emit(ProviderEvent.TextDelta(answer))
            emit(ProviderEvent.Completed(usage))
        }
    }

    override suspend fun status(): ProviderStatus {
        statusCalls++
        return ProviderStatus(ProviderAvailability.Available, ProviderCapabilities(100_000))
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        counted += request
        return TokenCount(42, TokenAccuracy.EXACT)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> {
        generated += request
        return generator(request)
    }
}

private class ChatFaultStore(
    private val delegate: SessionStore,
) : SessionStore {
    var failedOperation: String? = null
    var reason = SessionStorageFailureReason.IO
    var defect: ChatStoreDefect? = null

    private fun check(operation: String) {
        if (failedOperation == operation) {
            defect?.let { throw it }
            throw SessionStorageException(reason)
        }
    }

    override suspend fun create(initial: SessionSnapshot): SessionWriteResult {
        check("create")
        return delegate.create(initial)
    }

    override suspend fun load(id: SessionId): SessionSnapshot? {
        check("load")
        return delegate.load(id)
    }

    override suspend fun append(
        id: SessionId,
        expected: SessionVersion,
        turn: ChatTurn,
    ): SessionWriteResult {
        check("append")
        return delegate.append(id, expected, turn)
    }

    override suspend fun replaceSummary(
        id: SessionId,
        expected: SessionVersion,
        summary: SessionSummary?,
    ): SessionWriteResult {
        check("replace")
        return delegate.replaceSummary(id, expected, summary)
    }

    override suspend fun delete(
        id: SessionId,
        expected: SessionVersion,
    ): SessionDeleteResult {
        check("delete")
        return delegate.delete(id, expected)
    }
}

private class ChatStoreDefect(
    val marker: Any,
) : RuntimeException("storage defect")
