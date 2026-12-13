# OnDevice AI

<p align="center">
  <img src="docs/media/brand/hero.svg" alt="OnDevice AI — mobile AI for Android, Swift and Kotlin Multiplatform" width="100%" />
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.sirkings.ondeviceai/runtime"><img src="https://img.shields.io/maven-central/v/io.github.sirkings.ondeviceai/runtime?label=Maven%20Central" alt="Maven Central" /></a>
  <a href="https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha2"><img src="https://img.shields.io/badge/SwiftPM-0.1.0--alpha2-F05138?logo=swift&amp;logoColor=white" alt="Swift Package Manager 0.1.0-alpha2" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache--2.0-blue" alt="Apache-2.0 license" /></a>
</p>

Build mobile AI features in **native Android**, **native Swift**, or **Kotlin
Multiplatform**. Use system or downloaded models, stream responses, generate
typed Kotlin objects, retain conversation context, and answer questions from
local documents. Allow a cloud provider explicitly when your feature needs it.

**Experimental alpha · `0.1.0-alpha2`** is published on Maven Central and SwiftPM.
[Release notes](docs/releases/alpha-release-notes.md) ·
[Supported providers](docs/support.md) · [Example apps](samples/README.md) ·
[Documentation](#examples-and-documentation)

Trying the alpha? [Run one feature and share integration feedback](docs/community/early-testing.md).

**Get started:** [Android](#native-android) · [Swift](#native-ios--swift) ·
[Kotlin Multiplatform](#kotlin-multiplatform)

## See what you can build

- **A study companion:** explain material and turn it into validated study cards.
- **An offline assistant:** summarize app-owned notes with a ready local model.
- **Chat that keeps its place:** fit prior turns into the selected model's context.
- **Ask your documents:** retrieve relevant passages before generating an answer.
- **A hybrid feature:** prefer local inference and authorize a specific cloud fallback.

<p align="center">
  <a href="docs/media/demos/android-lab.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="docs/media/demos/android-lab.png" /><img src="docs/media/demos/android-lab.gif" alt="Android feature lab: explicitly scripted chat and typed-output walkthrough" width="30%" /></picture></a>
  <a href="docs/media/demos/swiftui-chat.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="docs/media/demos/swiftui-chat.png" /><img src="docs/media/demos/swiftui-chat.gif" alt="Native SwiftUI: an actual Apple on-device response in an iOS simulator" width="30%" /></picture></a>
  <a href="docs/media/demos/cmp-chat.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="docs/media/demos/cmp-chat.png" /><img src="docs/media/demos/cmp-chat.gif" alt="Compose Multiplatform: an actual Apple on-device response through shared Kotlin on iOS" width="30%" /></picture></a>
</p>

Android: labelled scripted UI walkthrough. SwiftUI and CMP: real Apple on-device
responses in an iOS simulator. Previews animate below; select one for the MP4.

[See the example apps and demonstrations →](samples/README.md#see-the-examples)

[Watch real Qwen on Pixel 9 and Apple's on-device model side by side →](samples/README.md#real-local-models-on-android-and-ios)

## Quick start

Choose the codebase you are building:

- **[Native Android](#native-android)** — Kotlin with ML Kit, LiteRT or Gemini.
- **[Native iOS / Swift](#native-ios--swift)** — SwiftUI or UIKit through SwiftPM.
- **[Kotlin Multiplatform](#kotlin-multiplatform)** — shared Kotlin with native or Compose UI.

Kotlin dependencies come from **Maven Central**; use `google()` as well for ML Kit
and Firebase. Native Swift apps install prebuilt SDK artifacts through **SwiftPM**.
Keep every SDK module on the same version. Kotlin package names remain
`dev.ondevice.ai.*`.

## Native Android

Add the runtime and your provider:

```kotlin
// App build.gradle.kts
dependencies {
    implementation("io.github.sirkings.ondeviceai:runtime:0.1.0-alpha2")
    implementation("io.github.sirkings.ondeviceai:adapter-mlkit:0.1.0-alpha2")
}
```

Initialize once in application startup, then use the global API:

```kotlin
import dev.ondevice.ai.mlkit.MlKitProvider
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeAi(isAppTopForeground: () -> Boolean): MlKitProvider {
    val local = MlKitProvider.create(executionAllowed = isAppTopForeground)
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
    return local // Retain the application-owned provider.
}

suspend fun summarize(note: String) =
    OnDeviceAi.generate("Summarize this note in three bullets:\n$note")
```

`generate` returns `InferenceResult<TextResponse>`; inspect success or failure
before displaying text. Pass actual top-foreground lifecycle state to ML Kit.
Model readiness and any download remain explicit; initialization performs neither.

**[Complete Android quick start →](docs/getting-started/android.md)**
[Runnable app](samples/android/README.md) · [Downloaded LiteRT models](adapter-litert/README.md)

## Native iOS / Swift

In Xcode, add `https://github.com/sirKings/ondevice-ai.git` at exact version
**`0.1.0-alpha2`** and select the **OnDeviceAIApple** product. In `Package.swift`:

```swift
.package(
    url: "https://github.com/sirKings/ondevice-ai.git",
    exact: "0.1.0-alpha2"
)
```

Initialize in `App.init` or equivalent application startup:

```swift
import OnDeviceAI
import OnDeviceAIApple

OnDeviceAi.shared.initialize(
    provider: AppleProviders.onDevice(),
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

A retained view model starts a stream through the Swift callback bridge:

```swift
// streams is a retained AppleAiStream; self implements AppleStreamObserver.
operation = streams.stream(prompt: "Explain photosynthesis simply.", observer: self)
// Stop requests cancellation. Keep ownership until onFinished confirms cleanup.
// In your Stop action: operation?.cancel()
```

The complete guide supplies the view model, callbacks and lifecycle wiring.
SwiftPM delivers prebuilt frameworks and companion sources.

**[Complete Swift quick start →](docs/getting-started/swift.md)**
[SwiftUI example](samples/ios/README.md) · [Apple provider guide](apple/README.md)

## Kotlin Multiplatform

Add shared runtime logic and the native iOS provider to your existing KMP module:

```kotlin
val aiVersion = "0.1.0-alpha2"

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:runtime:$aiVersion")
        }
        iosMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:adapter-apple-ios:$aiVersion")
        }
    }
}
```

Initialize from the platform application and call the same API in shared code:

```kotlin
// commonMain
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeSharedAi(local: InferenceProvider) {
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
}

suspend fun explain(topic: String) = OnDeviceAi.generate("Explain $topic simply.")
```

On iOS, supply `AppleProvider.onDevice()` from the Kotlin native adapter. On
Android, supply a configured ML Kit or loaded LiteRT provider. Gradle resolves the
iOS implementation; embed your app's dynamic Kotlin framework through Xcode.

**[Complete KMP quick start →](docs/getting-started/kmp.md)**
[Compose example](samples/cmp/README.md) · [Gradle iOS setup](docs/ios-gradle.md)

## More use cases

Choose the feature your app needs:

- **[Hybrid routing](docs/use-cases.md#prefer-local-inference-allow-gemini-fallback):**
  register local and remote providers, then allow the remote provider's exact ID.
- **[Typed output](docs/use-cases.md#generate-a-typed-study-card):**
  use `@Serializable` classes with validation and bounded repair/correction.
- **[Conversation memory](docs/use-cases.md#keep-a-multi-turn-tutor-conversation):**
  resume sessions, fit context and explicitly compress older turns locally.
- **[Local retrieval](docs/use-cases.md#answer-questions-from-local-notes):**
  index compatible embeddings, retrieve passages and assemble bounded context.

These feature APIs are Kotlin-first. Native Swift can expose shared feature
wrappers; the exported types are not a complete Swift Codable/async façade.

## How requests run

<img src="docs/media/brand/routing.svg" alt="Application requests enter the shared runtime, which uses the configured local provider or an explicitly authorized cloud provider" width="100%" />

The runtime checks provider eligibility and context before generation. Cloud
processing defaults to denied. Gemini and Apple Private Cloud Compute have
separate provider identities and permissions. Fallback is bounded and stops
once visible output has started.

## Lifecycle and configuration

Applications own providers, model resources and request jobs. Initialize once;
then generate or collect `Flow<InferenceEvent>` from a caller-owned coroutine.
Text updates are cumulative: replace the preview rather than appending it.
Cancel and drain active requests before shutdown or provider unloading. In
Swift, retain the bridge and request handle until `onFinished`.

[`StructuredAi`, `ChatSession` and `RagAi`](docs/use-cases.md) have independent
configuration; they do not inherit the global runtime's cloud permissions.
[Full runtime contract →](runtime/README.md)

## Compatibility and release scope

- Shared Android modules target API 24+; ML Kit and the bundled apps require
  API 26+. Actual provider/device/model eligibility still applies.
- Apple app integrations target ARM64 iOS 17+. Actual system-model generation
  requires iOS 26+, eligible Apple Intelligence hardware/settings and a ready model.
- PCC requires iOS 27+, eligible hardware/region, Apple's assigned managed
  entitlement and explicit remote authorization.
- Downloaded text and embedding models have their own artifacts, tokenizers,
  storage and lifecycle requirements. Models are not bundled with the SDK.

Public alpha2 package-consumer checks passed for Android, JVM, KMP/native iOS
and six exact-tag SwiftPM tests. That packaging evidence has a different scope
from model quality, performance and physical-device qualification. APIs and
storage formats may change during alpha.

[Provider support and limitations](docs/support.md) ·
[Publication record](validation/releases/results/2026-12-11/alpha2-package-release.json) ·
[Device checks](validation/device/README.md)

## Examples and documentation

- **Examples:** [Android](samples/android/README.md), [SwiftUI](samples/ios/README.md),
  and [Compose Multiplatform](samples/cmp/README.md).
- **Guides:** [Android](docs/getting-started/android.md),
  [Swift](docs/getting-started/swift.md), [KMP](docs/getting-started/kmp.md),
  [use cases](docs/use-cases.md), and [architecture](docs/architecture.md).
- **Project:** [Contributing](CONTRIBUTING.md), [roadmap](docs/roadmap.md),
  [changelog](CHANGELOG.md), and [security policy](SECURITY.md).

Licensed under [Apache-2.0](LICENSE). Native runtimes and model artifacts retain
their own licenses and notices.
