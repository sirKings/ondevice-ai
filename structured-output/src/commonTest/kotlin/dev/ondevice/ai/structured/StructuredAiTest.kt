package dev.ondevice.ai.structured

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderCapabilities
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.routing.preferLocal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StructuredAiTest {
    @Test
    fun configurationBudgetsAreValidated() {
        assertFailsWith<IllegalArgumentException> { SchemaLimits(maxDepth = 0) }
        assertFailsWith<IllegalArgumentException> { SchemaLimits(maxDepth = 129) }
        assertFailsWith<IllegalArgumentException> { SchemaLimits(maxNodes = 0) }
        assertFailsWith<IllegalArgumentException> { SchemaLimits(maxProperties = 0) }
        assertFailsWith<IllegalArgumentException> { SchemaLimits(maxEnumValues = 0) }
        assertFailsWith<IllegalArgumentException> { SchemaLimits(maxSchemaCharacters = 0) }
        assertFailsWith<IllegalArgumentException> { StructuredOutputLimits(maxDepth = 0) }
        assertFailsWith<IllegalArgumentException> { StructuredOutputLimits(maxDepth = 129) }
        assertFailsWith<IllegalArgumentException> { StructuredOutputLimits(maxCharacters = 0) }
        assertFailsWith<IllegalArgumentException> { StructuredOutputLimits(maxNodes = 0) }
        assertFailsWith<IllegalArgumentException> { StructuredOutputLimits(maxIssues = 0) }
        assertFailsWith<IllegalArgumentException> { StructuredGenerationOptions(maxOutputTokens = 0) }
        assertFailsWith<IllegalArgumentException> { StructuredGenerationOptions(maxCorrectionAttempts = -1) }
        assertFailsWith<IllegalArgumentException> { StructuredGenerationOptions(maxCorrectionAttempts = 4) }
        val error = UnsupportedSchemaException(UnsupportedSchemaReason.UNSUPPORTED_KIND)
        assertEquals("Unsupported output schema: UNSUPPORTED_KIND", error.message)
    }

    @Test
    fun successIsTypedAndPromptSchemaIsCountedBeforeGeneration() =
        runTest {
            val p = FakeProvider()
            val ai = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler))
            val result = assertIs<StructuredResult.Success<Answer>>(ai.generate<Answer>("Give the answer"))
            assertEquals(Answer(42), result.response.value)
            assertEquals(TokenUsage(5, 6), result.response.usage)
            assertEquals(0, result.response.correctionAttempts)
            assertFalse(result.response.repaired)
            assertEquals(p.descriptor, result.response.attempt.provider)
            assertEquals(p.counted.single().prompt, p.requests.single().prompt)
            assertTrue(
                p.requests
                    .single()
                    .prompt
                    .contains(structuredSchema<Answer>().jsonSchema.toString()),
            )
            assertTrue(
                p.requests
                    .single()
                    .prompt
                    .endsWith("Task:\nGive the answer"),
            )
        }

    @Test
    fun reusableSchemaAndSyntaxRepairDoNotTriggerCorrection() =
        runTest {
            val p = FakeProvider().apply { answers += "```json\n{\"value\":42,}\n```" }
            val ai = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler))
            val result = assertIs<StructuredResult.Success<Answer>>(ai.generate("answer", structuredSchema<Answer>()))
            assertTrue(result.response.repaired)
            assertEquals(1, p.requests.size)
        }

    @Test
    fun missingFieldCorrectionIsBoundedAndPinnedToOrigin() =
        runTest {
            val p =
                FakeProvider().apply {
                    answers += "{}"
                    answers += "{\"value\":7}"
                }
            val other = FakeProvider("other")
            val ai = StructuredAi(listOf(p, other), StandardTestDispatcher(testScheduler))
            val result = assertIs<StructuredResult.Success<Answer>>(ai.generate<Answer>("answer"))
            assertEquals(Answer(7), result.response.value)
            assertEquals(1, result.response.correctionAttempts)
            assertEquals(2, p.requests.size)
            assertEquals(2, p.counted.size)
            assertEquals(0, other.statusCalls)
            assertTrue(p.requests[1].prompt.contains("MISSING_PROPERTY"))
            assertTrue(p.requests[1].prompt.contains("Previous response encoded as a JSON string"))
            assertTrue(p.requests[1].prompt.endsWith("\"{}\""))
        }

    @Test
    fun exhaustedCorrectionsReturnSafeIssuesWithoutGeneratedValues() =
        runTest {
            val p = FakeProvider().apply { repeat(4) { answers += "{\"value\":\"private-value\"}" } }
            val result =
                StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>(
                    "answer",
                    options = StructuredGenerationOptions(maxCorrectionAttempts = 3),
                )
            val error = assertIs<StructuredFailure.InvalidOutput>(assertIs<StructuredResult.Failure>(result).error)
            assertEquals(StructuredOutputFailureReason.SCHEMA_VIOLATION, error.reason)
            assertEquals(3, error.correctionAttempts)
            assertEquals(4, p.requests.size)
            assertEquals(listOf(ValidationIssue("/value", ValidationIssueReason.TYPE_MISMATCH)), error.issues)
        }

    @Test
    fun correctionCanBeDisabled() =
        runTest {
            val p = FakeProvider().apply { answers += "{}" }
            val result =
                StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>(
                    "answer",
                    options = StructuredGenerationOptions(maxCorrectionAttempts = 0),
                )
            assertIs<StructuredFailure.InvalidOutput>(assertIs<StructuredResult.Failure>(result).error)
            assertEquals(1, p.requests.size)
        }

    @Test
    fun originUnavailableDuringCorrectionDoesNotMoveToCloud() =
        runTest {
            val p =
                FakeProvider().apply {
                    answers += "{}"
                    unavailableAfter = 1
                }
            val cloud = FakeProvider("cloud", ExecutionLocation.REMOTE)
            val result =
                StructuredAi(listOf(p, cloud), StandardTestDispatcher(testScheduler)).generate<Answer>(
                    "answer",
                    policy = preferLocal(setOf(cloud.descriptor.id)),
                )
            assertIs<StructuredFailure.Inference>(assertIs<StructuredResult.Failure>(result).error)
            assertEquals(0, cloud.statusCalls)
            assertEquals(0, cloud.requests.size)
        }

    @Test
    fun localOnlyNeverSendsSchemaOrPromptToRemotePreflight() =
        runTest {
            val cloud = FakeProvider("cloud", ExecutionLocation.REMOTE)
            val result = StructuredAi(listOf(cloud), StandardTestDispatcher(testScheduler)).generate<Answer>("private task")
            assertIs<StructuredFailure.Inference>(assertIs<StructuredResult.Failure>(result).error)
            assertEquals(0, cloud.statusCalls)
            assertTrue(cloud.counted.isEmpty())
            assertTrue(cloud.requests.isEmpty())
        }

    @Test
    fun approvedCloudCorrectionsStayApprovedAndPinned() =
        runTest {
            val cloud = FakeProvider("cloud", ExecutionLocation.REMOTE).apply { answers += "{}" }
            val result =
                StructuredAi(listOf(cloud), StandardTestDispatcher(testScheduler)).generate<Answer>(
                    "answer",
                    policy = preferLocal(setOf(cloud.descriptor.id)),
                )
            assertIs<StructuredResult.Success<Answer>>(result)
            assertEquals(2, cloud.requests.size)
            assertEquals(2, cloud.statusCalls)
        }

    @Test
    fun blockedGenerationNeverTriggersSelfCorrection() =
        runTest {
            val p =
                FakeProvider().apply {
                    behavior = { emit(ProviderEvent.Failed(ProviderFailure(descriptor.id, FailureReason.BLOCKED))) }
                }
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer")
            val error = assertIs<StructuredFailure.Inference>(assertIs<StructuredResult.Failure>(result).error)
            assertEquals(FailureReason.BLOCKED, assertIs<InferenceFailure.Provider>(error.error).failure.reason)
            assertEquals(1, p.requests.size)
        }

    @Test
    fun transientInitialFailureCanUseOnlyAuthorizedFallback() =
        runTest {
            val local =
                FakeProvider().apply {
                    behavior = { emit(ProviderEvent.Failed(ProviderFailure(descriptor.id, FailureReason.UNAVAILABLE))) }
                }
            val cloud = FakeProvider("cloud", ExecutionLocation.REMOTE)
            val result =
                StructuredAi(listOf(local, cloud), StandardTestDispatcher(testScheduler)).generate<Answer>(
                    "answer",
                    policy = preferLocal(setOf(cloud.descriptor.id)),
                )
            assertEquals(cloud.descriptor, assertIs<StructuredResult.Success<Answer>>(result).response.attempt.provider)
        }

    @Test
    fun oversizedOutputCancelsUpstreamAndNeverRetries() =
        runTest {
            var cleaned = false
            val p =
                FakeProvider().apply {
                    behavior = {
                        try {
                            emit(ProviderEvent.TextDelta("x".repeat(33)))
                            awaitCancellation()
                        } finally {
                            cleaned = true
                        }
                    }
                }
            val options =
                StructuredGenerationOptions(decoding = StructuredDecodingOptions(limits = StructuredOutputLimits(maxCharacters = 32)))
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer", options = options)
            assertEquals(
                StructuredOutputFailureReason.LIMIT_EXCEEDED,
                assertIs<StructuredFailure.InvalidOutput>(assertIs<StructuredResult.Failure>(result).error).reason,
            )
            assertTrue(cleaned)
            assertEquals(1, p.requests.size)
        }

    @Test
    fun parseBudgetExhaustionNeverTriggersCorrection() =
        runTest {
            val p = FakeProvider().apply { answers += "{\"value\":42}" }
            val options = StructuredGenerationOptions(decoding = StructuredDecodingOptions(limits = StructuredOutputLimits(maxNodes = 1)))
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer", options = options)
            assertEquals(
                StructuredOutputFailureReason.LIMIT_EXCEEDED,
                assertIs<StructuredFailure.InvalidOutput>(assertIs<StructuredResult.Failure>(result).error).reason,
            )
            assertEquals(1, p.requests.size)
        }

    @Test
    fun incompleteProviderStreamIsNotRepairedIntoSuccess() =
        runTest {
            val p = FakeProvider().apply { behavior = { emit(ProviderEvent.TextDelta("{\"value\":42}")) } }
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer")
            val error = assertIs<StructuredFailure.Inference>(assertIs<StructuredResult.Failure>(result).error)
            assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<InferenceFailure.Provider>(error.error).failure.reason)
            assertEquals(1, p.requests.size)
        }

    @Test
    fun applicationValidationRunsBeforeSuccessAndCanRequestCorrection() =
        runTest {
            val p = FakeProvider().apply { answers += "{\"value\":-1}" }
            val result = StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("positive answer") { it.value > 0 }
            assertEquals(Answer(42), assertIs<StructuredResult.Success<Answer>>(result).response.value)
            assertTrue(p.requests[1].prompt.contains("APPLICATION_VALIDATION"))
        }

    @Test
    fun applicationValidationExceptionPropagatesWithoutRetry() =
        runTest {
            val p = FakeProvider()
            val bug = Bug("validator")
            assertSame(
                bug,
                assertFailsWith<Bug> {
                    StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer") { throw bug }
                },
            )
            assertEquals(1, p.requests.size)
        }

    @Test
    fun validatorCancellingSameDispatcherJobCannotReturnTypedSuccess() =
        runTest {
            val p = FakeProvider()
            val worker = StandardTestDispatcher(testScheduler)
            val ai = StructuredAi(listOf(p), worker)
            var returned = false
            val job =
                launch(worker) {
                    val ownJob = currentCoroutineContext().job
                    ai.generate<Answer>("answer") {
                        ownJob.cancel()
                        true
                    }
                    returned = true
                }
            job.join()
            assertTrue(job.isCancelled)
            assertFalse(returned)
            assertEquals(1, p.requests.size)
        }

    @Test
    fun cancellationDrainsProviderWithoutValidationOrCorrection() =
        runTest {
            val started = CompletableDeferred<Unit>()
            var cleaned = false
            var validated = false
            val p =
                FakeProvider().apply {
                    behavior = {
                        try {
                            started.complete(Unit)
                            awaitCancellation()
                        } finally {
                            cleaned = true
                        }
                    }
                }
            val job =
                launch {
                    StructuredAi(listOf(p), StandardTestDispatcher(testScheduler)).generate<Answer>("answer") {
                        validated = true
                        true
                    }
                }
            started.await()
            job.cancelAndJoin()
            assertTrue(cleaned)
            assertFalse(validated)
            assertEquals(1, p.requests.size)
        }

    @Test
    fun processingUsesInjectedDispatcherAndInvalidPromptNeverProbes() =
        runTest {
            val p = FakeProvider()
            val worker = StandardTestDispatcher(testScheduler)
            val ai = StructuredAi(listOf(p), worker)
            assertFailsWith<IllegalArgumentException> { ai.generate<Answer>(" ") }
            assertEquals(0, p.statusCalls)
            val result = CompletableDeferred<StructuredResult<Answer>>()
            val job = launch { result.complete(ai.generate<Answer>("answer", policy = localOnly())) }
            runCurrent()
            assertIs<StructuredResult.Success<Answer>>(result.await())
            job.join()
        }

    @Test
    fun providersAndIssueListsAreCopied() =
        runTest {
            val p = FakeProvider()
            val providers = mutableListOf<InferenceProvider>(p)
            val ai = StructuredAi(providers, StandardTestDispatcher(testScheduler))
            providers.clear()
            assertIs<StructuredResult.Success<Answer>>(ai.generate<Answer>("answer"))
            val issues = mutableListOf(ValidationIssue("", ValidationIssueReason.INVALID_VALUE))
            val decoded = StructuredDecodeResult.Failure(StructuredOutputFailureReason.SCHEMA_VIOLATION, issues)
            val generated = StructuredFailure.InvalidOutput(StructuredOutputFailureReason.SCHEMA_VIOLATION, issues, 0)
            issues.clear()
            assertEquals(1, decoded.issues.size)
            assertEquals(1, generated.issues.size)
        }

    @Serializable
    private data class Answer(
        val value: Int,
    )

    private class Bug(
        val identity: String,
    ) : RuntimeException()
}

