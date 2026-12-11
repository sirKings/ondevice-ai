# OnDevice AI 0.1.0-alpha1 — release notes

The first experimental alpha is maintained as `sirKings` under the Apache-2.0
project license. The [GitHub release](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha1)
and its SwiftPM binary assets are public. Maven Central publication completed
on **11 December 2026**. Independent public consumers passed JVM execution,
Android packaging and KMP compilation for common metadata, JVM and both iOS ARM64
targets. The exact-tag SwiftPM consumer passed all six simulator tests. The
[publication receipt](../../validation/releases/results/2026-12-11/public-package-release.json)
records the source, artifacts and checks.

The release tag identifies source commit
[`b61a3a27fd22a889ca1f7d9c0eab4b9da6af780a`](https://github.com/sirKings/ondevice-ai/commit/b61a3a27fd22a889ca1f7d9c0eab4b9da6af780a).
Kotlin coordinates use `io.github.sirkings.ondeviceai`; Kotlin imports remain
`dev.ondevice.ai.*`.

## Included in the alpha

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

## Native Android — Maven Central

Add the repositories to your Gradle settings; `google()` resolves the optional Google
SDK dependencies:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

```kotlin
// App build.gradle.kts
dependencies {
    implementation("io.github.sirkings.ondeviceai:runtime:0.1.0-alpha1")
    implementation("io.github.sirkings.ondeviceai:adapter-mlkit:0.1.0-alpha1")
}
```

Initialize once at application startup with `OnDeviceAi.initialize(...)`; the
[Android quick start](../../README.md#native-android) shows the required
foreground eligibility callback and provider ownership. ML Kit needs an eligible
device and model. Use `adapter-litert` for explicitly installed model files, or
`adapter-gemini-firebase` with your own Firebase project configuration and App
Check. Gemini execution requires explicit remote-provider authorization.

## Native iOS — Swift Package Manager

In Xcode, choose **File → Add Package Dependencies**, enter
`https://github.com/sirKings/ondevice-ai.git`, select **Exact Version →
`0.1.0-alpha1`**, and add **OnDeviceAIApple** to your app target.

A Swift package declares:

```swift
.package(
    url: "https://github.com/sirKings/ondevice-ai.git",
    exact: "0.1.0-alpha1"
)
```

Add the products your feature uses to its target dependencies:

```swift
.product(name: "OnDeviceAIApple", package: "ondevice-ai"),   // Apple models
.product(name: "OnDeviceAILiteRT", package: "ondevice-ai"),  // Downloaded text models
.product(name: "OnDeviceAIOnnx", package: "ondevice-ai"),    // Local embeddings
.product(name: "OnDeviceAINotices", package: "ondevice-ai") // Retained notices
```

SwiftPM downloads the prebuilt XCFrameworks and companion sources. See the
[Swift quick start](../../README.md#native-ios--swift) for initialization and
cancellable streaming. Make the retained notices available in your app as
described in the [Apple guide](../../apple/README.md).

## Kotlin Multiplatform — shared Kotlin

Use Maven Central for shared dependencies:

```kotlin
// Shared module build.gradle.kts
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:runtime:0.1.0-alpha1")
        }
    }
}
```

The platform app supplies its configured `InferenceProvider` to shared Kotlin
initialization. The [KMP quick start](../../README.md#kotlin-multiplatform) shows
this boundary and the shared generation API; native or Compose screens can use
the same feature logic.

**KMP Apple integration limit:** a consumer-ready remote Apple companion for an
app-owned Kotlin core remains pending. The standalone SwiftPM package contains
its own Kotlin core; do not embed it alongside a separate KMP application's
core. This alpha does not provide that package as the missing companion.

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

The [final candidate CI run, attempt 2](https://github.com/sirKings/ondevice-ai/actions/runs/48664251154/attempts/2)
passed. The [protected signing run](https://github.com/sirKings/ondevice-ai/actions/runs/48719555936)
produced 581 signatures, which were also verified locally. The three public
Swift binary assets were checked against their expected SHA-256 digests.
Public Maven consumers then passed the JVM streaming fixture, Android assembly
and patched Guava checks, and all four KMP compile targets. They used exclusive
Central resolution for the SDK group with no local SDK fallback. The public
SwiftPM consumer verified the exact tag commit before and after its six passing
tests. All 88 public Maven POMs and representative runtime files matched the
signed candidate. These are build, artifact and installation checks; no new
physical-device or live-cloud inference was performed for publication.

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

The public release includes third-party license, notice and applicable source
information resources. Keep the required material available to your app's
users. Report security findings through
[private vulnerability reporting](https://github.com/sirKings/ondevice-ai/security/advisories/new);
keep private inputs and credentials out of public issues.

API and storage compatibility can change during the alpha; no stable or
production-support commitment is made.
