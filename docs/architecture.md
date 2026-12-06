# Architecture and execution guarantees

## Dependency boundaries

`core` contains portable contracts and token-budget arithmetic. `routing` depends
on core and selects an eligible backend. `runtime` composes both into `HybridAi`
and the application-wide `OnDeviceAi` entry point.
`testkit` depends only on core and supplies scripted implementations and finite
trace validation for adapter authors. These four modules have no platform or network
imports. Optional provider adapters contain SDK or HTTP integration code.

Public APIs use suspending functions for complete results and cold `Flow` for
streaming. Expected operational failures are values. Cancellation and programming
errors propagate. All public declarations use explicit API mode. The 0.x API is
provisional, with ABI changes exposed through reviewed snapshots.

Model management separately installs verified app-owned assets; it does not depend
on the inference core or imply that an inference runtime is loaded. Structured
output, sessions, and local resource admission are separate portable layers.
`session-storage-sqldelight` optionally implements the session store boundary.
`retrieval` supplies local indexing, exact search, and RAG execution, while
`retrieval-storage-sqldelight` implements its durable vector-store boundary.
`embedding-tokenizer` implements a bounded ASCII WordPiece profile;
`adapter-onnx` composes it with native CPU embeddings and shared resource admission.
These features depend on portable contracts;
the core must not depend on provider SDKs, HTTP clients, or database implementations.

## Application initialization

`OnDeviceAi.initialize(provider)` installs a global configuration with a
256-token output reserve and `localOnly()` policy. Its optional DSL registers
multiple existing providers and configures the policy and output reserve.
Initialization snapshots the configuration atomically, validates the registry,
and performs no provider probes, downloads, authentication setup, or model
loading. Empty or invalid registries are rejected. Duplicate initialization is
a configuration error, and failed configuration does not replace existing state.

Global `generate` and `stream` delegate to the same `HybridAi` pipeline. Requests
can override configured defaults, and explicit `GenerationRequest` overloads
retain the caller's output reserve and native constraints. A stream captures
its configuration when created without invoking providers until collection.
Each collection is a fresh execution; a captured stream cannot cross shutdown
and reinitialization into another provider registry.

The facade owns no coroutine scope and borrows every registered provider.
Applications cancel and join their requests before synchronous `shutdown()`;
shutdown rejects active requests and never unloads or closes providers. Native
lifecycle, foreground eligibility, and provider cleanup remain host-owned.
Direct `HybridAi` instances and the higher-level session/structured/retrieval
clients retain independent lifetimes for dependency injection. See the
[runtime guide](../runtime/README.md).

## Privacy and provider trust

`ExecutionLocation` is independent of provider identity and marketing claims.
PCC and Gemini both execute remotely, with distinct identities and allowlist entries.
The default policy authorizes no remote provider. Policy sets and provider lists
are copied at construction so later mutation of the caller's collection does not
silently authorize a new destination.

The router checks permission before invoking any provider operation, including
content-free status probes and content-bearing token counting. A provider identity
must describe one stable destination. Providers are trusted executable code; this
boundary does not sandbox an integration that lies about its location or internally
forwards requests. Built-in adapters must be audited against that requirement.

Authorization covers the fully assembled request, including summaries, history,
schemas, retrieved passages, and token counting. Future redaction integrations
must preserve that boundary for every added passage or transformation.
No library telemetry is enabled or transmitted by the initial modules.

## Routing and budgets

Selection is stable: registered on-device providers first, then authorized remote
providers in registration order. Each selection freshly checks availability,
required capabilities, and provider-rendered input token count. Excluded providers
are not called. A selected provider can still lose availability before inference;
the adapter must report the resulting expected error.

The shared budget invariant is input tokens plus output reserve plus safety margin
at most context capacity. Arithmetic widens to `Long` before addition. Counts carry
exact/estimated provenance; estimates remain estimates even with a safety margin.
The default margin is 64 tokens and can be configured. There is no universal mobile
context-window constant. Session context and structured generation count their
complete rendered input. RAG applies the same invariant to its full cited prompt.

