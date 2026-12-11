# Experimental support scope

OnDevice AI **`0.1.0-alpha2` is available from Maven Central and Swift Package
Manager**. [Public package checks](../validation/releases/results/2026-12-11/alpha2-package-release.json)
passed for JVM, Android, KMP and native Swift. Earlier model and device evidence
retains its original scope.
Implemented APIs, compiled targets and a successful test on one device are
different evidence. See the [release notes](releases/alpha-release-notes.md).
The [device checklist](../validation/device/checklist.json) records the current
acceptance status; `BLOCKED` and `OBSERVED_UNAVAILABLE` do not count as successful
provider inference.

Alpha2 adds separate Gradle-only native iOS modules for Apple, ONNX and LiteRT.
They are not included in `0.1.0-alpha1`. See the [Gradle iOS guide](ios-gradle.md)
for the app-owned dynamic framework and native Swift's separate SwiftPM route.
The pre-release implementation has its own local acceptance records below;
earlier companion-package hardware results retain their original scope.

## Platform and provider boundaries

- **Shared Kotlin:** JVM, Android API 24+, ARM64 iOS device and ARM64 iOS
  simulator targets are built. JVM supports shared logic and portable transport;
  it does not supply production Apple, LiteRT or ONNX native bindings.
- **Apple system models:** native SwiftPM and KMP Gradle integrations target
  iOS 17+ on ARM64 devices/simulators. Foundation Models calls require iOS 26+
  and actual OS eligibility.
  Nullable native schemas require iOS 26.4+. PCC requires iOS 27+, eligible
  hardware/settings and Apple's assigned managed entitlement. A configuration
  flag cannot grant that entitlement. PCC is remote execution.
- **Android system models:** the optional ML Kit adapter declares API 26+.
  Actual device/model eligibility and foreground restrictions still apply;
  an Android API level alone does not establish availability.
- **Downloaded text models:** LiteRT-LM 0.20.0 CPU is the initial native scope.
  The Android binding declares API 24+ with upstream ARM64/x86_64 libraries;
  native SwiftPM and the iOS Gradle adapter use ARM64 device/simulator slices
  and target iOS 17+.
  These package targets do not qualify every model, architecture or minimum-OS
  combination. Downloads and `load()`/`unload()` are explicit.
- **Embeddings:** ONNX Runtime 1.24.3 CPU bindings declare Android API 24+ and
  iOS 17+ through native SwiftPM or the iOS Gradle adapter. The provider accepts
  a closed BERT-family tensor contract and an ASCII WordPiece profile, not arbitrary ONNX models or general
  Hugging Face tokenizer configurations.
- **Gemini:** the portable Android/iOS/JVM adapter needs an application-owned
  authenticated HTTPS proxy. The separate Firebase adapter is Android API 24+
  only; it needs the application's Firebase configuration and App Check.
  Firebase integration for iOS is not implemented. Neither adapter grants
  service access or bypasses the provider's terms, eligibility or quotas.

The core compiler toolchain is JDK 17. LiteRT Android host tests additionally
need JDK 25 because of the upstream AAR's class-file version. Apple SDK builds
and tests use the repository's Xcode 27 toolchain. Build requirements are not
consumer-device compatibility guarantees. See the adapter guides for
[Apple](../adapter-apple/README.md), [ML Kit](../adapter-mlkit/README.md),
[LiteRT](../adapter-litert/README.md), [ONNX](../adapter-onnx/README.md),
[Gemini proxy](../adapter-gemini/README.md) and
[Firebase Gemini](../adapter-gemini-firebase/README.md).

## Recorded hardware evidence

The dated [physical acceptance records](../validation/device/results/2026-12-07/README.md)
observed Pixel 8 and Pixel 9 Pro XL on Android 17 / API 37, ARM64 and 4 KiB
pages, and iPhone 12 on iOS 26.6.2. These are the environments of those tests,
not an assertion of the devices' present OS versions.

