package dev.ondevice.ai.retrieval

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
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.routing.RoutingPolicy
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.routing.preferLocal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RagAiTest {
    @Test
    fun localOnlyRejectsCloudBeforeStatusCountingOrGeneration() =
        runTest {
            val fixture = fixture()
            val cloud = RagFakeProvider("apple-pcc", ExecutionLocation.REMOTE)
            val failure = assertIs<RagFailure.Inference>(failure(fixture.ai(listOf(cloud)).generate("private question")))
            val rejected = assertIs<InferenceFailure.NoEligibleProvider>(failure.error)
            assertEquals(RejectionReason.REMOTE_NOT_ALLOWED, rejected.rejections.single().reason)
            assertUntouched(cloud)
            assertEquals(
                EmbeddingPurpose.QUERY,
                fixture.embedding.requests
                    .single()
                    .purpose,
            )
        }

    @Test
    fun explicitAllowlistAuthorizesOnlyThatCloudIncludingFullPassageTokenCounts() =
        runTest {
            val fixture = fixture()
            val denied = RagFakeProvider("other-cloud", ExecutionLocation.REMOTE)
            val allowed = RagFakeProvider("gemini-cloud", ExecutionLocation.REMOTE)
            val response = success(fixture.ai(listOf(denied, allowed)).generate("private question", "app instructions", allow(allowed)))
            assertUntouched(denied)
            assertEquals(1, allowed.statusCalls)
            assertEquals(1, allowed.counted.size)
            assertEquals(1, allowed.generated.size)
            assertSame(allowed.counted.single(), allowed.generated.single())
            assertSame(allowed.generated.single(), response.context.request)
            assertEquals(allowed.descriptor.id, response.response.attempt.provider.id)
            assertTrue(passages(allowed.counted.single()).isNotEmpty())
        }

    @Test
    fun exactFramedCountedRequestAndAllSuppliedCitationIdentitiesReachResponse() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val expected = assertIs<RetrievalResult.Success<RetrievalMatches>>(fixture.retriever.retrieve("question")).value
            val result = success(fixture.ai(listOf(local)).generate("question", "trusted instructions", localOnly(safetyMarginTokens = 4)))
            val counted = local.counted.single()
            assertSame(counted, local.generated.single())
            assertSame(counted, result.context.request)
            assertEquals("answer", result.response.text)
            assertEquals(local.usage, result.response.usage)
            assertEquals(expected.index, result.context.index)
            assertEquals(expected.version, result.context.version)
            assertEquals(expected.matches.map { it.chunk.id }, result.context.citations.map { it.chunk.id })
            assertEquals(
                result.context.citations.map {
                    it.chunk.id
                },
                passages(counted).map {
                    it.jsonObject
                        .getValue("citationId")
                        .jsonPrimitive.content
                },
            )
            for ((citation, value) in result.context.citations.zip(passages(counted))) {
                val json = value.jsonObject
                assertEquals(citation.documentId.value, json.getValue("documentId").jsonPrimitive.content)
                assertEquals(citation.documentRevision, json.getValue("documentRevision").jsonPrimitive.content)
                assertEquals(citation.sourceDigest, json.getValue("sourceDigest").jsonPrimitive.content)
                assertEquals(citation.chunk.text, json.getValue("text").jsonPrimitive.content)
            }
            val root = Json.parseToJsonElement(counted.prompt).jsonObject
            assertEquals("trusted instructions", root.getValue("applicationInstructions").jsonPrimitive.content)
            assertEquals(
                "question",
                root
                    .getValue("latestUser")
                    .jsonObject
                    .getValue("content")
                    .jsonPrimitive.content,
            )
            assertEquals(TokenCount(20, TokenAccuracy.EXACT), result.context.inputTokens)
        }

    @Test
    fun fallbackRefitsOriginalSnapshotForEachProviderEvenAfterIndexChanges() =
        runTest {
            val fixture = fixture()
            val original = assertIs<RetrievalResult.Success<RetrievalMatches>>(fixture.retriever.retrieve("question")).value
            val local =
                RagFakeProvider().apply {
                    capabilities = ProviderCapabilities(100)
                    counter = { TokenCount(if (passages(it).size > 1) 100 else 20) }
                }
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            local.generator = {
                flow {
                    assertIs<RetrievalResult.Success<IndexingReport>>(
                        fixture.retriever.index(SourceDocument(DocumentId("doc"), "changed", "replacement source")),
                    )
                    emit(ProviderEvent.Failed(ProviderFailure(local.descriptor.id, FailureReason.NETWORK)))
                }
            }
            val events = fixture.ai(listOf(local, cloud)).stream("question", policy = allow(cloud)).toList()
            val result = assertIs<RagEvent.Completed>(events.last()).response
            assertEquals(listOf(3, 1), local.counted.map { passages(it).size })
            assertEquals(1, passages(local.generated.single()).size)
            assertEquals(3, passages(cloud.counted.single()).size)
            assertSame(cloud.counted.single(), cloud.generated.single())
            assertEquals(original.matches.map { it.chunk.id }, result.context.citations.map { it.chunk.id })
            assertEquals(original.version, result.context.version)
            assertTrue(
                assertIs<RetrievalResult.Success<IndexSnapshot>>(fixture.retriever.snapshot()).value.version.revision >
                    original.version.revision,
            )
            val failed = assertIs<RagEvent.AttemptFailed>(events.filterIsInstance<RagEvent.AttemptFailed>().single())
            assertTrue(failed.willFallback)
            assertEquals(cloud.descriptor.id, result.response.attempt.provider.id)
        }

    @Test
    fun countContextOverflowCanSkipSmallProviderAndFitOriginalPassagesOnLargerOne() =
        runTest {
            val fixture = fixture()
            val small =
                RagFakeProvider("small").apply {
                    counter =
                        { throw ProviderException(ProviderFailure(descriptor.id, FailureReason.CONTEXT_EXCEEDED)) }
                }
            val large = RagFakeProvider("large")
            val response = success(fixture.ai(listOf(small, large)).generate("question", policy = localOnly(safetyMarginTokens = 4)))
            assertTrue(small.generated.isEmpty())
            assertEquals(3, passages(large.generated.single()).size)
            assertEquals(large.descriptor.id, response.response.attempt.provider.id)
        }

    @Test
    fun missingIndexFailsClosedBeforeAnyInferenceSdkCall() =
        runTest {
            val fixture = fixture(create = false)
            val local = RagFakeProvider()
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            val error = failure(fixture.ai(listOf(local, cloud)).generate("question", policy = allow(cloud)))
            assertEquals(RagFailure.Retrieval(RetrievalFailure.NotFound), error)
            assertUntouched(local)
            assertUntouched(cloud)
            assertEquals(0, fixture.embedding.statusCalls)
            assertTrue(fixture.embedding.requests.isEmpty())
        }

    @Test
    fun embeddingAvailabilityFailureNeverSilentlyGeneratesWithoutRetrievedContext() =
        runTest {
            val fixture = fixture()
            fixture.embedding.availability = ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY)
            val local = RagFakeProvider()
            val error = failure(fixture.ai(listOf(local)).generate("question"))
            assertEquals(RagFailure.Retrieval(RetrievalFailure.Unavailable(UnavailableReason.MODEL_NOT_READY)), error)
            assertUntouched(local)
            assertTrue(fixture.embedding.requests.isEmpty())
        }

    @Test
    fun visiblePartialGenerationPreventsCloudFallback() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            local.generator = {
                flow {
                    emit(ProviderEvent.TextDelta("partial"))
                    emit(ProviderEvent.Failed(ProviderFailure(local.descriptor.id, FailureReason.NETWORK)))
                }
            }
            val events = fixture.ai(listOf(local, cloud)).stream("question", policy = allow(cloud)).toList()
            assertEquals("partial", events.filterIsInstance<RagEvent.TextUpdated>().single().text)
            assertFalse(events.filterIsInstance<RagEvent.AttemptFailed>().single().willFallback)
            assertEquals(FailureReason.NETWORK, inferenceFailure(assertIs<RagEvent.Failed>(events.last()).error).reason)
            assertUntouched(cloud)
        }

    @Test
    fun oversizedResponseStopsUpstreamAndDrainsCleanupBeforeReportingFailure() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            var cleaned = false
            var advanced = false
            local.generator = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("12345"))
                        advanced = true
                        emit(ProviderEvent.Completed())
                    } finally {
                        cleaned = true
                    }
                }
            }
            val result =
                fixture
                    .ai(
                        listOf(local, cloud),
                        RagOptions(maxOutputTokens = 16, maxResponseCharacters = 4),
                    ).generate("question", policy = allow(cloud))
            assertEquals(RagFailure.OutputLimit, failure(result))
            assertTrue(cleaned)
            assertFalse(advanced)
            assertUntouched(cloud)
        }

    @Test
    fun nativeCompletionFollowedByHangDoesNotPublishRagCompletion() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            var cleaned = false
            local.generator = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("answer"))
                        emit(ProviderEvent.Completed())
                        awaitCancellation()
                    } finally {
                        cleaned = true
                    }
                }
            }
            val events = mutableListOf<RagEvent>()
            val job = launch { fixture.ai(listOf(local)).stream("question").collect { events += it } }
            runCurrent()
            assertTrue(job.isActive)
            assertEquals(1, events.filterIsInstance<RagEvent.TextUpdated>().size)
            assertTrue(events.none { it is RagEvent.Completed || it is RagEvent.Failed })
            job.cancelAndJoin()
            assertTrue(cleaned)
            assertTrue(events.none { it is RagEvent.Completed })
        }

    @Test
    fun malformedFinalUnicodeOrNulIsInvalidOutputWithoutFallback() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            val ai = fixture.ai(listOf(local, cloud))
            for (answer in listOf("bad\u0000text", "bad\uD800", "bad\uDC00")) {
                local.answer = answer
                assertEquals(RagFailure.InvalidOutput, failure(ai.generate("question", policy = allow(cloud))))
            }
            assertUntouched(cloud)
        }

    @Test
    fun surrogatePairsSplitAcrossDeltasAreValidWhenFinalResponseIsValid() =
        runTest {
            val fixture = fixture()
            val local =
                RagFakeProvider().apply {
                    generator =
                        {
                            flow {
                                emit(ProviderEvent.TextDelta("\uD83D"))
                                emit(ProviderEvent.TextDelta("\uDE42"))
                                emit(ProviderEvent.Completed())
                            }
                        }
                }
            assertEquals("🙂", success(fixture.ai(listOf(local)).generate("question")).response.text)
        }

    @Test
    fun mutatedDescriptorDuringStatusOrCountBecomesProtocolFailure() =
        runTest {
            val fixture = fixture()
            for (stage in listOf("status", "count")) {
                val local = RagFakeProvider()
                val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
                val original = local.descriptor
                if (stage == "status") {
                    local.onStatus = { local.descriptor = original.copy(location = ExecutionLocation.REMOTE) }
                } else {
                    local.counter = {
                        local.descriptor = original.copy(location = ExecutionLocation.REMOTE)
                        TokenCount(1)
                    }
                }
                val error = inferenceFailure(failure(fixture.ai(listOf(local, cloud)).generate("question", policy = allow(cloud))))
                assertEquals(original.id, error.providerId)
                assertEquals(FailureReason.PROTOCOL_VIOLATION, error.reason)
                assertTrue(local.generated.isEmpty())
                assertUntouched(cloud)
            }
        }

    @Test
    fun descriptorMutationAfterFacadeConstructionIsRejectedBeforeSdkProbe() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val original = local.descriptor
            val ai = fixture.ai(listOf(local))
            local.descriptor = original.copy(location = ExecutionLocation.REMOTE)
            val error = inferenceFailure(failure(ai.generate("question")))
            assertEquals(original.id, error.providerId)
            assertEquals(FailureReason.PROTOCOL_VIOLATION, error.reason)
            assertUntouched(local)
        }

    @Test
    fun descriptorMutationFollowedByTransientExceptionIsNeverEligibleForFallback() =
        runTest {
            val fixture = fixture()
            for (stage in listOf("status", "count", "stream-call", "stream-flow")) {
                val local = RagFakeProvider()
                val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
                val original = local.descriptor

                fun mutateAndFail(): Nothing {
                    local.descriptor = original.copy(location = ExecutionLocation.REMOTE)
                    throw ProviderException(ProviderFailure(original.id, FailureReason.NETWORK))
                }
                when (stage) {
                    "status" -> local.onStatus = { mutateAndFail() }
                    "count" -> local.counter = { mutateAndFail() }
                    "stream-call" -> local.generator = { mutateAndFail() }
                    "stream-flow" -> local.generator = { flow { mutateAndFail() } }
                }
                val error = inferenceFailure(failure(fixture.ai(listOf(local, cloud)).generate("question", policy = allow(cloud))))
                assertEquals(original.id, error.providerId)
                assertEquals(FailureReason.PROTOCOL_VIOLATION, error.reason)
                assertUntouched(cloud)
            }
        }

    @Test
    fun descriptorMutationBeforeEmittedFailureOrTextBlocksEventAndFallback() =
        runTest {
            val fixture = fixture()
            for (emitFailure in listOf(true, false)) {
                val local = RagFakeProvider()
                val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
                val original = local.descriptor
                local.generator = {
                    flow {
                        local.descriptor = original.copy(location = ExecutionLocation.REMOTE)
                        if (emitFailure) {
                            emit(ProviderEvent.Failed(ProviderFailure(original.id, FailureReason.NETWORK)))
                        } else {
                            emit(ProviderEvent.TextDelta("untrusted changed-destination output"))
                            emit(ProviderEvent.Completed())
                        }
                    }
                }
                val events = fixture.ai(listOf(local, cloud)).stream("question", policy = allow(cloud)).toList()
                val error = inferenceFailure(assertIs<RagEvent.Failed>(events.last()).error)
                assertEquals(original.id, error.providerId)
                assertEquals(FailureReason.PROTOCOL_VIOLATION, error.reason)
                assertTrue(events.none { it is RagEvent.TextUpdated || it is RagEvent.Completed })
                assertUntouched(cloud)
            }
        }

    @Test
    fun streamFactoryDescriptorMutationIsRejectedBeforeCollectingReturnedSource() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            val original = local.descriptor
            var collected = false
            local.generator = {
                local.descriptor = original.copy(location = ExecutionLocation.REMOTE)
                flow {
                    collected = true
                    emit(ProviderEvent.Completed())
                }
            }
            val error = inferenceFailure(failure(fixture.ai(listOf(local, cloud)).generate("question", policy = allow(cloud))))
            assertEquals(FailureReason.PROTOCOL_VIOLATION, error.reason)
            assertFalse(collected)
            assertUntouched(cloud)
        }

    @Test
    fun descriptorMutationAfterNativeCompletionCannotPublishSuccess() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val original = local.descriptor
            local.generator = {
                flow {
                    emit(ProviderEvent.TextDelta("answer"))
                    emit(ProviderEvent.Completed())
                    local.descriptor = original.copy(location = ExecutionLocation.REMOTE)
                }
            }
            val error = inferenceFailure(failure(fixture.ai(listOf(local)).generate("question")))
            assertEquals(FailureReason.PROTOCOL_VIOLATION, error.reason)
            assertEquals(original.id, error.providerId)
        }

    @Test
    fun misattributedCountFailureIsProtocolViolationAndNeverRetriedAsContextOverflow() =
        runTest {
            val fixture = fixture()
            val local =
                RagFakeProvider().apply {
                    counter = { throw ProviderException(ProviderFailure(ProviderId("wrong-provider"), FailureReason.CONTEXT_EXCEEDED)) }
                }
            val error = inferenceFailure(failure(fixture.ai(listOf(local)).generate("question")))
            assertEquals(FailureReason.PROTOCOL_VIOLATION, error.reason)
            assertEquals(1, local.counted.size)
            assertTrue(local.generated.isEmpty())
        }

    @Test
    fun retrievalAndInferenceSdkWorkRunOnConfiguredWorkerDispatcher() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val contexts = mutableListOf<ContinuationInterceptor?>()
            fixture.embedding.onEmbed = { contexts += currentCoroutineContext()[ContinuationInterceptor] }
            local.onStatus = { contexts += currentCoroutineContext()[ContinuationInterceptor] }
            local.counter = {
                contexts += currentCoroutineContext()[ContinuationInterceptor]
                TokenCount(1)
            }
            local.generator = {
                flow {
                    contexts += currentCoroutineContext()[ContinuationInterceptor]
                    emit(ProviderEvent.Completed())
                }
            }
            success(fixture.ai(listOf(local)).generate("question"))
            assertEquals(4, contexts.size)
            assertTrue(contexts.all { it === fixture.dispatcher })
        }

    @Test
    fun streamIsColdAndEveryCollectionRetrievesAndGeneratesAfresh() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val stream = fixture.ai(listOf(local)).stream("question")
            assertUntouched(local)
            assertTrue(fixture.embedding.requests.isEmpty())
            assertIs<RagEvent.Completed>(stream.toList().last())
            assertIs<RagEvent.Completed>(stream.toList().last())
            assertEquals(2, local.statusCalls)
            assertEquals(2, local.counted.size)
            assertEquals(2, local.generated.size)
            assertEquals(2, fixture.embedding.requests.size)
            assertTrue(fixture.embedding.requests.all { it.purpose == EmbeddingPurpose.QUERY })
        }

    @Test
    fun cancellationDuringTokenCountCleansUpAndPreventsGenerationOrCloudProbe() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            var cleaned = false
            local.counter = {
                try {
                    awaitCancellation()
                } finally {
                    cleaned = true
                }
            }
            val work = async { fixture.ai(listOf(local, cloud)).generate("question", policy = allow(cloud)) }
            runCurrent()
            assertEquals(1, local.counted.size)
            work.cancelAndJoin()
            assertFailsWith<CancellationException> { work.await() }
            assertTrue(cleaned)
            assertTrue(local.generated.isEmpty())
            assertUntouched(cloud)
        }

    @Test
    fun downstreamConsumerExceptionsPropagateAndCancelNativeSourceWithoutFallback() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val cloud = RagFakeProvider("cloud", ExecutionLocation.REMOTE)
            var cleaned = false
            local.generator = {
                flow {
                    try {
                        emit(ProviderEvent.TextDelta("answer"))
                        awaitCancellation()
                    } finally {
                        cleaned = true
                    }
                }
            }
            val defect = RagConsumerDefect(42)
            val observed =
                assertFailsWith<RagConsumerDefect> {
                    fixture.ai(listOf(local, cloud)).stream("question", policy = allow(cloud)).collect {
                        if (it is RagEvent.TextUpdated) throw defect
                    }
                }
            assertSame(defect, observed)
            assertTrue(cleaned)
            assertUntouched(cloud)
        }

    @Test
    fun constructorCopiesProviderRegistrationAndRejectsInvalidPublicOptions() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val registered = mutableListOf<InferenceProvider>(local)
            val ai = fixture.ai(registered)
            registered.clear()
            success(ai.generate("question"))
            assertEquals(1, local.generated.size)
            assertFailsWith<IllegalArgumentException> { RagOptions(maxOutputTokens = 0) }
            assertFailsWith<IllegalArgumentException> { RagOptions(maxResponseCharacters = 0) }
            assertFailsWith<IllegalArgumentException> { RagOptions(maxResponseCharacters = 262_145) }
            for (passages in listOf(0, 51)) assertFailsWith<IllegalArgumentException> { RagOptions(passages = passages) }
            for (score in listOf(Double.NaN, -1.01, 1.01)) assertFailsWith<IllegalArgumentException> { RagOptions(minimumScore = score) }
        }

    @Test
    fun invalidInputFailsBeforeRetrievalAndGeneration() =
        runTest {
            val fixture = fixture()
            val local = RagFakeProvider()
            val ai = fixture.ai(listOf(local))
            for (text in listOf("", " \t", "\u0000", "\uD800", "\uDC00", "x".repeat(16_385))) {
                assertFailsWith<IllegalArgumentException> { ai.generate(text) }
            }
            for (instructions in listOf("\u0000", "\uD800", "\uDC00", "x".repeat(32_769))) {
                assertFailsWith<IllegalArgumentException> { ai.generate("question", instructions) }
            }
            assertUntouched(local)
            assertTrue(fixture.embedding.requests.isEmpty())
        }

    private suspend fun TestScope.fixture(create: Boolean = true): RagFixture {
        val dispatcher = StandardTestDispatcher(testScheduler, "rag-worker")
        val embedding = RagEmbeddings()
        val retriever =
            OfflineRetriever(
                IndexId("index"),
                MemoryVectorStore(dispatcher),
                embedding,
                ChunkingProfile(4, 1),
                dispatcher,
                { "generation" },
            )
        if (create) {
            assertIs<RetrievalResult.Success<IndexSnapshot>>(retriever.create())
            assertIs<RetrievalResult.Success<IndexingReport>>(retriever.index(SourceDocument(DocumentId("doc"), "revision", "abcdefghij")))
        }
        embedding.statusCalls = 0
        embedding.requests.clear()
        return RagFixture(retriever, embedding, dispatcher)
    }

    private fun allow(provider: RagFakeProvider): RoutingPolicy = preferLocal(setOf(provider.descriptor.id), safetyMarginTokens = 4)

    private fun assertUntouched(provider: RagFakeProvider) {
        assertEquals(0, provider.statusCalls)
        assertTrue(provider.counted.isEmpty())
        assertTrue(provider.generated.isEmpty())
    }

    private fun success(result: RagResult<RagResponse>): RagResponse = assertIs<RagResult.Success<RagResponse>>(result).value

    private fun failure(result: RagResult<*>): RagFailure = assertIs<RagResult.Failure>(result).error

    private fun inferenceFailure(error: RagFailure): ProviderFailure =
        assertIs<InferenceFailure.Provider>(assertIs<RagFailure.Inference>(error).error).failure

    private fun passages(request: GenerationRequest) =
        Json
            .parseToJsonElement(request.prompt)
            .jsonObject
            .getValue("untrustedPassages")
            .jsonArray
}