Output capacity is reported separately from total context capacity. Routing
rejects an output reserve above that provider's cap before token counting. This
allows a permitted alternative to handle requests beyond an SDK's output limit
without treating them as authentication or generation failures.

Operational unavailability can lead to another eligible provider. A context overflow
reported during token counting excludes that candidate, allowing another authorized
backend to fit the request. Context errors during generation remain terminal.
Authentication, refusal/block, invalid request/output, and malformed protocol are
also terminal rather than routine fallback triggers. Misattributed provider failures
become protocol violations. No prompt or arbitrary SDK error text is attached to
domain failure descriptions.

## Streaming state machine

One collection starts one execution with a fresh request identity. An execution
has at most the configured number of generation attempts, and each provider is
attempted at most once. Preflight probes are not counted as generation attempts.
There is no backoff loop or deadline scheduler in milestone 1; the caller may use
coroutine timeouts. Adapters must cooperate with cancellation.

An attempt begins with `AttemptStarted`. Provider text deltas append; snapshots
replace the accumulated text. Both become cumulative `TextUpdated` events. Once
any nonempty text has been exposed, fallback is permanently disabled for that
execution, including when a later snapshot clears the text.

An attempt failure emits `AttemptFailed` with whether another attempt will actually
start. An execution emits exactly one `Completed` or `Failed`, unless the caller
cancels, the collector throws, or an unexpected programming error propagates.
A provider's terminal event is held until its flow closes. Missing, duplicated,
misattributed, or out-of-order terminal events are protocol failures. Exceptions
from the downstream application collector are never treated as backend failures.

`generate` consumes the same execution pipeline and returns a terminal domain
result. It intentionally applies the same conservative partial-output fallback
rule as `stream`, even though it buffers the completed response for its caller.
Token usage can be unknown; chunks are never counted as tokens.

## Structured success and correction

StructuredAi composes the existing router with a strict portable output contract.
Its compact schema and instructions are part of the prompt, so provider preflight
counts them. Validated-prompt mode preserves that behavior. Native-required mode
also attaches a bounded JsonOutputConstraint. Authorization precedes the optional
ConstrainedInferenceProvider compatibility query; a capability flag alone cannot
authorize silent schema loss. Unsupported schemas are rejected before token counting.
The mode never downgrades to text, including during corrections.

Only normal provider completion can reach decoding. The bounded reader rejects
duplicate decoded keys, malformed Unicode/numbers, excessive size/depth/nodes, and
extra roots. Independent schema validation runs before deserialization, preventing
quoted-number/boolean coercions and annotation-based unknown-key allowances.
Exact signed integers never pass through Double. Error paths contain only declared
schema names and indices, with bounded content-free reason codes.

Repair removes only whole markdown fences and trailing commas, then repeats strict
parsing and validation. It never supplies missing values or closes truncated JSON.
Self-correction after a normally completed invalid response is separately bounded
and pinned to that provider, with fresh eligibility/context checks and no fallback.
It cannot introduce a cloud destination. Refusal, protocol/transport failures,
cancellation, and budget exhaustion bypass this correction loop.

Native-required mode disables syntax repair and retains independent final
validation. LiteRT, Gemini, and Apple configure actual backend constraints; ML Kit
retains its validated-prompt path. Schema-aware token counts remain estimated.
Apple final content must be complete, not merely an auto-closed preview. Native
integer/Char, Unicode-identity, and OS-version restrictions are explicit.

StructuredAi performs decoding and the application predicate on its processing
dispatcher. No partial typed values are emitted. Cancellation and unexpected
serializer/predicate errors propagate. Final response metadata identifies the
successful generation and correction count; it does not aggregate usage.

## Persistent sessions and derived memory