private class FakeProvider(
    id: String = "local",
    location: ExecutionLocation = ExecutionLocation.ON_DEVICE,
) : InferenceProvider {
    override val descriptor = ProviderDescriptor(ProviderId(id), location)
    val answers = ArrayDeque<String>()
    val counted = mutableListOf<GenerationRequest>()
    val requests = mutableListOf<GenerationRequest>()
    var statusCalls = 0
    var unavailableAfter = Int.MAX_VALUE
    var behavior: (suspend kotlinx.coroutines.flow.FlowCollector<ProviderEvent>.() -> Unit)? = null

    override suspend fun status(): ProviderStatus {
        statusCalls++
        return ProviderStatus(
            if (requests.size >=
                unavailableAfter
            ) {
                ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY)
            } else {
                ProviderAvailability.Available
            },
            ProviderCapabilities(65_536),
        )
    }

    override suspend fun countTokens(request: GenerationRequest): TokenCount {
        counted += request
        return TokenCount(1)
    }

    override fun stream(request: GenerationRequest): Flow<ProviderEvent> =
        flow {
            requests += request
            val custom = behavior
            if (custom != null) {
                custom()
            } else {
                emit(ProviderEvent.TextDelta(if (answers.isEmpty()) "{\"value\":42}" else answers.removeFirst()))
                emit(ProviderEvent.Completed(TokenUsage(5, 6)))
            }
        }
}