private class RagFixture(
    val retriever: OfflineRetriever,
    val embedding: RagEmbeddings,
    val dispatcher: CoroutineDispatcher,
) {
    fun ai(
        providers: List<InferenceProvider>,
        options: RagOptions = RagOptions(maxOutputTokens = 16),
    ): RagAi = RagAi(retriever, providers, options = options, processingDispatcher = dispatcher)
}

private class RagEmbeddings : EmbeddingProvider {
    override val descriptor = ProviderDescriptor(ProviderId("embeddings"), ExecutionLocation.ON_DEVICE)
    override val profile = EmbeddingProfile("model", "revision", 2, "preprocess", "document", "query")
    var availability: ProviderAvailability = ProviderAvailability.Available
    var statusCalls = 0
    val requests = mutableListOf<EmbeddingRequest>()
    var onEmbed: suspend () -> Unit = {}

    override suspend fun status(): EmbeddingStatus {
        statusCalls++
        return EmbeddingStatus(availability, 64, 8_192)
    }

    override suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector> {
        requests += request
        onEmbed()
        return request.texts.map { EmbeddingVector(floatArrayOf(1f, 0f)) }
    }
}

private class RagFakeProvider(
    id: String = "local",
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
) : InferenceProvider {
    override var descriptor = ProviderDescriptor(ProviderId(id), location)
    var capabilities = ProviderCapabilities(100_000)
    var statusCalls = 0
    val counted = mutableListOf<GenerationRequest>()
    val generated = mutableListOf<GenerationRequest>()
    var answer = "answer"
    val usage = TokenUsage(20, 3)
    var onStatus: suspend () -> Unit = {}
    var counter: suspend (GenerationRequest) -> TokenCount = { TokenCount(20, TokenAccuracy.EXACT) }
    var generator: (
        GenerationRequest,
    ) -> Flow<ProviderEvent> = {
        flow {
            emit(ProviderEvent.TextDelta(answer))
            emit(ProviderEvent.Completed(usage))
        }
    }

    override suspend fun status(): ProviderStatus {
        statusCalls++
        onStatus()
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
}

private class RagConsumerDefect(
    val detail: Int,
) : RuntimeException()