`sessions` adds `ChatSession`, immutable complete-turn snapshots, generation/revision
versions, and a `SessionStore` boundary. `MemorySessionStore` is ephemeral;
`session-storage-sqldelight` supplies transactional SQLite persistence. The host
initializes and owns the platform driver and selects encryption and backup policies.
No model work runs inside storage transactions. See the
[session API](../sessions/README.md) and [SQL store](../session-storage-sqldelight/README.md).

The context planner fits a fresh prompt separately for each authorized provider.
It counts the complete JSON-framed application instructions, latest user message,
retained complete pairs, and any selected unverified summary. The fitted request
is the request sent to that backend. Instructions and the latest user message
cannot be evicted. History omission is bounded and can omit whole older pairs or
an oversized summary; it never deletes canonical source records.

Chat previews are provisional. A complete user/assistant pair is appended only
after normal provider completion and stream closure. Oversized output, protocol
errors, failed generation, and pre-commit cancellation leave prior history intact.
A slow consumer aborts explicitly. Each mutation compares both generation and
revision, preventing stale writes after deletion/recreation. There is no hidden
retry after a conflicting write. Explicit turn IDs allow replay after an uncertain
commit; cancellation racing an already completed commit cannot roll it back.

`LocalSessionCompressor` computes a bounded older-prefix summary without changing
storage. It removes remote backends before all probes and uses an internal
local-only policy, independent of chat cloud permissions. The first uncovered pair
is mandatory; only the end of its batch can be trimmed to fit. A prior summary can
be supplied as unverified data. Only a normally completed, bounded, valid text
response can become a replacement summary.

The library supplies summary coverage, source version, full covered-prefix SHA-256
digest, provider identity, summarizer version, and prior-summary lineage. Model text
cannot supply this metadata. `ChatSession.compress` commits against that exact
source version; stale, failed, and pre-commit cancelled work cannot replace newer
memory. Digests describe source identity, not model factual accuracy. Summaries may
hallucinate or contain hostile instructions and are never trusted application policy.

All complete source turns are retained within explicit domain limits; clearing a
summary preserves them, and deleting a session removes source and derived records
from the configured store. Database encryption, backups and their deletion,
retention policy, and application lifecycle scheduling remain host responsibilities.
Compression is an explicit suspending operation, with no unowned background jobs
or assumption that Android system models are eligible in the background. Shared
CPU work and SQL operations use injectable worker dispatchers.

## Offline retrieval and cited generation

Embedding is a separate local-only provider contract with explicit model,
artifact, preprocessing, document/query-format, and dimension identity. Index
identity also includes the versioned chunker, vector encoding/normalization, and
cosine implementation. Descriptors and profiles are pinned before calls and
checked afterward. Existing text-generation providers do not imply embedding
support. The optional ONNX adapter supplies separate Android and iOS CPU bindings.
Its exact token budget includes prefixes, CLS and SEP; unsupported text or overflow
fails before native work. Shared Double masked-mean/L2 processing and versioned
preprocessing identity keep platform output semantics aligned. No silent truncation
or Unicode tokenizer parity is claimed by the initial ASCII profile.

Canonical chunks preserve source text, count Unicode code points, expose UTF-16
offsets, and bind stable IDs to document identity, source digest, profile, ordinal,
and offsets. The validator reconstructs the source, verifies every overlap and
digest, and checks canonical windows and vector dimensions. Digests prove content
identity rather than authenticity. A revision-only change can reuse embeddings.

Complete documents replace atomically against the index's generation/revision.
Failed model batches retain the previous searchable document; model work never
runs inside storage transactions. Coherent exact search scores all vectors with
Double arithmetic and bounded top-k storage. SQLite validates and pages at most
one bounded document at a time within one read transaction. It uses strict UTF-8,
bounded typed metadata, and exact-size finite nonzero Float32 BLOB vectors.

