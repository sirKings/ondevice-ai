# On-device release acceptance

This is the authoritative execution checklist for release review. [checklist.json](checklist.json) contains stable IDs, acceptance criteria, harness coverage and independent device results. Each device has its own state and evidence; the executor updates it after running each case. The [7 December 2026 execution report](results/2026-12-07/README.md) records the current outcomes and open blockers.

The target set covers Pixel 8, Pixel 9 Pro XL, a physical iPhone 12, and a separately classified Foundation Models simulator/host-backed configuration. Record detected hardware, OS, ABI/page size and native-provider eligibility with each execution. An iOS version alone does not prove Apple Intelligence eligibility.

## Result states

- `PASS`: every applicable criterion has matching evidence at the stated tier.
- `FAIL`: a required assertion or declared threshold failed with prerequisites available.
- `BLOCKED`: hardware, signing, entitlement, assets, conditions, thresholds or a harness prevent the required execution.
- `NOT_RUN`: no current execution/evidence is recorded.
- `NOT_APPLICABLE`: outside the declared platform/provider scope, with an explicit reason.
- `OBSERVED_UNAVAILABLE`: the actual readiness API reported unavailable/not ready; successful inference is not established.

Scripted UI checks, authored native tensor fixtures, host-JVM execution, simulator model inference and physical-device trained-model inference are separate evidence tiers. A test can execute on a phone without using a model. Never turn `observed_unavailable` into successful system-model generation.

## Run the existing Android suites

Use one explicit authorized selector and give each runner exclusive ownership of its isolated package IDs. Preserve pre-existing test installations/data. Prepare assets explicitly, then build fresh APKs for changed sources:

```sh
python3 validation/embeddings/prepare.py
python3 samples/android/prepare_demo_pack.py
python3 validation/embeddings/run_android.py \
  --serial DEVICE_SERIAL --output NEW_EMBEDDING_RESULT_DIRECTORY
python3 samples/android/sample_device.py --serial DEVICE_SERIAL test \
  --with-models --model-pack samples/android/build/demo-models-v1.zip \
  --output NEW_SAMPLE_RESULT_DIRECTORY
```

The embedding runner executes four actual MiniLM phases. The sample runner executes six scripted UI checks plus four model phases; its system phase can legitimately be unavailable. Both verify pinned assets/APKs, collect per-phase JSON and remove only the test packages they installed. The sample window needs an unlocked foreground-capable device and does not unlock it or change device settings.

### Optional Android integrity, ownership and process recovery

The sample runner also accepts `--suite integrity`, `--suite concurrency`,
`--suite recovery`, and `--suite reliability`. Each requires `--with-models` and
the prepared pinned pack. Nonstandard suites select their own methods; the
default six UI checks or ten UI/model checks remain unchanged. Run all four
additional methods with:

```sh
python3 samples/android/sample_device.py --serial DEVICE_SERIAL test \
  --suite reliability --with-models \
  --model-pack samples/android/build/demo-models-v1.zip \
  --output NEW_RELIABILITY_RESULT_DIRECTORY
```

`integrity` selects one method with eight faults: corrupt directory, truncated
archive, extra entry, traversal entry, asset digest mismatch, cancelled copy,
archive partial-write failure and extracted-asset partial-write failure. It
requires unchanged hashes for all five installed assets, removal of staging
files, real generation after every rejection, and zero retained reservations.
The write failures are injected inside private test files, with
`actualDiskFullTested=false`; this does not exhaust actual device storage.
After each write failure clears, a valid pack must import through the same
installer. The test verifies all five assets and zero staging entries before
real generation, measures the complete private inventory including runtime
auxiliary files, and confirms removal of its private workspace.

`concurrency` selects one real LiteRT/ONNX ownership method. Its resource cases
cover idempotent loads, budget rejection before native load, queued cancellation,
active cancellation after real output and native terminal acknowledgement,
independent surviving requests, reuse, serialized native execution and release.
Resident reservations are admission estimates, not measured OS memory limits or
an actual out-of-memory event.

