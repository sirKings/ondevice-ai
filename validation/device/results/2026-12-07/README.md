# Physical-device acceptance — 7 December 2026

The executable suites available for this run passed on Pixel 8, Pixel 9 Pro XL
and iPhone 12, with real Foundation Models tested separately on a host-backed
simulator. The [40-item checklist](../../checklist.json) has been audited across
all four targets. **Production release acceptance remains open.** Missing
harnesses and conditions have explicit blockers; they are not counted as passes.

## Recorded execution

- **Pixel 8, Android 17 / API 37, ARM64, 4 KiB pages:** four real MiniLM phases,
  six Android lab UI checks, three downloaded-model phases and two CMP UI checks
  passed. The actual ML Kit system model reported unavailable; no generation or
  download was attempted for that provider. See [embeddings](pixel-8-embeddings.json),
  [lab sample](pixel-8-sample.json) and [CMP UI](pixel-8-cmp-ui.json).
- **Pixel 9 Pro XL, Android 17 / API 37, ARM64, 4 KiB pages:** four MiniLM phases,
  all ten lab checks and two CMP UI checks passed. The lab's system phase
  completed actual ML Kit/Nano generation. See [embeddings](pixel-9-embeddings.json),
  [lab sample](pixel-9-sample.json) and [CMP UI](pixel-9-cmp-ui.json).
- **iPhone 12, iOS 26.6.2:** four real LiteRT cases and two trained MiniLM cases
  passed. Two actual unsupported-Foundation-Models checks and the SDK's missing
  PCC entitlement guard also passed; these three checks establish rejection,
  not successful Apple Intelligence or PCC inference. The native SwiftUI
  example passed eight unit and four UI tests; the CMP example passed two UI
  tests. Every host, test bundle and embedded framework used **LENCE LTD**
  signing. See [native models](iphone-12-native-models.json),
  [SwiftUI](iphone-12-native-sample-ui.json) and [CMP](iphone-12-cmp-sample-ui.json).
- **iPhone 17 / iOS 27.0 simulator, macOS 26.6.2 host:** six real Foundation
  Models backend cases and two real public `OnDeviceAi` cases passed. These
  cover native counting, streaming, guided JSON, overflow rejection, visible
  cancellation, collection drain and subsequent inference. See
  [native backend](foundation-simulator-native.json) and
  [global API](foundation-simulator-global.json). This does not establish
  positive Apple Intelligence acceptance on an eligible physical iPhone.

At the end of this initial batch, the checklist had **25 PASS, 2 OBSERVED_UNAVAILABLE, 90 BLOCKED and
43 NOT_APPLICABLE** item/device slots. There are no unclassified slots. These
160 slots are scenario/device combinations, not an aggregate test-method count.
The two simulator-only passes remain explicitly separated from physical results.
The [later reliability stage](reliability/README.md) records additional Android
integrity, import-retry, resource-ownership and process-recovery evidence; use
the live checklist for its updated counts.

The subsequent [Qwen2.5-1.5B experiment](larger-model/README.md) passed one
physical Pixel 9 method with real streaming, Kotlin-validated native JSON,
active cancellation, reuse and reload. It adds a larger downloaded-model
functional result; sustained release performance, memory and energy gates
remain open.

The later [real-Qwen workflow stage](qwen-workflows/README.md) passed all four
methods on Pixel 9, adding scoped rolling-context, local-summary and incremental
SQLite indexing acceptance. The live totals are now **37 PASS,
2 OBSERVED_UNAVAILABLE, 78 BLOCKED and 43 NOT_APPLICABLE**. Natural malformed
output/refusal and multi-turn RAG remain incomplete.

The [five-minute CPU benchmark](qwen-benchmark/README.md) also passed its
predeclared experimental limits using a nondebuggable release-derived target:
81 measured requests over 303.243 seconds, first-visible p95 1.066 seconds and
completion p95 5.588 seconds. Mean latency increased about 96% from the first
twenty to the last twenty requests. These results leave **CROSS-17 BLOCKED**:
qualified energy, UI frames, sustained embeddings/RAG and other device classes
remain unassessed. Pixel 8 was untouched during both later stages.

Additional regression verification passed: **52 Apple companion tests** and
**120 offline Python tooling tests**, including eight new cached-asset tests.
CI now runs the asset-tool tests and compiles the hosted Apple acceptance sources
without model weights or device execution. An isolated local copy containing
only four metadata files also passed that host's simulator build-for-testing.
See the [tooling and compile receipt](tooling-and-compile.json). The remote CI
workflow itself has not been run from this local checkout.

