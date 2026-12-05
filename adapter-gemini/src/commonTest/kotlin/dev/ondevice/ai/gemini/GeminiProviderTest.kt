package dev.ondevice.ai.gemini

import dev.ondevice.ai.core.Capability
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenUsage
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.routing.preferLocal
import dev.ondevice.ai.runtime.HybridAi
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.io.IOException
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
class GeminiProviderTest {
    @Test
    fun validatesProxyAndModelBeforeAnyRequests() {
        val http = HttpClient(MockEngine { error("No request expected") })
        for (url in listOf(
            "http://app.example",
            "https://user:secret@app.example",
            "https://app.example?key=secret",
            "https://app.example#fragment",
            "https://app.example?",
            "https://app.example#",
        )) {
            assertFailsWith<IllegalArgumentException> { provider(http, proxyUrl = url) }
        }
        for (model in listOf("", "../model", "model?key=secret", "models/gemini", "model#part", ".", "x".repeat(129))) {
            assertFailsWith<IllegalArgumentException> { provider(http, model = model) }
        }
        assertFailsWith<IllegalArgumentException> { provider(http, context = 0) }
        http.close()
    }

    @Test
    fun statusIsRemoteAndContentFree() =
        runTest {
            var requests = 0
            var authorizationCalls = 0
            val http =
                HttpClient(
                    MockEngine {
                        requests++
                        error("No request expected")
                    },
                )
            val provider =
                provider(http, authorization = {
                    authorizationCalls++
                    "app-session"
                })
            assertEquals(ExecutionLocation.REMOTE, provider.descriptor.location)
            val status = provider.status()
            assertIs<ProviderAvailability.Available>(status.availability)
            assertEquals(4_096, status.capabilities.contextWindowTokens)
            assertEquals(
                setOf(Capability.TEXT_GENERATION, Capability.STREAMING, Capability.STRUCTURED_OUTPUT),
                status.capabilities.features,
            )
            assertEquals(0, requests)
            assertEquals(0, authorizationCalls)
            provider.close()
            assertIs<ProviderAvailability.Unavailable>(provider.status().availability)
            provider.close()
            http.close()
        }

