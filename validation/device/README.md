# On-device release acceptance

This is the authoritative execution checklist for release review. [checklist.json](checklist.json) contains stable IDs, acceptance criteria, harness coverage and independent device results. All results start as `NOT_RUN`; the executor updates evidence after running each case.

The expected targets are Pixel 8, Pixel 9, a physical iPhone 12, and a separately classified Foundation Models simulator/host-backed configuration. These are planned targets, not verified capability claims. Record actual hardware, OS, ABI/page size and native-provider eligibility before testing. An iOS version alone does not prove Apple Intelligence eligibility.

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

The ordinary CMP Android UI tests are separate:

```sh
./gradlew :sample-cmp-android:connectedDebugAndroidTest
```

Select one authorized test device explicitly and preserve an existing ordinary CMP app installation. Root may instead perform an explicit, ownership-checked adb install/instrument/cleanup. These two checks use fixed scripted output.

## Apple execution

Existing trained MiniLM simulator acceptance:

```sh
python3 apple/scripts/prepare-onnx.py
./gradlew :apple-bindings:syncAppleFramework
validation/embeddings/run-apple.sh
```

The wrapper uses a temporary simulator. A physical iPhone run needs a signed test host and explicit physical destination; that wrapper does not provide them. Native SwiftUI and CMP UI simulator checks use:

```sh
./gradlew :sample-cmp-shared:linkDebugFrameworkIosSimulatorArm64
samples/scripts/test-apple-samples.sh
```

These UI suites deliberately use scripted/unavailable fixtures. For real Foundation Models, select the actual native provider, verify eligibility and record actual model execution. The native app has manual real streaming, but no existing positive-generation/constraint automation harness. A supported host-backed simulator may provide real-model evidence; keep it distinct from physical iOS. The existing LiteRT Swift tests use fake-runtime seams and weight-free configuration/link checks, so they cannot satisfy real downloaded-model generation.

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

- [ ] **IOS-01 — Foundation Models eligibility and real local streaming** (`real_model`; PARTIAL_MANUAL).
  Actual FoundationModelsBackend in on-device mode; verify execution host separately on simulator.

### Structured output

- [ ] **IOS-02 — Foundation Models native constrained generation** (`real_model`; MISSING).
  Real guided generation for supported schema/OS combinations; schema construction tests alone do not qualify.

### Context cancellation

- [ ] **IOS-03 — Foundation Models real token/context and lifecycle bounds** (`real_model`; MISSING).
  Actual native tokenizer where available; otherwise explicitly estimated counts. Kotlin collection cleanup is distinct from native task exit.

### Downloaded text

- [ ] **IOS-04 — Downloaded LiteRT real CPU inference and native grammar** (`real_model`; MISSING).
  Real pinned model through LiteRTNativeBackend; existing fake-runtime/C-configuration tests are supporting evidence only.

### Embeddings

- [ ] **IOS-05 — Pinned iOS ONNX token/vector compatibility** (`real_model`; EXISTING_SIMULATOR_PHYSICAL_ADAPTATION).
  Actual Swift/C ONNX runtime with trained MiniLM assets and independent Double pooling; current wrapper targets a temporary simulator.

### Retrieval

- [ ] **IOS-06 — iOS ONNX real embedding retrieval and lifecycle** (`real_model`; PARTIAL).
  Current trained harness covers authored native-vector ranking; full Kotlin/SQLite retrieval and real lifecycle need additional device harness.

### Remote provider

- [ ] **IOS-07 — Private Cloud Compute eligibility, authorization and actual stream** (`remote_inference`; MISSING).
  Remote PCC is a distinct destination. Requires actual OS eligibility and the assigned managed entitlement.

### Model integrity

- [ ] **CROSS-01 — Installed model integrity and atomic import** (`real_model`; PARTIAL).
  Bounded, app-private model import/verification; Android happy path is already included in model acceptance.

### Model download

- [ ] **CROSS-02 — Actual HTTP model download, interruption and resume** (`operational`; MISSING).
  Application-owned trusted HTTPS model transport; local ZIP import is not evidence of HTTP resumption.

### Model integrity