`recovery` selects the seed and resume methods independently. Seed persists a
complete real chat, authored notes and an actual SQLite vector index, then
proves that cancellation of a real preview leaves canonical history unchanged.
The runner validates its receipt before force-stopping only the isolated host
it owns, retaining APKs and data for the second invocation. Resume requires a
different PID and process nonce hash, and the same fresh attempt hash and seed
identity in both receipts. It checks complete history, atomic note-file content,
session/index versions and canonical SQL/vector digests, searches without
reindexing, and completes another real generation. SQLite content is hashed
through read-only queries so WAL placement cannot masquerade as a data change.
This covers process restart; it does not reboot the device or interrupt an
in-progress durable commit. The test configures the real sample runtime with
dedicated model, Android SQLite and atomic note stores. Its activity fixture
only owns the visible window. UI/controller lifecycle remains a separate gate.

`reliability` runs all four additional methods and collects `integrity.json`,
`concurrency.json`, `recovery-seed.json` and `recovery-resume.json`. These are
Android harnesses with synthetic automation data; they do not touch the personal
demo app or establish iOS coverage. Commands and implementation links are in the
[Android sample test guide](../../samples/android/README.md#optional-reliability-suites).
Harness availability alone is not a passing physical result; the JSON checklist
and dated execution report remain authoritative.

### Optional Android larger-model acceptance

The [larger-model guide](../text-models/README.md) pins and prepares
Qwen2.5-1.5B-Instruct INT8 separately from the small demo pack. Its explicit-device
runner transfers the 1.60 GB model outside the APK and verifies its size and
SHA-256 again on the device. One selected method checks real CPU streaming,
native typed JSON, active cancellation acknowledgement, reuse, reload and
reservation cleanup. This is a short debug functional experiment; it cannot
close the sustained release performance, memory or energy gate `CROSS-17`.

### Optional Android Qwen workflows

Prepare the Qwen files as above and the baseline sample pack explicitly, then
run the four workflow methods with the pinned MiniLM graph and vocabulary:

```sh
python3 samples/android/prepare_demo_pack.py
python3 samples/android/larger_model_device.py \
  --serial DEVICE_SERIAL --suite workflows \
  --model-dir validation/text-models/build/assets/qwen2.5-1.5b-int8 \
  --embedding-dir samples/android/build/assets/search \
  --output NEW_QWEN_WORKFLOW_RESULT_DIRECTORY
```

This collects structured-output, session, incremental-index and RAG phase
receipts and requires exactly four passing methods. The
[final physical workflow run](results/2026-12-07/qwen-workflows/README.md)
passed all four on Pixel 9 Pro XL in `run03`. It establishes scoped rolling-context,
explicit local compression and incremental SQLite index results for `CROSS-07`,
`CROSS-08` and `CROSS-11`. Summary/index reopening occurs in the same process.
The structured case observed no natural malformed output; bounded correction
uses a labelled injected validator. Actual malformed-output repair/refusal and
multi-turn RAG remain gaps, leaving `CROSS-06` and `CROSS-12` blocked.

### Optional Android sustained CPU benchmark

The [benchmark guide](../performance/README.md) and
[fixed provisional profile](../performance/qwen-cpu-5min.json) define a separate
nondebuggable target, a five-minute measured workload, one excluded warmup,
predeclared thresholds and content-free evidence:

```sh
python3 samples/android/qwen_benchmark.py \
  --serial DEVICE_SERIAL \
  --model-dir validation/text-models/build/assets/qwen2.5-1.5b-int8 \
  --output NEW_QWEN_BENCHMARK_RESULT_DIRECTORY
```

The [physical Pixel 9 Pro XL result](results/2026-12-07/qwen-benchmark/README.md)
records 81 requests across 303,243 ms. First-visible p95 was 1,066 ms, completion
p95 5,588 ms, process-lifetime `VmHWM` 2,190,016,512 bytes and maximum observed
thermal status 1. This target is derived from `release` and uses a local debug
signing key; the debuggable test transport is separate. PSS observations are
sampled process snapshots; `VmHWM` is a whole-process lifetime high-water value,
not model-attributed memory. Output-token usage is unknown. Battery/energy,
embedding/RAG workloads, UI timing and the intended device matrix remain
unqualified, so the broader production gate `CROSS-17` remains blocked.

The ordinary CMP Android UI tests are separate:

```sh
./gradlew :sample-cmp-android:connectedDebugAndroidTest
```

Select one authorized test device explicitly and preserve an existing ordinary CMP app installation. Use ownership-checked adb installation, instrumentation and cleanup when preserving that installation. These two checks use fixed scripted output.

## Apple execution

### Frameworks and cached model resources

Prepare the pinned native SDKs and aggregate Kotlin framework, then stage the
already cached model inputs:

```sh
python3 apple/scripts/prepare-onnx.py
./gradlew :apple-bindings:syncAppleFramework
python3 validation/device/prepare_apple_assets.py
```

The final command reverifies and copies 15 cached text/embedding assets and
metadata files into the ignored shared test resource directory. It performs no
downloads or manual asset merge. If the model caches are absent, use the explicit
acquisition commands in the [real Apple acceptance guide](swift/README.md#prepare-existing-verified-assets).

### Real model acceptance

The [real acceptance sources](swift/README.md) contain six Foundation Models
backend cases for actual availability, token counting, streaming, guided JSON,
cancellation/reuse and context overflow. Two additional public global-API cases
exercise real streaming and cancellation/ownership through `OnDeviceAi`.
Their recorded passes establish simulator evidence only. Strict Kotlin structured
validation, unsupported-schema cases and physical eligible-iPhone acceptance
remain separate gaps.

The [signed physical iOS host](ios/README.md) runs these same sources inside a
normal application. Its independently selectable classes include:

- `LiteRTDeviceAcceptanceTests`: four actual-weight CPU cases covering model
  load/count/generation, native grammar, cancellation/reuse and unload/reload.
- `TrainedEmbeddingAcceptanceTests`: two existing trained MiniLM cases covering
  real ONNX tensors, Kotlin token IDs, padding/vector parity and fixed ranking.
- `FoundationUnavailableDeviceAcceptanceTests`: three actual unsupported-device
  and missing-PCC-entitlement rejection cases, including hardware such as iPhone
  12. These establish rejection behavior, not successful Apple Intelligence or
  PCC inference.

Use the hosted project's explicit physical destination and an existing signing
team/profile as documented in its guide. The bare SwiftPM package test product
is an unsigned, hostless runner; a `DEVELOPMENT_TEAM` override does not supply the
signed application host needed for a physical iPhone run. Confirm native framework
embedding/signing before counting physical execution.

For a supported host-backed simulator, the real-model runner provides explicit
class selections:

```sh
validation/device/run_simulator.sh foundation
validation/device/run_simulator.sh foundation-global
validation/device/run_simulator.sh foundation-cancellation
validation/device/run_simulator.sh litert
```

`foundation` selects all six backend cases; `foundation-global` selects the two
public API cases; `foundation-cancellation` selects the
single cancellation/reuse case; `litert` selects the four real-weight cases.
Positive Foundation cases use a bounded cold-`NOT_READY` status prerequisite,
without retrying generation or changing providers. An unavailable positive model
case fails and is recorded as a blocker. See the
[readiness and simulator semantics](swift/README.md#simulator-execution).

`validation/embeddings/run-apple.sh` remains a separate trained-ONNX simulator
wrapper. Both simulator runners create and remove their own simulator. Real
host-backed inference remains simulator evidence and cannot establish physical
iPhone memory, thermal, battery or performance behavior.

### Sample application UI

The current iPhone 12 execution includes the native SwiftUI sample's eight unit
tests and four UI tests, plus the CMP iOS sample's two UI tests. Their results
belong to the UI tier: the screens deliberately select scripted/unavailable
fixtures. They do not become real model tests because they ran on hardware.

Use the [native SwiftUI project](../../samples/ios/README.md) and
[CMP iOS project](../../samples/cmp/README.md#ios) with a signed physical
destination to repeat those application checks. Their simulator-only wrapper is:

```sh
./gradlew :sample-cmp-shared:linkDebugFrameworkIosSimulatorArm64
samples/scripts/test-apple-samples.sh
```

The older Swift companion fixture tests remain useful supporting evidence; their
fake runtimes and weight-free configuration/link checks cannot replace the real
model cases above.

## Checklist

Boxes below are an inventory, not live pass indicators. The JSON per-device state is authoritative. `EXISTING` means an executable harness exists; `PARTIAL` or `MISSING` means additional actual-device coverage remains necessary. Follow each JSON item's criteria before marking it passed.

### Embeddings

- [ ] **AND-01 — Pinned MiniLM token and vector parity** (`real_model`; EXISTING).
  Pinned FP32 all-MiniLM-L6-v2 / ONNX Runtime CPU / ASCII profile; no general model-quality claim.

### Retrieval

- [ ] **AND-02 — Real MiniLM indexing and semantic ranking** (`real_model`; EXISTING).
  Four authored documents and four queries using MemoryVectorStore; SQLite persistence is AND-07.

### Resources cancellation

- [ ] **AND-03 — Native embedding lifecycle and cancellation ordering** (`real_model`; EXISTING).
  Load/reload/unload, admission-queued cancellation and native terminal acknowledgement. Kernel entry is not exposed.

### Performance environment

- [ ] **AND-04 — Embedding timing and process-memory observations** (`real_model`; EXISTING).
  Debug observations under current device settings; no release performance, energy or peak-memory guarantee.

### Downloaded text

- [ ] **AND-05 — Real downloaded LiteRT chat, persistence and Stop** (`real_model`; EXISTING).
  Pinned SmolLM2-135M-Instruct LiteRT-LM CPU profile through the sample controller and public SDK.

### Structured output

- [ ] **AND-06 — Native-required constrained StudyCard generation** (`real_model`; EXISTING).
  Actual LiteRT grammar plus strict Kotlin typed validation; factual correctness is not assessed.

### Retrieval persistence

- [ ] **AND-07 — SQLite retrieval resume and real local RAG** (`real_model`; EXISTING).
  Actual MiniLM embeddings, SQLite index and LiteRT text generation; Activity recreation only.

### System text

- [ ] **AND-08 — System-model readiness and successful inference** (`real_model`; EXISTING).
  Actual foreground ML Kit readiness and generation when available. No model download is implicitly authorized by this row.

- [ ] **IOS-01 — Foundation Models eligibility and real local streaming** (`real_model`; EXISTING).
  Real backend cases exist; public global-API positive coverage is being added. Record eligible physical versus host-backed simulator execution separately.

### Structured output

- [ ] **IOS-02 — Foundation Models native constrained generation** (`real_model`; PARTIAL).
  Real guided boolean-object generation is covered by the backend harness. Strict Kotlin validation and unsupported optional/nullable/numeric/schema coverage remain open.

### Context cancellation

- [ ] **IOS-03 — Foundation Models real token/context and lifecycle bounds** (`real_model`; EXISTING).
  Native token/context and callback-cancellation/reuse cases exist. Additional UI/global-API ownership coverage is pending; Kotlin collection cleanup does not acknowledge native task exit.

### Downloaded text

- [ ] **IOS-04 — Downloaded LiteRT real CPU inference and native grammar** (`real_model`; EXISTING).
  Four actual-weight CPU cases run through the signed host, including real generation, native grammar, cancellation/reuse and model release.

### Embeddings

- [ ] **IOS-05 — Pinned iOS ONNX token/vector compatibility** (`real_model`; EXISTING_PHYSICAL).
  The signed host includes the trained Swift/C MiniLM tests with Kotlin token IDs, raw native tensors, independent Double pooling and padded-vector comparisons.

### Retrieval

- [ ] **IOS-06 — iOS ONNX real embedding retrieval and lifecycle** (`real_model`; PARTIAL).
  Current trained harness covers authored native-vector ranking; full Kotlin/SQLite retrieval and real lifecycle need additional device harness.

### Remote provider

- [ ] **IOS-07 — Private Cloud Compute eligibility, authorization and actual stream** (`remote_inference`; MISSING).
  Missing-entitlement rejection has a real negative case. Successful remote PCC streaming still requires eligible OS/hardware, an assigned managed entitlement and a positive harness.

### Model integrity

- [ ] **CROSS-01 — Installed model integrity and atomic import** (`real_model`; PARTIAL).
  Android integrity harness includes eight rejected imports with unchanged pinned hashes, staging cleanup and subsequent real generation. Other platform coverage remains separate.

### Model download

- [ ] **CROSS-02 — Actual HTTP model download, interruption and resume** (`operational`; MISSING).
  Application-owned trusted HTTPS model transport; local ZIP import is not evidence of HTTP resumption.

### Model integrity

- [ ] **CROSS-03 — Insufficient app-private storage and failed replacement** (`operational`; PARTIAL).
  Android injects two private partial-write failures and checks preservation. Actual disk exhaustion is not tested; no global device storage is filled.

### Resources cancellation

- [ ] **CROSS-04 — Shared resident-memory admission and overload** (`real_model`; PARTIAL).
  Android real-provider ownership harness checks idempotent reservations and overload rejection before native loading. Reservations are estimates, not OS memory caps or actual OOM testing.

- [ ] **CROSS-05 — Independent concurrent requests and cancellation reuse** (`real_model`; PARTIAL).
  Android real LiteRT/ONNX harness checks queued and active cancellation, native acknowledgement, surviving owners and reuse with serialized native execution. iOS remains separate.

### Structured output

- [ ] **CROSS-06 — Structured raw-text repair and bounded self-correction** (`real_model`; PARTIAL).
  Real validated-prompt output and injected bounded-correction exhaustion exist on Android; naturally malformed-output repair and refusal remain unproved.

### Context memory

- [ ] **CROSS-07 — Real rolling context fit, eviction and overflow** (`real_model`; EXISTING).
  The Android Qwen workflow crosses its estimated framed budget, retains a recent suffix and rejects mandatory overflow before native generation; other providers/platforms remain separate.

- [ ] **CROSS-08 — Actual local summarization/compression and restart** (`real_model`; EXISTING).
  Actual Android local compression, cancellation/stale-commit rejection and same-process SQLite reopening are covered. Automatic background summarization and factual summary quality are unassessed.

### Persistence recovery

- [ ] **CROSS-09 — Cold process restart and device-restart persistence** (`real_model`; PARTIAL).
  Android has paired real-model process seed/resume methods with fresh receipt binding and unchanged history, notes and SQLite vectors. Device reboot and iOS recovery remain open.

- [ ] **CROSS-10 — Interrupted durable commits, database migration and recovery** (`operational`; MISSING).
  Only the isolated test app/database may be fault-injected.

### Retrieval persistence

- [ ] **CROSS-11 — Persistent incremental index updates and source deletion** (`real_model`; EXISTING).
  Android uses actual MiniLM embeddings and SQLite to check replacement, untouched vectors, cancellation before commit and deletion after reopening. Interrupted durable commits and Apple coverage remain separate.

### Retrieval context

- [ ] **CROSS-12 — Actual RAG prompt assembly at the context limit** (`real_model`; PARTIAL).
  The Android Qwen workflow drops ranked passages to fit a counted single-turn prompt and rejects mandatory overflow. Multi-turn RAG and answer accuracy remain unassessed.

### Routing privacy

- [ ] **CROSS-13 — Local-only privacy authorization before remote probes** (`operational`; MISSING).
  Actual device application routing plus observable transport boundaries; default local inference cannot authorize remote counting.

- [ ] **CROSS-14 — Authorized local-to-cloud fallback with actual providers** (`remote_inference`; MISSING).
  Optional provider-specific cloud gate; requires an owner-authorized configured project/proxy and synthetic inputs.

### Remote provider

- [ ] **CROSS-15 — Real Gemini streaming, App Check/auth and cancellation** (`remote_inference`; PARTIAL_MANUAL).
  Cloud inference performed from a device; App Check token exchange alone is not model inference.

### Lifecycle

- [ ] **CROSS-16 — Real-model foreground loss, rotation and return** (`real_model`; PARTIAL).
  Real providers and native handles; scripted screen lifecycle remains UI-tier evidence.

### Performance environment

- [ ] **CROSS-17 — Sustained inference, release latency, memory and energy** (`real_model`; PARTIAL).
  A fixed five-minute nondebuggable Qwen CPU profile passed on Pixel 9. Representative embedding/RAG, battery/energy, memory attribution and device-matrix qualification remain open.

- [ ] **CROSS-18 — Actual memory pressure and graceful workload recovery** (`real_model`; MISSING).
  Use supported scoped test mechanisms; do not destabilize unrelated user applications.

- [ ] **CROSS-19 — Battery/thermal degraded-state routing and policy** (`operational`; MISSING).
  Observe actual supported signals and declared host policy; low battery/thermal signal integration is not presumed implemented.

### Offline privacy

- [ ] **CROSS-20 — Offline local operation and controlled network loss** (`real_model`; PARTIAL).
  APK permission isolation and explicit transport capture are separate evidence from changing phone connectivity.

### Device compatibility

- [ ] **CROSS-21 — Declared hardware, OS, page-size and release-build matrix** (`operational`; MISSING).
  Physical matrix coverage; a simulator/emulator is a separate evidence tier.

### Sample ui

- [ ] **UI-01 — Android lab scripted UI and foreground ownership** (`scripted_ui`; EXISTING).
  Six scripted checks execute on hardware but are not model inference.

- [ ] **UI-02 — CMP Android scripted screen and recreation** (`scripted_ui`; EXISTING).
  Shared Kotlin UI/controller with explicit fixed output; ordinary CMP app identity is separate from the Android lab.

- [ ] **UI-03 — Native SwiftUI scripted/unavailable screen checks** (`scripted_ui`; EXISTING_PHYSICAL).
  Eight unit and four UI tests ran on iPhone 12 using explicit debug-only fixtures. Default Apple-provider wiring does not turn those fixtures into native model tests.

- [ ] **UI-04 — CMP iOS scripted screen and Stop** (`scripted_ui`; EXISTING_PHYSICAL).
  Both shared Compose UI cases ran on iPhone 12, using the explicit slow fixture for reliable Stop testing.

## Evidence and release decisions

For each device/result retain the current command, tested binary hashes, source revision/dirty state, model/runtime/corpus identities, build configuration, actual environment and sanitized report/xcresult paths. Keep serials, secrets and private content out of public receipts. Do not reuse yesterday's receipts as today's execution.

Check cancellation subcases explicitly. Embedding `cancelBeforeTerminalObserved=false` is inconclusive for active cancellation even if the method passes; neither SPI proves kernel entry. LiteRT `completed_before_stop` and `complete_turn_won_race` are valid races but do not prove preview cancellation/discard. Kotlin Flow cleanup does not alone acknowledge native Foundation Models task exit.

The embedding retrieval phase uses an in-memory store. The standard sample knowledge phase tests SQLite resume after Activity recreation. The separate Android recovery suite requires a new process and matching persisted-state evidence; no current harness establishes device-reboot recovery. Short debug timing/PSS samples do not establish peak memory, energy or sustained release performance.

A provider-scoped alpha must declare its experimental support envelope and pass the relevant functional/integrity/authorization/cancellation/data-loss gates on compatible physical hardware. Open production-envelope rows remain visible limitations. Ineligible hardware, missing entitlements and missing harnesses do not become successful inference by calling the release an alpha.

Production requires all applicable gates and predeclared workload/quality/performance/resource thresholds on the intended release artifacts across the claimed device/OS/page-size matrix. If required evidence remains blocked, narrow the release support claims or keep the release gate open.