    @Test
    fun countUsesExactAuthenticatedProxyWireFormat() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val http =
                HttpClient(
                    MockEngine { request ->
                        requests += request
                        respond("{\"totalTokens\":23}", headers = jsonHeaders)
                    },
                )
            val provider = provider(http)
            val count = provider.countTokens(GenerationRequest("Private input", 16))
            assertEquals(23, count.tokens)
            assertEquals(TokenAccuracy.EXACT, count.accuracy)
            val request = requests.single()
            assertEquals("https://app.example/proxy/v1beta/models/gemini-test:countTokens", request.url.toString())
            assertEquals("Bearer app-session", request.headers[HttpHeaders.Authorization])
            assertFalse(request.url.toString().contains("app-session"))
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val content =
                body
                    .getValue("contents")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("user", content.getValue("role").jsonPrimitive.content)
            assertEquals(
                "Private input",
                content
                    .getValue("parts")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("text")
                    .jsonPrimitive.content,
            )
            assertFalse("generationConfig" in body)
            provider.close()
            http.close()
        }

    @Test
    fun streamsTextAndFinalUsageWithFreshAuthorization() =
        runTest {
            var authorizations = 0
            val requests = mutableListOf<HttpRequestData>()
            val http =
                HttpClient(
                    MockEngine { request ->
                        requests += request
                        if (request.url.encodedPath.endsWith(":countTokens")) {
                            respond("{\"totalTokens\":3}", headers = jsonHeaders)
                        } else {
                            respond(sse(text("Hello "), text("world", "STOP", usage = true)), headers = sseHeaders)
                        }
                    },
                )
            val provider = provider(http, authorization = { "session-${++authorizations}" })
            provider.countTokens(GenerationRequest("Hello", 17))
            val events = provider.stream(GenerationRequest("Hello", 17)).toList()
            assertEquals(
                listOf(ProviderEvent.TextDelta("Hello "), ProviderEvent.TextDelta("world"), ProviderEvent.Completed(TokenUsage(3, 2))),
                events,
            )
            assertEquals(2, authorizations)
            val generation = requests.last()
            assertEquals("https://app.example/proxy/v1beta/models/gemini-test:streamGenerateContent?alt=sse", generation.url.toString())
            assertEquals("Bearer session-2", generation.headers[HttpHeaders.Authorization])
            assertEquals("text/event-stream", generation.headers[HttpHeaders.Accept])
            val config =
                Json
                    .parseToJsonElement(
                        generation.body.toByteArray().decodeToString(),
                    ).jsonObject
                    .getValue("generationConfig")
                    .jsonObject
            assertEquals("1", config.getValue("candidateCount").jsonPrimitive.content)
            assertEquals("17", config.getValue("maxOutputTokens").jsonPrimitive.content)
            provider.close()
            http.close()
        }

    @Test
    fun unknownUsageStaysUnknownAndThoughtsAreNotReturned() =
        runTest {
            val event =
                """
                {"candidates":[{"content":{"parts":[
                  {"text":"internal", "thought":true},{"text":"answer"}
                ]},"finishReason":"STOP"}]}
                """.trimIndent()
            assertEquals(listOf(ProviderEvent.TextDelta("answer"), ProviderEvent.Completed()), events(sse(event)))
        }

    @Test
    fun handlesCrLfCommentsBomAndMultilineData() =
        runTest {
            val data =
                "\uFEFF: keepalive\r\nevent: message\r\nid: 12\r\ndata: {\r\n" +
                    "data: \"candidates\":[{\"content\":{\"parts\":[{\"text\":\"café 🐈\"}]}," +
                    "\"finishReason\":\"STOP\"}]}\r\n\r\n"
            assertEquals(listOf(ProviderEvent.TextDelta("café 🐈"), ProviderEvent.Completed()), events(data))
        }

    @Test
    fun decodesSseWhenEveryUtf8ByteArrivesSeparately() =
        runTest {
            val channel = ByteChannel(autoFlush = true)
            val decoded = mutableListOf<String>()
            val payload = """{"text":"café 🐈"}"""
            val reader = async { readSse(channel, GeminiResponseLimits(), id) { decoded += it } }
            runCurrent()
            for (byte in "data: $payload\r\n\r\n".encodeToByteArray()) {
                channel.writeFully(byteArrayOf(byte))
                runCurrent()
            }
            channel.close()
            reader.await()
            assertEquals(listOf(payload), decoded)
        }

    @Test
    fun completeFinalJsonAtEofIsProcessed() =
        runTest {
            assertEquals(listOf(ProviderEvent.TextDelta("done"), ProviderEvent.Completed()), events("data: ${text("done", "STOP")}"))
        }

    @Test
    fun supportsUsageOnlyEventAfterStop() =
        runTest {
            val response = sse(text("done", "STOP"), """{"usageMetadata":{"promptTokenCount":7,"candidatesTokenCount":2}}""")
            assertEquals(ProviderEvent.Completed(TokenUsage(7, 2)), events(response).last())
        }

    @Test
    fun emptyOrUnfinishedResponseFailsWithoutSuccess() =
        runTest {
            for (response in listOf("", ": keepalive\n\n", sse(text("unfinished")), "data: {\"candidates\":[")) {
                val events = events(response)
                assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<ProviderEvent.Failed>(events.last()).failure.reason)
                assertFalse(events.any { it is ProviderEvent.Completed })
            }
        }

    @Test
    fun blockAndNonStopFinishReasonsAreTerminal() =
        runTest {
            val reasons =
                mapOf(
                    "SAFETY" to FailureReason.BLOCKED,
                    "RECITATION" to FailureReason.BLOCKED,
                    "PROHIBITED_CONTENT" to FailureReason.BLOCKED,
                    "MAX_TOKENS" to FailureReason.INVALID_OUTPUT,
                    "CONTINUATION" to FailureReason.INVALID_OUTPUT,
                    "UNKNOWN_FUTURE_REASON" to FailureReason.INVALID_OUTPUT,
                )
            for ((finish, reason) in reasons) {
                val events = events(sse(text("must not expose", finish)))
                assertEquals(
                    listOf(
                        ProviderEvent.Failed(
                            dev.ondevice.ai.core
                                .ProviderFailure(id, reason),
                        ),
                    ),
                    events,
                )
            }
            val blocked = events(sse("""{"promptFeedback":{"blockReason":"SAFETY"}}"""))
            assertEquals(FailureReason.BLOCKED, assertIs<ProviderEvent.Failed>(blocked.single()).failure.reason)
        }

    @Test
    fun rejectsMultipleCandidatesAndUnexpectedToolParts() =
        runTest {
            for (data in listOf(
                """{"candidates":[{},{}]}""",
                """{"candidates":[{"index":1,"finishReason":"STOP"}]}""",
                """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"unexpected"}}]},"finishReason":"STOP"}]}""",
                """{"candidates":[{"content":{"parts":[{"text":2}]},"finishReason":"STOP"}]}""",
            )) {
                assertIs<ProviderEvent.Failed>(events(sse(data)).single())
            }
        }

    @Test
    fun rejectsEventsAfterFinishedCandidate() =
        runTest {
            val result = events(sse(text("done", "STOP"), text("late")))
            assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<ProviderEvent.Failed>(result.last()).failure.reason)
            assertFalse(result.any { it is ProviderEvent.Completed })
        }

    @Test
    fun rejectsMalformedUsageAndJsonShapes() =
        runTest {
            for (data in listOf(
                "[]",
                "not json",
                """{"candidates":{}}""",
                """{"candidates":[{"finishReason":3}]}""",
                """{"usageMetadata":{"promptTokenCount":-1}}""",
                """{"usageMetadata":{"candidatesTokenCount":"2"}}""",
                """{"candidates":[{"content":{"parts":[{"text":"x","thought":"true"}]}}]}""",
            )) {
                assertEquals(FailureReason.PROTOCOL_VIOLATION, assertIs<ProviderEvent.Failed>(events(sse(data)).single()).failure.reason)
            }
        }

    @Test
    fun rejectsExcessiveJsonNestingWithoutRetainingInputInErrors() =
        runTest {
            val nested = "[".repeat(70) + "0" + "]".repeat(70)
            val response = sse("""{"extra":$nested,"candidates":[{"finishReason":"STOP"}]}""")
            val result = assertIs<ProviderEvent.Failed>(events(response).single())
            assertEquals(FailureReason.PROTOCOL_VIOLATION, result.failure.reason)
            val http =
                HttpClient(MockEngine { respond("""{"private":"sensitive","extra":$nested,"totalTokens":1}""", headers = jsonHeaders) })
            val provider = provider(http)
            val failure = assertFailsWith<ProviderException> { provider.countTokens(GenerationRequest("x")) }
            assertEquals(FailureReason.PROTOCOL_VIOLATION, failure.failure.reason)
            assertFalse(failure.toString().contains("sensitive"))
            assertEquals(null, failure.cause)
            provider.close()
            http.close()
        }

    @Test
    fun rejectsInvalidTokenCountsAndBoundsCountResponse() =
        runTest {
            for (body in listOf(
                "{}",
                "[]",
                "{",
                """{"totalTokens":-1}""",
                """{"totalTokens":"2"}""",
                """{"totalTokens":1.5}""",
                """{"totalTokens":2147483648}""",
            )) {
                val http = HttpClient(MockEngine { respond(body, headers = jsonHeaders) })
                val provider = provider(http)
                assertEquals(
                    FailureReason.PROTOCOL_VIOLATION,
                    assertFailsWith<ProviderException> {
                        provider.countTokens(GenerationRequest("x"))
                    }.failure.reason,
                )
                provider.close()
                http.close()
            }
            val http = HttpClient(MockEngine { respond("{\"totalTokens\":2}", headers = jsonHeaders) })
            val provider = provider(http, limits = GeminiResponseLimits(maxCountResponseBytes = 4))
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> {
                    provider.countTokens(GenerationRequest("x"))
                }.failure.reason,
            )
            provider.close()
            http.close()
        }

    @Test
    fun boundsLinesEventsResponsesAndOutput() =
        runTest {
            val response = sse(text("too long", "STOP"))
            for (limits in listOf(
                GeminiResponseLimits(maxLineBytes = 3),
                GeminiResponseLimits(maxEventBytes = 3),
                GeminiResponseLimits(maxResponseBytes = 3),
                GeminiResponseLimits(maxOutputCharacters = 2),
            )) {
                assertEquals(
                    FailureReason.PROTOCOL_VIOLATION,
                    assertIs<ProviderEvent.Failed>(events(response, limits).last()).failure.reason,
                )
            }
            for (create in listOf<() -> GeminiResponseLimits>(
                { GeminiResponseLimits(maxLineBytes = 0) },
                { GeminiResponseLimits(maxEventBytes = 0) },
                { GeminiResponseLimits(maxResponseBytes = 0) },
                { GeminiResponseLimits(maxOutputCharacters = 0) },
                { GeminiResponseLimits(maxCountResponseBytes = 0) },
            )) {
                assertFailsWith<IllegalArgumentException> { create() }
            }
        }

    @Test
    fun mapsHttpFailuresWithoutReadingSensitiveBodiesOrRetrying() =
        runTest {
            val expected =
                mapOf(
                    400 to FailureReason.INVALID_REQUEST,
                    401 to FailureReason.AUTHENTICATION_FAILED,
                    403 to FailureReason.AUTHENTICATION_FAILED,
                    404 to FailureReason.INVALID_REQUEST,
                    408 to FailureReason.NETWORK,
                    409 to FailureReason.UNAVAILABLE,
                    413 to FailureReason.CONTEXT_EXCEEDED,
                    429 to FailureReason.RATE_LIMITED,
                    500 to FailureReason.UNAVAILABLE,
                    503 to FailureReason.UNAVAILABLE,
                    504 to FailureReason.NETWORK,
                )
            for ((status, reason) in expected) {
                var requests = 0
                val http =
                    HttpClient(
                        MockEngine {
                            requests++
                            respond("sensitive diagnostic", HttpStatusCode.fromValue(status))
                        },
                    )
                val provider = provider(http)
                val failure = assertFailsWith<ProviderException> { provider.countTokens(GenerationRequest("private")) }
                assertEquals(reason, failure.failure.reason)
                assertFalse(failure.toString().contains("sensitive"))
                assertEquals(1, requests)
                val streamFailure = assertIs<ProviderEvent.Failed>(provider.stream(GenerationRequest("private")).toList().single())
                assertEquals(reason, streamFailure.failure.reason)
                assertEquals(2, requests)
                provider.close()
                http.close()
            }
        }

    @Test
    fun neverFollowsRedirectsToAnotherOrigin() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val http =
                HttpClient(
                    MockEngine { request ->
                        requests += request
                        respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://other.example/steal"))
                    },
                ) { followRedirects = true }
            val provider = provider(http)
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertFailsWith<ProviderException> {
                    provider.countTokens(GenerationRequest("private"))
                }.failure.reason,
            )
            assertEquals(1, requests.size)
            assertEquals("app.example", requests.single().url.host)
            provider.close()
            http.close()
        }

    @Test
    fun localOnlyPreventsTokenCountingAuthorizationAndGeneration() =
        runTest {
            var authorizations = 0
            var requests = 0
            val http =
                HttpClient(
                    MockEngine {
                        requests++
                        error("No request expected")
                    },
                )
            val provider =
                provider(http, authorization = {
                    authorizations++
                    "app-session"
                })
            val result = HybridAi(listOf(provider)).generate("private", policy = localOnly())
            assertIs<InferenceResult.Failure>(result)
            assertEquals(0, authorizations)
            assertEquals(0, requests)
            provider.close()
            http.close()
        }

    @Test
    fun authorizedRuntimeUsesCountingAndGeneration() =
        runTest {
            val http =
                HttpClient(
                    MockEngine { request ->
                        if (request.url.encodedPath.endsWith(":countTokens")) {
                            respond("{\"totalTokens\":1}", headers = jsonHeaders)
                        } else {
                            respond(sse(text("answer", "STOP")), headers = sseHeaders)
                        }
                    },
                )
            val provider = provider(http)
            val result = HybridAi(listOf(provider)).generate("question", policy = preferLocal(setOf(id)))
            assertEquals(
                "answer",
                assertIs<InferenceResult.Success<*>>(result).let { (it.value as dev.ondevice.ai.core.TextResponse).text },
            )
            provider.close()
            http.close()
        }

    @Test
    fun validatesApplicationTokensWithoutExposingOrTransmittingThem() =
        runTest {
            var requests = 0
            val http =
                HttpClient(
                    MockEngine {
                        requests++
                        error("No request expected")
                    },
                )
            for (token in listOf("", "unsafe token", "secret\r\nInjected: yes", "a".repeat(8_193))) {
                val provider = provider(http, authorization = { token })
                val error = assertFailsWith<ProviderException> { provider.countTokens(GenerationRequest("private")) }
                assertEquals(FailureReason.AUTHENTICATION_FAILED, error.failure.reason)
                assertEquals(
                    FailureReason.AUTHENTICATION_FAILED,
                    assertIs<ProviderEvent.Failed>(provider.stream(GenerationRequest("private")).toList().single()).failure.reason,
                )
                assertEquals("GeminiProvider", provider.toString())
                provider.close()
            }
            assertEquals(0, requests)
            http.close()
        }

    @Test
    fun preservesCancellationAndUnexpectedAuthorizationFailures() =
        runTest {
            val http = HttpClient(MockEngine { error("No request expected") })
            val cancelled = AppCancellation(Any())
            val provider = provider(http, authorization = { throw cancelled })
            assertSame(cancelled, assertFailsWith<CancellationException> { provider.countTokens(GenerationRequest("x")) })
            assertSame(cancelled, assertFailsWith<CancellationException> { provider.stream(GenerationRequest("x")).toList() })
            provider.close()
            val defect = AppFailure(Any())
            val faulty = provider(http, authorization = { throw defect })
            assertSame(defect, assertFailsWith<IllegalStateException> { faulty.stream(GenerationRequest("x")).toList() })
            faulty.close()
            http.close()
        }

    @Test
    fun mapsNetworkIoErrorsAndPreservesConsumerExceptions() =
        runTest {
            val http = HttpClient(MockEngine { throw IOException("network details") })
            val provider = provider(http)
            assertEquals(
                FailureReason.NETWORK,
                assertFailsWith<ProviderException> { provider.countTokens(GenerationRequest("x")) }.failure.reason,
            )
            assertEquals(
                FailureReason.NETWORK,
                assertIs<ProviderEvent.Failed>(provider.stream(GenerationRequest("x")).toList().single()).failure.reason,
            )
            provider.close()
            http.close()
            val workingHttp = HttpClient(MockEngine { respond(sse(text("x", "STOP")), headers = sseHeaders) })
            val working = provider(workingHttp)
            val consumerError = AppIoFailure(Any())
            assertSame(
                consumerError,
                assertFailsWith<IOException> { working.stream(GenerationRequest("x")).collect { throw consumerError } },
            )
            working.close()
            workingHttp.close()
        }

    @Test
    fun rejectsWrongContentTypeAndInvalidUtf8() =
        runTest {
            val http = HttpClient(MockEngine { respond(sse(text("x", "STOP")), headers = jsonHeaders) })
            val provider = provider(http)
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertIs<ProviderEvent.Failed>(provider.stream(GenerationRequest("x")).toList().single()).failure.reason,
            )
            provider.close()
            http.close()
            val invalid = HttpClient(MockEngine { respond(ByteReadChannel(byteArrayOf(0xff.toByte(), 10)), headers = sseHeaders) })
            val invalidProvider = provider(invalid)
            assertEquals(
                FailureReason.PROTOCOL_VIOLATION,
                assertIs<ProviderEvent.Failed>(invalidProvider.stream(GenerationRequest("x")).toList().single()).failure.reason,
            )
            invalidProvider.close()
            invalid.close()
        }

    @Test
    fun handlesFragmentedNetworkBytesAndCancelsResponseOnEarlyCollection() =
        runTest {
            val channel = ByteChannel(autoFlush = true)
            val ready = CompletableDeferred<Unit>()
            val http = HttpClient(MockEngine { respond(channel, headers = sseHeaders) })
            val provider = provider(http)
            val writer =
                backgroundScope.launch {
                    for (byte in sse(text("café 🐈")).encodeToByteArray()) {
                        channel.writeFully(byteArrayOf(byte))
                        yield()
                    }
                    ready.complete(Unit)
                    awaitCancellation()
                }
            val first = async { provider.stream(GenerationRequest("x")).first() }
            ready.await()
            assertEquals(ProviderEvent.TextDelta("café 🐈"), first.await())
            runCurrent()
            assertTrue(channel.isClosedForRead)
            writer.cancel()
            provider.close()
            http.close()
        }

    @Test
    fun closesDerivedClientWithoutClosingCallerClient() =
        runTest {
            var requests = 0
            val http =
                HttpClient(
                    MockEngine {
                        requests++
                        respond("ok")
                    },
                )
            val provider = provider(http)
            provider.close()
            provider.close()
            assertEquals(
                FailureReason.UNAVAILABLE,
                assertFailsWith<ProviderException> { provider.countTokens(GenerationRequest("x")) }.failure.reason,
            )
            assertEquals(
                FailureReason.UNAVAILABLE,
                assertIs<ProviderEvent.Failed>(provider.stream(GenerationRequest("x")).toList().single()).failure.reason,
            )
            http.get("https://app.example/health")
            assertEquals(1, requests)
            http.close()
        }

    @Test
    fun usesConfiguredProcessingDispatcherForCountingAndStreaming() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler, name = "Gemini processing")
            val observed = mutableListOf<ContinuationInterceptor?>()
            val http =
                HttpClient(
                    MockEngine { request ->
                        if (request.url.encodedPath.endsWith(":countTokens")) {
                            respond("{\"totalTokens\":1}", headers = jsonHeaders)
                        } else {
                            respond(sse(text("answer", "STOP")), headers = sseHeaders)
                        }
                    },
                )
            val provider =
                provider(http, dispatcher = dispatcher, authorization = {
                    observed += currentCoroutineContext()[ContinuationInterceptor]
                    "app-session"
                })
            provider.countTokens(GenerationRequest("x"))
            assertIs<ProviderEvent.Completed>(provider.stream(GenerationRequest("x")).toList().last())
            assertEquals(listOf<ContinuationInterceptor?>(dispatcher, dispatcher), observed)
            provider.close()
            http.close()
        }

    @Test
    fun exposesAndEnforcesConfiguredOutputCapacity() =
        runTest {
            val http = HttpClient(MockEngine { error("No request expected") })
            val provider = provider(http, output = 512)
            assertEquals(4_096, provider.status().capabilities.contextWindowTokens)
            assertEquals(512, provider.status().capabilities.maxOutputTokens)
            val oversized = provider.stream(GenerationRequest("x", maxOutputTokens = 513)).toList()
            assertEquals(FailureReason.INVALID_REQUEST, assertIs<ProviderEvent.Failed>(oversized.single()).failure.reason)
            assertFailsWith<IllegalArgumentException> { provider(http, output = 0) }
            assertFailsWith<IllegalArgumentException> { provider(http, output = 4_097) }
            provider.close()
            http.close()
        }

    @Test
    fun configuredDispatcherCancellationStopsWorkWithoutSendingRequest() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            var requests = 0
            val http =
                HttpClient(
                    MockEngine {
                        requests++
                        error("No request expected")
                    },
                )
            for (streaming in listOf(false, true)) {
                val entered = CompletableDeferred<Unit>()
                val cleaned = CompletableDeferred<Unit>()
                val provider =
                    provider(http, dispatcher = dispatcher, authorization = {
                        entered.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cleaned.complete(Unit)
                        }
                    })
                val job =
                    launch {
                        if (streaming) {
                            provider.stream(GenerationRequest("x")).collect()
                        } else {
                            provider.countTokens(GenerationRequest("x"))
                        }
                    }
                entered.await()
                job.cancelAndJoin()
                assertTrue(cleaned.isCompleted)
                assertTrue(job.isCancelled)
                provider.close()
            }
            assertEquals(0, requests)
            http.close()
        }

    @Test
    fun mapsExplicitStreamErrorEnvelopesSafely() =
        runTest {
            val expected =
                mapOf(
                    "UNAUTHENTICATED" to FailureReason.AUTHENTICATION_FAILED,
                    "RESOURCE_EXHAUSTED" to FailureReason.RATE_LIMITED,
                    "UNAVAILABLE" to FailureReason.UNAVAILABLE,
                    "INVALID_ARGUMENT" to FailureReason.INVALID_REQUEST,
                    "UNKNOWN" to FailureReason.PROTOCOL_VIOLATION,
                )
            for ((status, reason) in expected) {
                val response = sse("""{"error":{"status":"$status","message":"private diagnostic"}}""")
                val failure = assertIs<ProviderEvent.Failed>(events(response).single())
                assertEquals(reason, failure.failure.reason)
                assertFalse(failure.toString().contains("private diagnostic"))
            }
        }

    private suspend fun events(
        response: String,
        limits: GeminiResponseLimits = GeminiResponseLimits(),
    ): List<ProviderEvent> {
        val http = HttpClient(MockEngine { respond(response, headers = sseHeaders) })
        val provider = provider(http, limits = limits)
        return try {
            provider.stream(GenerationRequest("synthetic")).toList()
        } finally {
            provider.close()
            http.close()
        }
    }

    private fun provider(
        client: HttpClient,
        proxyUrl: String = "https://app.example/proxy/v1beta/",
        model: String = "gemini-test",
        context: Int = 4_096,
        limits: GeminiResponseLimits = GeminiResponseLimits(),
        dispatcher: CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Default,
        output: Int = context,
        authorization: suspend () -> String = { "app-session" },
    ): GeminiProvider = GeminiProvider(client, proxyUrl, model, context, authorization, id, limits, dispatcher, output)

    private fun sse(vararg events: String): String =
        events.joinToString("") { event ->
            event.lineSequence().joinToString(separator = "\n", postfix = "\n\n") { "data: $it" }
        }

    private fun text(
        value: String,
        finish: String? = null,
        usage: Boolean = false,
    ): String =
        buildString {
            append("{\"candidates\":[{\"index\":0,\"content\":{\"parts\":[{\"text\":")
            append(kotlinx.serialization.json.JsonPrimitive(value))
            append("}]}")
            if (finish != null) append(",\"finishReason\":\"$finish\"")
            append("}]")
            if (usage) append(",\"usageMetadata\":{\"promptTokenCount\":3,\"candidatesTokenCount\":2}")
            append("}")
        }

    private val id = ProviderId("gemini-test")
    private val sseHeaders = headersOf(HttpHeaders.ContentType, "text/event-stream; charset=utf-8")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
}

private class AppCancellation(
    val payload: Any,
) : CancellationException("app cancelled")

private class AppFailure(
    val payload: Any,
) : IllegalStateException("app defect")

private class AppIoFailure(
    val payload: Any,
) : IOException("consumer defect")

private fun OutgoingContent.toByteArray(): ByteArray = (this as OutgoingContent.ByteArrayContent).bytes()