- [ ] **CROSS-03 — Insufficient app-private storage and failed replacement** (`operational`; MISSING).
  Controlled fixture failure in an isolated test app, never filling or corrupting the user device globally.

### Resources cancellation

- [ ] **CROSS-04 — Shared resident-memory admission and overload** (`real_model`; PARTIAL).
  Declared reservations are admission estimates, not measured OS memory caps.

- [ ] **CROSS-05 — Independent concurrent requests and cancellation reuse** (`real_model`; PARTIAL).
  Per-backend real execution and ownership; simulated protocol tests are supporting evidence.

### Structured output

- [ ] **CROSS-06 — Structured raw-text repair and bounded self-correction** (`real_model`; MISSING).
  Validated-prompt backends only; native grammar success is a separate case.

### Context memory

- [ ] **CROSS-07 — Real rolling context fit, eviction and overflow** (`real_model`; MISSING).
  Per-provider budgets must include framing, output reserve, constraints and retrieved passages.

- [ ] **CROSS-08 — Actual local summarization/compression and restart** (`real_model`; PARTIAL_MANUAL).
  Current SDK exposes explicit local compression; automatic background summarization is not implied.

### Persistence recovery

- [ ] **CROSS-09 — Cold process restart and device-restart persistence** (`real_model`; MISSING).
  Isolated synthetic test data only; Activity recreation does not satisfy this case.

- [ ] **CROSS-10 — Interrupted durable commits, database migration and recovery** (`operational`; MISSING).
  Only the isolated test app/database may be fault-injected.

### Retrieval persistence

- [ ] **CROSS-11 — Persistent incremental index updates and source deletion** (`real_model`; MISSING).
  Actual embeddings and SQLite, including changed/deleted sources rather than unchanged-only reuse.

### Retrieval context

- [ ] **CROSS-12 — Actual RAG prompt assembly at the context limit** (`real_model`; PARTIAL).
  Small local context windows; supplied source citations are not factual certification.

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

- [ ] **CROSS-17 — Sustained inference, release latency, memory and energy** (`real_model`; MISSING).
  Declare workload, release-build flags, acceptable thresholds, sampling interval and duration before execution.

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

- [ ] **UI-03 — Native SwiftUI scripted/unavailable screen checks** (`scripted_ui`; EXISTING_SIMULATOR_PHYSICAL_ADAPTATION).
  Explicit debug-only scripted/unavailable fixtures; default Apple-provider wiring does not turn these into native model tests.

- [ ] **UI-04 — CMP iOS scripted screen and Stop** (`scripted_ui`; EXISTING_SIMULATOR_PHYSICAL_ADAPTATION).
  Actual shared Compose screen, with explicit slow fixture only for reliable Stop testing.

## Evidence and release decisions

For each device/result retain the current command, tested binary hashes, source revision/dirty state, model/runtime/corpus identities, build configuration, actual environment and sanitized report/xcresult paths. Keep serials, secrets and private content out of public receipts. Do not reuse yesterday's receipts as today's execution.

Check cancellation subcases explicitly. Embedding `cancelBeforeTerminalObserved=false` is inconclusive for active cancellation even if the method passes; neither SPI proves kernel entry. LiteRT `completed_before_stop` and `complete_turn_won_race` are valid races but do not prove preview cancellation/discard. Kotlin Flow cleanup does not alone acknowledge native Foundation Models task exit.

The embedding retrieval phase uses an in-memory store. The sample knowledge phase tests SQLite resume after Activity recreation; neither establishes cold-process/reboot recovery. Short debug timing/PSS samples do not establish peak memory, energy or sustained release performance.

A provider-scoped alpha must declare its experimental support envelope and pass the relevant functional/integrity/authorization/cancellation/data-loss gates on compatible physical hardware. Open production-envelope rows remain visible limitations. Ineligible hardware, missing entitlements and missing harnesses do not become successful inference by calling the release an alpha.

Production requires all applicable gates and predeclared workload/quality/performance/resource thresholds on the intended release artifacts across the claimed device/OS/page-size matrix. If required evidence remains blocked, narrow the release support claims or keep the release gate open. Source publication/privacy/license/packaging readiness is a separate review.
