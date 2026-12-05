package dev.ondevice.ai.gemini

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
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GeminiConstraintTest {
    @Test
    fun checksCompatibilityWithoutAuthorizationOrHttp() =
        runTest {
            var requests = 0
            var authorizations = 0
            val http =
                HttpClient(
                    MockEngine {
                        requests++
                        error("No request expected")
                    },
                )
            val provider =
                provider(http) {
                    authorizations++
                    "app-session"
                }
            assertIs<ConstraintSupport.Supported>(provider.checkConstraint(portableConstraint()))
            assertTrue(Capability.STRUCTURED_OUTPUT in provider.status().capabilities.features)
            assertEquals(0, requests)
            assertEquals(0, authorizations)
            provider.close()
            assertEquals(
                ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNAVAILABLE_BACKEND),
                provider.checkConstraint(portableConstraint()),
            )
            http.close()
        }

    @Test
    fun sendsNativeSchemaAndPreservesPromptAndStreamedJsonText() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val output = """{ "state" : "ready", "count" : 3, "score" : 0.5, "tags" : ["x"], "note" : null, "ok" : true }"""
            val http =
                HttpClient(
                    MockEngine { request ->
                        requests += request
                        respond(completedSse(output), headers = sseHeaders)
                    },
                )
            val provider = provider(http)
            val request = GenerationRequest("Private\n\"input\" 🧪", portableConstraint(), maxOutputTokens = 37)
            assertEquals(
                listOf<ProviderEvent>(ProviderEvent.TextDelta(output), ProviderEvent.Completed()),
                provider.stream(request).toList(),
            )
            val httpRequest = requests.single()
            assertEquals("https://app.example/proxy/models/gemini-test:streamGenerateContent?alt=sse", httpRequest.url.toString())
            assertEquals("Bearer app-session", httpRequest.headers[HttpHeaders.Authorization])
            val expected =
                Json.parseToJsonElement(
                    """
                    {
                      "contents":[{"role":"user","parts":[{"text":"Private\n\"input\" 🧪"}]}],
                      "generationConfig":{
                        "candidateCount":1,
                        "maxOutputTokens":37,
                        "responseMimeType":"application/json",
                        "responseJsonSchema":{
                          "type":"object",
                          "properties":{
                            "state":{"type":"string","enum":["ready","waiting"]},
                            "count":{"type":"integer","minimum":-12,"maximum":12},
                            "score":{"type":"number","minimum":-1.5,"maximum":1.5},
                            "tags":{"type":"array","items":{"type":"string"}},
                            "note":{"anyOf":[{"type":"string"},{"type":"null"}]},
                            "ok":{"type":"boolean"}
                          },
                          "required":["state","count","score","tags","ok"],
                          "additionalProperties":false
                        }
                      }
                    }
                    """.trimIndent(),
                )
            assertEquals(expected, body(httpRequest))
            provider.close()
            http.close()
        }

    @Test
    fun countsNativeSchemaWithAnExplicitlyEstimatedFullRequest() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            var authorizations = 0
            val http =
                HttpClient(
                    MockEngine { request ->
                        requests += request
                        if (request.url.encodedPath.endsWith(":countTokens")) {
                            respond("""{"totalTokens":73}""", headers = jsonHeaders)
                        } else {
                            respond(completedSse("{}"), headers = sseHeaders)
                        }
                    },
                )
            val provider = provider(http) { "session-${++authorizations}" }
            val constraint = portableConstraint()
            val request = GenerationRequest("Private input", constraint, maxOutputTokens = 41)
            val count = provider.countTokens(request)
            assertEquals(73, count.tokens)
            assertEquals(TokenAccuracy.ESTIMATED, count.accuracy)
            provider.stream(request).toList()
            val countHttp = requests.first()
            assertEquals("https://app.example/proxy/models/gemini-test:countTokens", countHttp.url.toString())
            assertEquals("Bearer session-1", countHttp.headers[HttpHeaders.Authorization])
            val countBody = body(countHttp)
            assertEquals(setOf("generateContentRequest"), countBody.keys)
            val full = countBody.getValue("generateContentRequest").jsonObject
            assertEquals(setOf("model", "contents", "generationConfig"), full.keys)
            assertEquals("models/gemini-test", full.getValue("model").jsonPrimitive.content)
            val countContent =
                full
                    .getValue("contents")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("user", countContent.getValue("role").jsonPrimitive.content)
            val countParts = countContent.getValue("parts").jsonArray
            assertEquals(2, countParts.size)
            assertEquals(
                "Private input",
                countParts[0]
                    .jsonObject
                    .getValue("text")
                    .jsonPrimitive.content,
            )
            assertEquals(
                constraint.schemaJson,
                countParts[1]
                    .jsonObject
                    .getValue("text")
                    .jsonPrimitive.content,
            )
            val generated = body(requests.last())
            assertEquals(generated.getValue("generationConfig"), full.getValue("generationConfig"))
            assertEquals(
                Json.parseToJsonElement(constraint.schemaJson),
                full.getValue("generationConfig").jsonObject.getValue("responseJsonSchema"),
            )
            val generatedParts =
                generated
                    .getValue("contents")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("parts")
                    .jsonArray
            assertEquals(1, generatedParts.size)
            assertEquals(
                "Private input",
                generatedParts
                    .single()
                    .jsonObject
                    .getValue("text")
                    .jsonPrimitive.content,
            )
            assertEquals(2, authorizations)
            provider.close()
            http.close()
        }

    @Test
    fun rejectsUnsupportedDirectRequestsBeforeAuthorizationOrNetwork() =
        runTest {
            var requests = 0
            var authorizations = 0
            val http =
                HttpClient(
                    MockEngine {
                        requests++
                        error("No request expected")
                    },
                )
            val provider =
                provider(http) {
                    authorizations++
                    "app-session"
                }
            val unsupported =
                listOf(
                    JsonOutputConstraint(JsonSchemaValue.Integer(Long.MIN_VALUE, Long.MAX_VALUE)) to
                        ConstraintUnsupportedReason.UNSUPPORTED_RANGE,
                    JsonOutputConstraint(JsonSchemaValue.Character) to ConstraintUnsupportedReason.UNSUPPORTED_FEATURE,
                    JsonOutputConstraint(JsonSchemaValue.Array(JsonSchemaValue.Nullable(JsonSchemaValue.Character))) to
                        ConstraintUnsupportedReason.UNSUPPORTED_FEATURE,
                )
            for ((constraint, reason) in unsupported) {
                assertEquals(ConstraintSupport.Unsupported(reason), provider.checkConstraint(constraint))
                val request = GenerationRequest("Private input", constraint)
                assertEquals(
                    FailureReason.INVALID_REQUEST,
                    assertFailsWith<ProviderException> { provider.countTokens(request) }.failure.reason,
                )
                assertEquals(
                    FailureReason.INVALID_REQUEST,
                    assertIs<ProviderEvent.Failed>(provider.stream(request).toList().single()).failure.reason,
                )
            }
            assertEquals(0, requests)
            assertEquals(0, authorizations)
            provider.close()
            http.close()
        }

    @Test
    fun supportsExactSafeIntegerBoundariesButRejectsWiderRanges() =
        runTest {
            val http = HttpClient(MockEngine { error("No request expected") })
            val provider = provider(http)
            assertIs<ConstraintSupport.Supported>(
                provider.checkConstraint(JsonOutputConstraint(JsonSchemaValue.Integer(-9_007_199_254_740_991L, 9_007_199_254_740_991L))),
            )
            for (range in listOf(-9_007_199_254_740_992L to 0L, 0L to 9_007_199_254_740_992L)) {
                assertEquals(
                    ConstraintSupport.Unsupported(ConstraintUnsupportedReason.UNSUPPORTED_RANGE),
                    provider.checkConstraint(JsonOutputConstraint(JsonSchemaValue.Integer(range.first, range.second))),
                )
            }
            provider.close()
            http.close()
        }

    @Test
    fun plainTextWireAndExactCountRemainUnchanged() =
        runTest {
            val requests = mutableListOf<HttpRequestData>()
            val http =
                HttpClient(
                    MockEngine { request ->
                        requests += request
                        if (request.url.encodedPath.endsWith(":countTokens")) {
                            respond("""{"totalTokens":3}""", headers = jsonHeaders)
                        } else {
                            respond(completedSse("ordinary text"), headers = sseHeaders)
                        }
                    },
                )
            val provider = provider(http)
            val request = GenerationRequest("Text request", maxOutputTokens = 17)
            assertEquals(TokenAccuracy.EXACT, provider.countTokens(request).accuracy)
            assertEquals(
                listOf<ProviderEvent>(ProviderEvent.TextDelta("ordinary text"), ProviderEvent.Completed()),
                provider.stream(request).toList(),
            )
            assertEquals(setOf("contents"), body(requests.first()).keys)
            assertEquals(setOf("candidateCount", "maxOutputTokens"), body(requests.last()).getValue("generationConfig").jsonObject.keys)
            assertFalse(body(requests.last()).toString().contains("responseJsonSchema"))
            provider.close()
            http.close()
        }

    @Test
    fun compatibilityChecksPreserveCancellation() =
        runTest {
            val http = HttpClient(MockEngine { error("No request expected") })
            val provider = provider(http)
            val cancelled = Job().apply { cancel() }
            assertFailsWith<CancellationException> {
                withContext(cancelled) { provider.checkConstraint(portableConstraint()) }
            }
            provider.close()
            http.close()
        }

    private fun portableConstraint(): JsonOutputConstraint =
        JsonOutputConstraint(
            JsonSchemaValue.Object(
                listOf(
                    JsonSchemaProperty("state", JsonSchemaValue.String(listOf("ready", "waiting"))),
                    JsonSchemaProperty("count", JsonSchemaValue.Integer(-12, 12)),
                    JsonSchemaProperty("score", JsonSchemaValue.Number(-1.5, 1.5)),
                    JsonSchemaProperty("tags", JsonSchemaValue.Array(JsonSchemaValue.String())),
                    JsonSchemaProperty("note", JsonSchemaValue.Nullable(JsonSchemaValue.String()), required = false),
                    JsonSchemaProperty("ok", JsonSchemaValue.Boolean),
                ),
            ),
        )

    private fun provider(
        client: HttpClient,
        token: suspend () -> String = { "app-session" },
    ): GeminiProvider = GeminiProvider(client, "https://app.example/proxy/", "gemini-test", 4_096, token)

    private fun body(request: HttpRequestData): JsonObject =
        Json.parseToJsonElement((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject

    private fun completedSse(text: String): String =
        "data: {\"candidates\":[{\"index\":0,\"content\":{\"parts\":[{\"text\":${JsonPrimitive(text)}}]},\"finishReason\":\"STOP\"}]}\n\n"

    private val sseHeaders = headersOf(HttpHeaders.ContentType, "text/event-stream")
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
}
