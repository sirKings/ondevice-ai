# Implementation roadmap

This roadmap separates the foundation from the first production release. It is
not a claim that planned providers or features are currently available.

## Milestone 1: contracts and deterministic execution

- Portable provider, availability, capability, error, and budget contracts.
- Privacy-safe local-first selection and explicit remote allowlists.
- Cold streams, explicit attempts, bounded fallback, and cancellation.
- Shared tests, scripted providers, native build targets, lint, coverage, and ABI checks.

## Milestone 2: real backend and model lifecycle integrations

Implemented stages include the Apple on-device/PCC Swift bridge, the Android ML Kit
adapter, Gemini proxy transport, independent context/output limits, and verified
resumable model-file installation, shared local resource admission, and downloaded
LiteRT-LM CPU bindings. These have deterministic contract tests; native
model generation and cloud credentials/entitlements still require live validation.
Device/model compatibility and measured performance remain open work in this milestone.

Both OS-provided and app-managed downloaded models are required from the first
usable backend milestone. The initial provisional runtime is pinned LiteRT-LM
0.20.0, with official Android packaging and direct iOS C bindings; see the
[runtime decision](decisions/0001-downloaded-runtime.md). Validate packaging,
model compatibility, load/unload, cancellation, grammar support, embeddings,
peak memory, and sustained inference before claiming production support.

Required first-production-release adapters:

- Apple on-device Foundation Models through a Swift companion bridge.
- Apple Private Cloud Compute through official Swift APIs on eligible systems.
- Android system-model APIs with lifecycle, availability, and quota handling.
- One downloaded-model runtime on both Android and iOS.
- Gemini cloud on Android and iOS through authenticated application-owned transport;
  an optional Firebase AI Logic bridge can provide managed mobile access.

PCC is a distinct remote destination, currently requiring iOS 27+, eligible
hardware/regions, developer eligibility, and the managed entitlement. It is not
an Android provider or a fallback for unsupported Apple hardware. Gemini permission
must be independent. Keep production cloud keys out of mobile artifacts.

Model management needs trusted manifests, resumable downloads, hash verification,
atomic installation, disk-space checks, model-license metadata, and safe removal.
OS-managed assets remain under OS ownership. Shared admission now enforces estimated
residency and concurrent-operation limits for downloaded text and embedding
providers. Extend integration to other local workloads and validate measured memory
limits on devices.

## Milestone 3: typed structured output

Implemented shared stages include bounded descriptor-derived schemas, strict
duplicate-aware JSON parsing, independent validation, conservative syntax repair,
and a typed generation facade with provider-pinned corrections. Native-required
mode now negotiates a bounded closed schema profile and configures LiteRT, Gemini,
and Apple native decoding. ML Kit retains its validated-prompt path. Wide integer,
Char, OS-version, and Apple Unicode restrictions are explicit; real-model/device
acceptance remains open. See the [profile decision](decisions/0002-structured-output-profile.md)
for fidelity and completeness requirements.

Derive a documented schema subset from `kotlinx.serialization`, translate it to
native constraints where supported, validate final results, and allow bounded
syntax repair/correction. Native availability is backend-specific. Unsupported
schema constructs must be explicit. Partial output never becomes typed success;
missing semantic values are never silently invented.

## Milestone 4: persistent sessions and compression

Implemented stages include versioned immutable session snapshots, complete-pair
chat commits, explicit-ID replay, bounded per-provider context fitting, an
ephemeral reference store, and transactional SQLDelight persistence. The durable
store retains normalized source turns and derived summaries, checks generation
and revision atomically, and validates coherent bounded reads. See
[sessions](../sessions/README.md) and [SQLite storage](../session-storage-sqldelight/README.md).

Explicit local compression now processes bounded older-turn prefixes, retains all
source messages, records library-owned digest/coverage/lineage, and commits only
against the exact source version. It never probes or counts through cloud
providers. Summaries remain unverified model output. Clearing summaries and
deleting sessions are explicit; automatic retention and background scheduling are
not provided.

Deterministic session and real SQLite tests cover the implemented contracts.
Application device tests for foreground/background eligibility, cancellation and
recovery around durable commits, database/backup encryption, and measured
latency/memory/energy remain production acceptance work. The host schedules model
work and owns platform drivers and backups; Android system inference cannot be
assumed eligible in the background.

## Milestone 5: offline RAG

Implemented shared stages accept application-owned text, preserve Unicode source
offsets in deterministic overlapping chunks, and use a local-only embedding
provider contract with distinct document/query purposes. Incremental per-document
indexing reuses unchanged vectors and atomically replaces changed content.
Memory and SQLDelight stores provide coherent exact cosine search, versioned
identity, compare-and-set mutations, and deletion. Repeated source submissions
allow host-managed indexing jobs to resume from committed documents.

`RagAi` retrieves a coherent snapshot, authorizes text providers before counting
its passages, and assembles a separately budgeted prompt per backend. Source
citations identify supplied passages; they do not establish generated factual
accuracy. See [retrieval](../retrieval/README.md).

The optional ONNX CPU adapter now supplies Android and iOS bindings, exact bounded
ASCII WordPiece preprocessing, explicit task prefixes, shared masked-mean/L2
pooling, and shared model/execution admission. Native tests execute authored
weight-free graphs on the Android host and iOS simulator. See the
[runtime decision](decisions/0003-embedding-runtime.md). It rejects overflow
without truncation and rejects unsupported source characters.

Trusted licensed embedding assets, trained-model preprocessing parity, Unicode
profiles, and measured model/device retrieval quality remain release requirements.
The opt-in [MiniLM compatibility harness](../validation/embeddings/README.md)
now pins a licensed FP32 export, independent Rust-tokenizer/Python-ORT vectors,
and synthetic retrieval targets. Model-bearing acceptance is separate from
normal deterministic tests and does not download weights in default CI.
An initial [Pixel 8 physical run](../validation/embeddings/results/pixel-8-android17-2026-12-06.md)
now verifies tokens/vectors, retrieval, reload/unload and cancellation/drain on
Android 17, with debug timing/process-memory observations. Sustained/energy tests,
broader hardware, 16 KiB-page execution and iOS hardware remain unvalidated.
No embedding model or native runtime is bundled by the shared retrieval engine.
Validate the declared corpus
envelope, Android SQLite driver behavior, lifecycle/cancellation, latency, peak
memory, energy, and reindex/recovery on target devices before production claims.

## Next feature experiment: image + text conversation

The opt-in [Android vision experiment](../validation/multimodal/README.md) tests
one photo, an initial question and two follow-ups through a retained LiteRT-LM
conversation. It calls the pinned native SDK directly and does not change the
published text contracts. A pinned LLaVA CPU run on Pixel 9 completed image input
and two streamed follow-ups, with a recorded incorrect shape answer. Broader
model quality, lifecycle and device acceptance remain open. The experiment will
inform typed content parts, image-aware capabilities and budgets, attachment
ownership and durable conversation replay across the shared SDK.

## Production gate

All four product features and both local-model categories must pass their contract
and device tests. Publish compatibility and capability matrices, migration policy,
model evaluation results, and measured latency/memory/energy limits. Configure
private vulnerability reporting, dependency/model license inventory, SBOM, signed
artifacts and release provenance. No certification or universal model-quality
guarantee is implied by adopting security guidance or achieving unit coverage.