Both Pixels passed the recorded LiteRT and MiniLM workflows. Pixel 9 completed
actual ML Kit generation; Pixel 8 reported unavailable without attempting
generation. iPhone 12 passed its downloaded LiteRT and MiniLM cases, and
unsupported-Foundation-Models checks. It did not establish positive Apple
Intelligence inference. Apple test signing remained LENCE LTD.

A separate iOS 27.0 host-backed simulator run completed real Foundation Models
generation. It does not substitute for positive acceptance on eligible physical
Apple hardware. Missing PCC entitlement handling is negative-path evidence;
successful entitled PCC generation remains open.

The pre-release [Apple model checks](../validation/releases/results/2026-12-11/apple-model/README.md)
also include real generation in the Gradle-only CMP app on iOS 27.2, with no
skipped generation test. An independent UIKit app consuming local
`dev.ondevice.ai:0.1.0-SNAPSHOT` stage05 artifacts also passed streaming, runtime reuse, native JSON generation and
shutdown on iOS 27.0 and 27.2. This exposed and fixed a status bug: Apple could
report an available model before initializing its context capacity. The adapter
now prepares resources without generating text and reads the actual capacity.
These simulator observations used a host with Apple Intelligence available;
they do not qualify cold startup, eligible physical iPhone hardware or public
alpha2 artifact bytes.

The later [Qwen functional checks](../validation/device/results/2026-12-07/larger-model/README.md),
[workflow checks](../validation/device/results/2026-12-07/qwen-workflows/README.md)
and [five-minute CPU experiment](../validation/device/results/2026-12-07/qwen-benchmark/README.md)
apply to their pinned Pixel 9 model profiles and artifacts. They do not qualify
all downloaded models, prove answer quality or supply a general memory, energy
or latency guarantee. Scripted sample UI tests and model-free consumer builds
remain separate from these real-model observations.

## Integration limits

The default policy is `localOnly()`. Authorize each remote provider identity
explicitly; Gemini permission and PCC permission are independent. Fallback is
bounded and stops after visible output. Provider implementations are trusted
code, and the router does not sandbox them.

There is no built-in PII detector/redactor, automatic battery/thermal/network
policy engine or production telemetry exporter. Applications own those policies,
credentials, foreground eligibility, model files and lifecycle scheduling.
Memory admission uses estimates and cannot prevent an OS out-of-memory kill.
Native initialization and cancellation do not promise a fixed completion time.

Structured output supports a documented subset of schemas. Partial JSON is a
preview; only completed, independently validated output becomes typed success.
Schema validity does not prove factual correctness. Genuine malformed-model
repair/refusal, multi-turn RAG and summary accuracy need further device
qualification.

Session compression and indexing are explicit suspending operations. The SDK
does not schedule background work. SQLDelight persistence does not configure
encryption, backup exclusions or retention policies. Exact vector search is not
an approximate-nearest-neighbor index, and no document parser or trained weights
are bundled by the shared retrieval engine.

Applications still qualify their intended devices and workloads. The recorded
scope does not cover broad minimum-OS/constrained hardware, Android 16 KiB pages,
interrupted durable writes/downloads, real memory pressure, foreground recovery,
energy/thermal routing or sustained embeddings/RAG. App Check configuration and local
configuration readiness alone are not live cloud-service validation.

## Compatibility and reporting

During the alpha, source/API and storage-format compatibility can change.
Only the current development branch receives fixes; there is no promised
long-term support window or response-time SLA. Consult the
[alpha release notes](releases/alpha-release-notes.md) and
[changelog](../CHANGELOG.md) before updating.

For an ordinary issue, supply the revision, module/provider, target, model
revision where relevant, and a small synthetic reproduction. Include an error
category rather than raw private prompts, generated answers, device identifiers,
credentials or native diagnostic dumps. Follow [SECURITY.md](../SECURITY.md) for
security findings; keep exploitable details out of public issues.
