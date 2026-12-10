# OnDevice AI 0.1.0-alpha1 — draft release notes

This is the proposed first experimental alpha, maintained as `sirKings` under
the Apache-2.0 project license. **It has not been published.** The selected Maven
group is `io.github.sirkings.ondeviceai`; the checkout still defaults to
`dev.ondevice.ai:*:0.1.0-SNAPSHOT`. These notes do not announce Maven Central or
public SwiftPM availability.

## Included in the alpha candidate

- Kotlin Multiplatform provider contracts, typed results and coroutine streams,
  with global `OnDeviceAi.initialize(...)`, `generate(...)` and `stream(...)`.
- Local-first selection with fresh availability, capability and context checks,
  explicit remote-provider authorization and bounded fallback before visible
  output. Apple Private Cloud Compute and Gemini have separate permissions.
- Optional integrations for Apple Foundation Models and PCC, Android ML Kit,
  downloaded LiteRT-LM CPU models, ONNX CPU embeddings, a portable Gemini HTTPS
  proxy and Android Firebase Gemini.
- `kotlinx.serialization`-based structured output with bounded schemas, strict
  final validation, conservative syntax repair and provider-pinned correction.
  Native constraints depend on the provider and supported schema subset.
- Versioned chat sessions, rolling context selection and explicit local
  summarization, with optional SQLDelight persistence.
- Local text chunking, incremental indexing, exact cosine retrieval and
  context-budgeted RAG, with optional SQLite vector persistence.
- Android Compose, native SwiftUI and Compose Multiplatform examples. Each has
  a visible initialization entry point; scripted output is labelled.

Model installation, loading, coroutine ownership and provider cleanup remain
explicit. Initialization does not download weights or authorize a remote service.
See the [runtime guide](../../runtime/README.md) and
[examples](../../samples/README.md).

## How to try this candidate

Use the source checkout and its project-based examples. The Android sample is
the root `sample-android` module. Its Firebase launcher requires the developer's
own project configuration and App Check; its advanced examples offer separate
scripted and real local-model paths.

Both native Swift and KMP consumers are intended. Native Swift users can prepare
the local standalone package; KMP apps export Maven KLIBs through their own
Kotlin framework and compile the Swift companion against that single core.
Follow the [local Apple distribution guide](apple-distribution.md); do not
combine the standalone aggregate with another independently generated Kotlin
runtime. Versioned public binary assets and the root SwiftPM feed are still
delivery work.

## Verification recorded so far

The [device evidence](../../validation/device/results/2026-12-07/README.md)
records real local-model checks on Pixel 8, Pixel 9 Pro XL and iPhone 12.
Successful ML Kit system-model generation belongs to the Pixel 9 result;
Pixel 8 reported unavailable. iPhone 12 passed LiteRT and MiniLM checks, while
Foundation Models was unavailable on that device. Real Foundation Models
generation was tested separately through a host-backed simulator.

The later [Pixel 9 Qwen checks](../../validation/device/results/2026-12-07/qwen-workflows/README.md)
add native constrained generation, bounded context, explicit local summaries and
incremental indexing evidence. The five-minute CPU benchmark is a scoped
experiment, with substantial latency growth; it is not a production performance
guarantee. Each receipt retains its own model, artifact, device and source scope.

The [latest local packaging receipt](../../validation/releases/results/2026-12-10/documentation-frontend-stage.json)
records 19 libraries, 88 publications and 581 unsigned payloads. All 88
documentation archives carry the updated notices. The 183 targeted checks
passed, and the other 493 payloads remain byte-identical to the earlier
consumer-tested alpha. Those checks do not attest live cloud inference, package
signatures or a new physical-device run.

## Known limitations and release status

Read the [support scope](../support.md) before integrating. Positive Foundation
Models inference on eligible physical Apple hardware, entitled PCC requests,
and configured live Gemini/App Check acceptance remain unverified in the
release evidence. Broad minimum-OS, constrained-device, Android 16 KiB page-size,
energy and sustained-workload qualification remain open.

There is no built-in PII redaction engine, automatic battery/thermal routing or
telemetry exporter. Compression and indexing are explicit operations rather than
library-owned background jobs. The initial ONNX tokenizer accepts ASCII input;
arbitrary models and Unicode preprocessing profiles are outside its contract.

Public repository exposure and security-reporting activation are separate from
binary publication. Complete candidate CI, real-key signing, native/source and
terms review, final app notice access, publisher setup and hosted SwiftPM
installation still have open gates. API and storage compatibility can change
during the alpha; no stable or production-support commitment is made.
