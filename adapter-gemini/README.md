# Gemini cloud adapter

`GeminiProvider` implements the shared inference contract on Android, iOS, and JVM.
It sends Gemini-compatible HTTP requests to an **application-owned HTTPS proxy**.
No production Gemini API key belongs in the mobile application or this library.
The proxy authenticates the application's users, authorizes models, applies billing
and quota controls, and holds its own Google credentials server-side.

This adapter is implemented and covered by synthetic MockEngine tests. It has not
been validated against a live billable Gemini account or an application backend.
The context capacity is explicit configuration and must match the selected model.
Set the separate `maxOutputTokens` capacity when the model's output limit is smaller
than its context window; it defaults to the context capacity and must fit within it.
The configured model and proxy must support Gemini's `responseJsonSchema` wire
format for guided JSON output. Tool calling, multimodal input, and remote
embeddings are outside this adapter's current capability set.

## Construction

```kotlin
val gemini = GeminiProvider(
    client = applicationHttpClient,
    proxyUrl = "https://api.example.com/gemini/v1beta/",
    model = configuredModelId,
    contextWindowTokens = configuredContextCapacity,
    accessToken = { applicationSession.accessToken() },
)

val ai = HybridAi(listOf(localProvider, gemini))
val result = ai.generate(
    prompt = "Summarize these notes",
    policy = preferLocal(allowedCloudProviders = setOf(gemini.descriptor.id)),
)
```

The HTTP client and its platform engine are supplied by the application. The
provider derives a client that disables redirects, automatic built-in request
retries, and automatic HTTP-status exceptions. Close the provider when its owner
is finished, then close the application's client at its own lifecycle boundary.
Closing this provider does not close the supplied client or its shared engine.

Inject only HTTP plugins you trust. Plugins that log prompts or authorization,
rewrite destinations, or independently replay requests can violate the intended
privacy and attempt limits. Application authentication tokens must be nonempty,
bounded printable ASCII without whitespace; the adapter supplies `Bearer` syntax.
Token suppliers are called for each request so short-lived application tokens can
refresh outside the inference implementation. They are not Google API keys.
Request rendering, authentication callbacks, network work, and response parsing run
on an injectable `processingDispatcher`, which defaults to `Dispatchers.Default`.
Token suppliers that need a particular application dispatcher must switch to it
explicitly. Tests can inject a dispatcher controlled by their coroutine scheduler.
Ktor's native response callbacks may run on an engine dispatcher. The adapter
returns parsing to the configured dispatcher and uses a rendezvous channel flow,
preserving backpressure and cancellation across that callback boundary.

`status()` makes no network call and reports configured local readiness, not
server reachability, account entitlement, or model availability. Remote counting
is a real content-bearing request. `localOnly()` prevents the router from invoking
status, authentication, token counting, or generation on this adapter.

## Proxy contract

The configured prefix must use HTTPS and contain no userinfo, query, or fragment.
The model must be a single identifier containing only letters, digits, `.`, `_`,
and `-`, beginning with a letter or digit. The library appends these endpoints:

- `POST models/{model}:countTokens` with a Gemini `contents` text request. A
  successful JSON response contains a non-negative integer `totalTokens`.
  Constrained requests instead use a nested `generateContentRequest` containing
  `model`, `contents`, and the same `generationConfig` as generation. Its contents
  include an extra schema text part for counting only; see the estimation rule below.
- `POST models/{model}:streamGenerateContent?alt=sse` with the same `contents`
  plus `generationConfig.candidateCount = 1` and `maxOutputTokens`. A successful
  response uses `Content-Type: text/event-stream` and Gemini response objects in
  SSE `data` events.

Guided JSON requests add `generationConfig.responseMimeType = "application/json"`
and `responseJsonSchema`. The schema is rendered from the core's bounded schema
values, and its `$schema` dialect annotation is omitted from the upstream field.
Generation keeps the original prompt text unchanged. `checkConstraint()` makes no
HTTP request and never calls the authorization supplier. Nullable fields, closed
objects, arrays, enums, and supported numeric ranges use Gemini's native schema
mode. Full-width `Long` ranges and `Char` constraints are rejected before counting
or generation: the portable native profile limits integers to the exact IEEE 754
range, and Gemini ignores string-length constraints. The structured-output layer
can explicitly choose validated text generation for those schemas instead.

Plain text counts report `EXACT` for the returned remote tokenizer result.
Constrained counts report `ESTIMATED`: Gemini does not guarantee that token counting
includes all server-rendered schema steering. Counting an additional schema text
part accounts for its size without changing the real generation prompt. This is
an approximation, not a guaranteed upper bound on billable input or a context-fit
guarantee. Applications should keep a context margin and handle server rejection.
Every generated JSON value still needs independent client-side validation.

Both requests use `Authorization: Bearer <application-session-token>`. The proxy
must validate this token and substitute its server-side Google authentication.
It must enforce its own allowlist of model IDs and request/output limits. It must
not turn an arbitrary URL supplied by a client into an upstream destination.

All 3xx responses are rejected without following their `Location`. HTTP 401/403
become terminal authentication failures; 429 becomes rate limiting; 5xx generally
becomes transient unavailability. Arbitrary server error bodies are not read into
domain errors. There is no internal retry loop or safety-filter bypass.

## Streaming behavior

The parser consumes bytes incrementally with independent limits for SSE lines,
data events, total response bytes, output characters, and count responses. It
also rejects JSON nesting deeper than 64 levels and disables JSON debug input in
parser diagnostics. It
supports split UTF-8 code points, CRLF/LF/CR lines, comments, a leading UTF-8 BOM,
and multiline `data` fields. A complete final JSON event at EOF is processed;
incomplete JSON and a response that ends without a valid `STOP` are failures.

Only one text candidate with index zero is accepted. Thought text is not exposed
as response text. Prompt blocks, safety finishes, truncation (`MAX_TOKENS`), tool
responses, malformed JSON, invalid numeric usage, and unsupported finish reasons
are failures. `STOP` is held until the HTTP body ends cleanly; later candidate
content is a protocol violation. A usage-only event after `STOP` is accepted.
Unknown usage stays null instead of being inferred from event counts.

Provider events remain provisional until completion. The runtime's existing rule
prevents automatic fallback once any nonempty response text has been exposed.
Cancellation and exceptions from an application collector propagate and close the
scoped HTTP response; they do not become provider failures or retries.

## References

- [Gemini generateContent response and finish semantics](https://aistudio.google.com/api-reference/generate-content)
- [Gemini token counting](https://aistudio.google.com/docs/tokens)
- [Gemini countTokens request fields](https://aistudio.google.com/api-reference/tokens/count-tokens)
- [Gemini structured output schema subset](https://aistudio.google.com/docs/structured-output#json-schema-support)
- [Ktor streaming response scopes](https://ktor.io/docs/client-responses.html)
- [Google credential security guidance](https://aistudio.google.com/docs/api-key#security)

These endpoints intentionally pin the `generateContent` protocol family. Newer
Gemini interaction APIs would be a separate transport implementation with their
own tests rather than an implicit protocol switch.