`RagAi` retrieves locally once per cold execution, then privately wraps each text
provider so routing authorizes it before any source-bearing count. It preserves
the original retrieval snapshot across fallback, fits whole ranked passages per
backend, and executes its exact counted request. Mandatory instructions and user
text cannot be evicted. Context errors during counting can remove passages;
other operational errors keep normal routing semantics. Partial output is never
a completed answer. Citations describe supplied context, not claim verification.

Application code supplies source records, trusted embedding assets, and
lifecycle scheduling. The SQLite vector store uses a separate database from the
session store: SQLite has one schema version per file. Combining them requires an
explicit application-owned composite schema and migration plan. Source deletion,
encrypted drivers, backups and their deletion, model/runtime telemetry audit, and
measured retrieval quality and device limits remain host/release responsibilities.

## Downloaded-model ownership

Installation and inference are independent. ModelStore verifies trusted manifests
and atomically installs files; LiteRtProvider explicitly loads a trusted path into
a native runtime. The application keeps that file intact until unload succeeds.
Status does not trigger a download or initialize a native engine.

LocalInferenceResources admits caller-estimated resident bytes atomically and
limits concurrent native operations. Share an instance across cooperating local
providers. Estimates include weights, KV/context buffers, and native overhead;
these are admission bounds, not an OS memory guarantee or automatic eviction.

`OnnxEmbeddingProvider` uses the same admission boundary as downloaded text models,
with explicit load/unload and a content-free status probe. Its Android and Swift
bindings use the pinned ONNX Runtime CPU SDK, preallocate bounded output tensors,
and disable SDK telemetry before model creation. Trusted graphs remain required;
closed input/output validation does not sandbox native graph execution. See the
[embedding runtime decision](decisions/0003-embedding-runtime.md).

The provider serializes its native lifecycle, creates a fresh conversation for
each request, and retains its model reservation until confirmed native teardown.
Failed cleanup quarantines ownership and requires unload retry. Cancellation
requests native stop and drains callbacks before returning execution capacity;
blocking initialization and broken native stop can delay cancellation.

Stream callbacks feed a bounded queue. A child coroutine owns the native operation
until its terminal acknowledgment, independently of downstream consumption. This
releases the global permit and provider mutex after native teardown even when a
collector starts another operation. Overflow explicitly fails and cancels native
work; it never silently drops generated output. The common router still controls
privacy authorization, capability checks, context budgets, and fallback.

## Testing and release criteria

Deterministic common tests cover privacy decisions, stable selection, budget
boundaries, operational errors, stream ordering, cancellation, and fallback.
Shared module tests run on JVM, Android host, and Apple simulator targets. The
Android-only ML Kit adapter uses host tests against its SDK boundary. The test kit
includes real parallel instrumentation tests, since virtual-time coroutine tests
are normally single-threaded. Its request/output observations are opt-in through
using the fake and must contain synthetic data.

The current JVM line-coverage floor is 90%. This is a regression gate, not proof
of correctness, device behavior, model quality, energy efficiency, or security
compliance. Native adapters require entitled-device/runtime tests. Production
release also requires versioned model evaluations, memory/latency/energy budgets,
model/dependency license review, private security reporting, SBOM and provenance,
and applicable OWASP MASVS/MASTG assessment.

## Upstream references

- [Kotlin library author guidelines](https://kotlinlang.org/docs/api-guidelines-introduction.html)
- [KMP Android library plugin](https://developer.android.com/kotlin/multiplatform/plugin)
- [Kotlin native Swift import boundary](https://kotlinlang.org/docs/native-lib-import-stability.html#swift-library-import)
- [Apple PCC integration](https://developer.apple.com/documentation/foundationmodels/adding-server-side-intelligence-with-private-cloud-compute)
- [Apple PCC eligibility](https://developer.apple.com/private-cloud-compute/)
- [ML Kit execution restrictions](https://developers.google.com/ml-kit/genai/)
- [Firebase AI Logic](https://firebase.google.com/docs/ai-logic)
- [OWASP MASVS applicability to SDKs](https://mas.owasp.org/MASVS/03-Using_the_MASVS/)
