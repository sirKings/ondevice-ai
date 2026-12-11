# OnDevice AI 0.1.0-alpha2 — release notes

**`0.1.0-alpha2` is available from Maven Central and Swift Package Manager.**
The [GitHub release](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha2)
provides the versioned Swift binary assets. [Public package checks](../../validation/releases/results/2026-12-11/alpha2-package-release.json)
passed for JVM execution, Android assembly and dependency verification, shared
KMP compilation, native iOS framework linking and six exact-tag SwiftPM tests.
The [alpha1 release](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha1),
[versioned instructions](https://github.com/sirKings/ondevice-ai/blob/0.1.0-alpha1/README.md)
and [publication receipt](../../validation/releases/results/2026-12-11/public-package-release.json)
retain their original scope.

Kotlin coordinates use `io.github.sirkings.ondeviceai`; imports remain
`dev.ondevice.ai.*`. The project is maintained as `sirKings` under Apache-2.0.
Third-party runtimes retain their own license, notice and applicable source
information resources.

## What changes from alpha1

- KMP iOS apps gain `adapter-apple-ios`, `adapter-onnx-ios` and
  `adapter-litert-ios`. Their Gradle platform variants carry native code and
  linker metadata into the application's own dynamic Kotlin framework. Kotlin
  factories replace app-written Swift backend injection for these providers.
- Apple status handling now prepares local resources when the native model is
  available but context metadata is not initialized. It retains a native session,
  prewarms without generating text and waits cooperatively for the actual
  capacity. A bounded deadline and cancellation preserve explicit failures.
- The iOS LiteRT CPU adapter keeps regenerable weight caches in the app's Caches
  directory, separate from trusted model files. Applications must budget for
  this disk use as well as resident memory.
- The CMP iOS example initializes the real Apple provider directly from Kotlin.
  Deterministic UI tests select scripted providers explicitly.
- Native Gradle modules expose retained runtime notices to Kotlin. Native Swift
  products keep their standalone SwiftPM integration and separate Kotlin core.

The existing shared APIs remain available: global initialization and coroutine
streams, explicit local/cloud routing, typed structured output, session/context
management and offline retrieval. Session compression, indexing, model
installation/loading and provider cleanup remain explicit operations. Global
initialization does not download weights or authorize a remote provider.

## Native Android — Maven Central

Resolve the SDK from Maven Central and optional Google SDKs
from `google()`:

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
val onDeviceAiVersion = "0.1.0-alpha2"

dependencies {
    implementation("io.github.sirkings.ondeviceai:runtime:$onDeviceAiVersion")
    implementation("io.github.sirkings.ondeviceai:adapter-mlkit:$onDeviceAiVersion")
}
```

Initialize once at application startup:

```kotlin
import dev.ondevice.ai.mlkit.MlKitProvider
import dev.ondevice.ai.runtime.OnDeviceAi

val local = MlKitProvider.create(executionAllowed = isAppTopForeground)
OnDeviceAi.initialize(local, maxOutputTokens = 128)
```

`isAppTopForeground` is the application's `() -> Boolean` callback checking
actual foreground eligibility. Retain the provider and handle model availability;
ML Kit requires an eligible device and an explicit download action when needed.
The [Android quick start](../../README.md#native-android) shows the lifecycle.
Use `adapter-litert` for installed model files, or `adapter-gemini-firebase` with
your own Firebase project and App Check. Remote Gemini execution requires an
explicit provider allowlist; initialization alone does not enable cloud access.

## Native iOS — Swift Package Manager

Choose **File → Add Package Dependencies** in Xcode, enter
`https://github.com/sirKings/ondevice-ai.git`, select **Exact Version →
`0.1.0-alpha2`**, and add **OnDeviceAIApple** to the app target.

A Swift package declares:

```swift
.package(
    url: "https://github.com/sirKings/ondevice-ai.git",
    exact: "0.1.0-alpha2"
)
```

Available products are `OnDeviceAIApple`, `OnDeviceAILiteRT`, `OnDeviceAIOnnx`
and `OnDeviceAINotices`. SwiftPM resolves the companion sources and prebuilt
XCFrameworks; consumers do not build the SDK with Gradle.

```swift
import OnDeviceAI
import OnDeviceAIApple

OnDeviceAi.shared.initialize(
    provider: AppleProviders.onDevice(),
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

See the [Swift quick start](../../README.md#native-ios--swift) for cancellable
streaming and the [Apple guide](../../apple/README.md) for model lifecycle and
notice resources. Native Swift apps use this standalone package; KMP apps use
the Gradle path below.

## Kotlin Multiplatform — native providers from Kotlin

Add shared APIs and the required iOS provider from Maven
Central:

```kotlin
// Shared module build.gradle.kts
val onDeviceAiVersion = "0.1.0-alpha2"

kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Shared" // Your application's framework.
            isStatic = false
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:runtime:$onDeviceAiVersion")
        }
        iosMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:adapter-apple-ios:$onDeviceAiVersion")
        }
    }
}
```

Initialize the native provider from iOS Kotlin:

```kotlin
// iosMain
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeIosAi(): AppleProvider {
    val local = AppleProvider.onDevice()
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
    return local
}
```

Use the shared API from application-owned coroutines:

```kotlin
// commonMain
import dev.ondevice.ai.runtime.OnDeviceAi