## Failures found and retained

Pixel 9 initially passed its four model phases while its six scripted UI checks
failed with no Compose roots. After that run the device was observed dozing with
the keyguard showing. The runner now checks lock and interactive power state
again immediately before instrumentation, after potentially lengthy installs.
The [earlier failure](pixel-9-sample-noninteractive-failure.json) is retained;
the awake-device rerun passed all ten checks. No inference or UI assertion was
weakened to obtain that result.

The first real Foundation Models simulator run passed five cases but failed
during the cancellation case's initial status probe, before generation or
cancellation. A diagnostic reproduction observed `PROTOCOL_VIOLATION`, then
native `model_not_ready` with initialized capacity on a later read. The SDK
now preserves unavailable status without reading uninitialized context metadata;
nonpositive metadata on an otherwise available model reports `NOT_READY`.
Four regression methods cover these transitions and capacity bounds. Positive
acceptance waits up to 30 seconds for actual `NOT_READY` readiness, with no
inference retries. Both [original failure](foundation-simulator-before-fix.json)
and [diagnostic reproduction](foundation-simulator-cold-diagnostic.json) remain
alongside the successful native and public-API reruns.

OS-owned Foundation Models special-token diagnostics appeared even when requests
completed and assertions passed. Raw diagnostics remain private. These short
successful requests do not establish a sustained stability envelope.

## Remaining release gates

The live checklist is authoritative; later scoped passes above supersede the
initial batch's missing Android context, summary and incremental-index coverage.

1. **Complete Apple integration acceptance:** real `NATIVE_REQUIRED` through
   Kotlin typed validation and unsupported-schema cases; shared iOS ONNX provider
   cancellation/reservations and persistent retrieval. Test positive Foundation
   Models on eligible physical hardware. iPhone 12 only covers its unavailable
   path for that provider.
2. **Prove integrity and recovery on hardware:** invalid/truncated/traversal
   model replacement, storage failure, actual HTTPS interruption/resume, shared
   memory overload, independent concurrent requests, cold process recovery,
   and durable transaction/migration faults. Later Android incremental-index
   update/deletion and cancellation-before-commit checks pass within their scope.
3. **Exercise the remaining AI workflows:** raw-text repair/self-correction,
   refusal, multi-turn RAG, summary accuracy and real-model foreground
   loss/recovery. Android context eviction, explicit local summarization with
   fresh/stale commit guards and single-turn budgeted RAG now have scoped evidence.
4. **Validate authorized remote behavior:** prompt-aware privacy boundaries,
   eligible configured Gemini streaming/auth/App Check/cancellation and actual
   authorized fallback. PCC additionally requires its managed entitlement and
   eligible platform. Neither live cloud provider was exercised in this run.
5. **Define and measure the production envelope:** intended release artifacts,
   representative production-sized models, quality expectations, sustained
   latency/throughput, true memory peaks, energy/thermal behavior, actual pressure
   recovery, degraded-state routing, minimum OS and Android 16 KiB coverage.

The 135M SmolLM2 model remains a real licensed smoke model. The separate 1.5B
Qwen debug run extends functional model coverage on Pixel 9, without establishing
a sustained production workload. MiniLM acceptance is restricted to the pinned FP32 CPU
artifact, ASCII tokenization profile and authored corpus. Native guided boolean
objects use strict Swift validation; that result does not close Kotlin typed
structured-output acceptance. Native Foundation Models task exit cannot be
acknowledged by the current SPI; the receipts state collection/callback bounds.

## Evidence and cleanup

Receipts retain tested binary/model hashes, runtime identities, source provenance
and scoped assertions. Apple harness sources were uncommitted at execution;
the physical Foundation source snapshot predates the two appended global cases.
Its prefix size/hash are recorded so later source additions do not masquerade as
the compiled physical snapshot. Logs, model weights, device IDs, credentials,
provisioning material and generated/private content are excluded.

Android runners removed their owned automation packages. Pixel 8's existing CMP
application matched the tested APK hash and was preserved; Pixel 9's temporary
CMP application and test APK were removed. On iPhone, only the newly installed
validation host and UI runners were removed, freeing the bundled test weights.
Both ordinary iOS sample applications remain available. See the
[iPhone cleanup receipt](iphone-12-cleanup.json).

Source publication, secret/history review, license notices and package
distribution readiness remain a separate release-preparation review. No package
or repository has been published by this run.