suspend fun summarize(note: String) =
    OnDeviceAi.generate("Summarize this note: $note")
```

Continue normal Xcode embedding/signing for the app's dynamic framework. No
SDK SwiftPM package, handwritten Swift backend, SDK export list or special
SDK linker flags are required. The [Gradle iOS guide](../ios-gradle.md) also
covers `createIosLiteRtProvider(...)` and `createIosOnnxEmbeddingProvider(...)`.
Downloaded providers require trusted installed model files, a shared resource
budget and explicit load/unload; the dependency contains no model weights.

## Migration from alpha1

Use `0.1.0-alpha2` consistently across SDK modules. KMP iOS apps add the relevant
`adapter-*-ios` dependency to `iosMain`, use its Kotlin factory and keep an
ordinary app-owned dynamic framework. The provider interfaces used by shared
code remain the same. Existing custom callback backends remain supported.
Do not add the standalone SwiftPM package alongside an app-owned Kotlin core.
Native Swift apps continue to install the standalone package.

The native Gradle adapters support ARM64 devices and ARM64 simulators with an
iOS 17+ application deployment target. On-device Apple Foundation Models needs
iOS 26+ and actual Apple Intelligence eligibility, settings and model readiness.
PCC needs iOS 27+ and Apple's managed entitlement. PCC and Gemini remain separate
remote destinations, each requiring explicit routing authorization.

## Recorded development checks

The [Gradle iOS acceptance record](../../validation/releases/results/2026-12-11/gradle-ios/README.md)
binds staged-artifact builds, native unit tests, ordinary app linking, real
Qwen CPU generation/JSON/cancellation/reload and ONNX embeddings in one iOS
simulator app, plus explicit model/cache cleanup.

The [Apple model record](../../validation/releases/results/2026-12-11/apple-model/README.md)
adds actual local streaming, provider reuse and native JSON in an independent
UIKit app consuming local `dev.ondevice.ai:0.1.0-SNAPSHOT` stage05 artifacts
on iOS 27.0 and 27.2. The CMP app also
passed real generation on iOS 27.2 without a skip. These used warm simulator
environments; they are not cold-start, latency or eligible physical-device
qualification. Earlier failed readiness probes remain in the historical evidence.

These pre-release implementation checks do not establish alpha2 artifact-byte
verification. The separate [alpha2 publication record](../../validation/releases/results/2026-12-11/alpha2-package-release.json)
binds 150 public-file comparisons, fresh Central-only JVM/Android/KMP/native
consumer builds and six exact-tag SwiftPM tests with no skips or failures.
Alpha1's public consumer and signing results retain their original scope.
Existing [physical-device records](../../validation/device/results/2026-12-07/README.md)
retain their own older artifact, source, model and device scope.

## Known limitations

Read the [support scope](../support.md) before integrating. Positive Foundation
Models inference on eligible physical Apple hardware, entitled PCC requests and
configured live Gemini/App Check acceptance are outside the recorded
pre-release checks. Broad minimum-OS, constrained-device, Android 16 KiB pages, energy and
sustained-workload coverage also remain limited. Application qualification can
continue independently against the intended devices and workloads.

There is no built-in PII redaction engine, automatic battery/thermal routing or
telemetry exporter. Compression and indexing are explicit rather than
library-owned background jobs. The initial ONNX tokenizer accepts ASCII input;
arbitrary models and Unicode preprocessing profiles are outside its contract.
Native cancellation is cooperative and must drain before resources are reused.

Keep required third-party notices and applicable source information available
to app users. Report security findings through
[private vulnerability reporting](https://github.com/sirKings/ondevice-ai/security/advisories/new);
keep private inputs and credentials out of public issues.

API and storage compatibility can change during the alpha; no stable API or
production-support commitment is made.
