# DEV article review draft

**Status: Unpublished review draft. Do not submit this version to DEV.**

- **Working title:** Add an on-device study helper to Android, SwiftUI or Kotlin Multiplatform
- **Maintainer/author account:** `sirKings`.
- **Suggested existing tags:** `kotlin`, `android`, `swift`, `ai`.
- **AI generation:** primarily drafted by agents from repository source and documentation;
  DEV's applicable disclosure value is `fully_autonomous`, unless the maintainer
  subsequently writes a materially different article.

## Publishing note

DEV's [AI-assisted article guidelines](https://dev.to/guidelines-for-ai-assisted-articles-on-dev)
require disclosure and factual checking. They also state that AI-assisted or
generated articles should not “Promote any business, program, or course (including
your own).” The [current disclosure announcement](https://dev.to/devteam/introducing-ai-disclosure-on-dev-tools-for-nuance-clarity-and-better-feeds-34mk)
distinguishes human writing with AI assistance from content primarily generated
by agents. Choosing a disclosure tier alone does not establish eligibility for
this library-focused draft.

The maintainer must supply an original human-authored article or otherwise
establish clear compliance with DEV's rules before publication there. The
technical material below remains useful as an openly disclosed repository/blog
draft. No DEV publication or account action has been performed for this file.
No human authorship or human review is claimed.

DEV also prohibits AI-generated comments; this document does not supply replies.
The [editor guide](https://dev.to/p/editor_guide/) permits up to four tags.
The proposed tags were verified on their public pages:
[Kotlin](https://dev.to/t/kotlin), [Android](https://dev.to/t/android),
[Swift](https://dev.to/t/swift), and [AI](https://dev.to/t/ai).

---

# Add an on-device study helper to Android, SwiftUI or Kotlin Multiplatform

A study app needs more than a text box connected to a model. It needs to know
whether a model can run, deliver an answer without blocking the UI, and stop
work when the user leaves the screen.

I maintain [OnDevice AI](https://github.com/sirKings/ondevice-ai), an Apache-2.0
Kotlin Multiplatform library for these mobile AI workflows. Its experimental
`0.1.0-alpha2` release is available on Maven Central and through Swift Package
Manager. This walkthrough adds one small feature: explain a study topic in plain
language. Choose the integration for your application; each example uses a local
system-model provider.

*Writing disclosure: This article was generated with AI from the library's
source and documentation. Code snippets were checked against the source.*

The snippets follow the project's [Android](https://github.com/sirKings/ondevice-ai/blob/main/docs/getting-started/android.md),
[Swift](https://github.com/sirKings/ondevice-ai/blob/main/docs/getting-started/swift.md) and [KMP](https://github.com/sirKings/ondevice-ai/blob/main/docs/getting-started/kmp.md) guides.
They assume an existing application. Models must be ready and the device must
be eligible before generation can succeed.

![Compose Multiplatform source example showing an actual Apple on-device response in an iOS simulator](https://raw.githubusercontent.com/sirKings/ondevice-ai/main/docs/media/demos/cmp-chat.gif)

*Actual Apple on-device generation in the Compose Multiplatform SDK-source
example, captured in an iOS 27.2 simulator. The recording does not establish
physical-device eligibility or model performance. [Download the MP4](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/demos/cmp-chat.mp4?raw=true)
or [view the static poster](https://raw.githubusercontent.com/sirKings/ondevice-ai/main/docs/media/demos/cmp-chat.png).*

## Native Android: initialize once, call from a coroutine

Add `google()` and `mavenCentral()` to your dependency repositories, then declare
the runtime and ML Kit adapter:

```kotlin
// App build.gradle.kts
dependencies {
    implementation("io.github.sirkings.ondeviceai:runtime:0.1.0-alpha2")
    implementation("io.github.sirkings.ondeviceai:adapter-mlkit:0.1.0-alpha2")
}
```

The published group is `io.github.sirkings.ondeviceai`; Kotlin imports use
`dev.ondevice.ai.*`. Initialize once from application startup or an
application-owned dependency container:

```kotlin
import dev.ondevice.ai.mlkit.MlKitProvider
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeStudyAi(isAppTopForeground: () -> Boolean): MlKitProvider {
    val local = MlKitProvider.create(executionAllowed = isAppTopForeground)
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
    return local
}
```

Keep the returned provider for the application's lifetime. Supply an actual
top-foreground lifecycle callback; [the sample's foreground tracker](https://github.com/sirKings/ondevice-ai/blob/main/samples/android/app/src/main/kotlin/dev/ondevice/ai/sample/ForegroundTracker.kt)
shows one implementation. ML Kit requires API 26+ and eligible hardware and
models. Initialization does not download weights: present readiness in the UI
and collect `local.download()` explicitly after user action when needed. See the
[ML Kit setup guide](https://github.com/sirKings/ondevice-ai/blob/main/adapter-mlkit/README.md) for that flow.

The feature itself is a suspending call:

```kotlin
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.runtime.OnDeviceAi

suspend fun explainTopic(topic: String): String =
    when (val result = OnDeviceAi.generate("Explain $topic in three short sentences.")) {
        is InferenceResult.Success -> result.value.text
        is InferenceResult.Failure -> "Explanation unavailable: ${result.error}"
    }
```

Call it from a screen-owned coroutine and expose loading, success and failure
states. Cancel the request when the screen leaves the foreground. For
app-managed model files, use the separate [LiteRT integration](https://github.com/sirKings/ondevice-ai/blob/main/adapter-litert/README.md)
instead of the ML Kit provider.

## Native SwiftUI: use SwiftPM and retain the stream

In Xcode, add `https://github.com/sirKings/ondevice-ai.git`, select exact version
`0.1.0-alpha2`, and add the **OnDeviceAIApple** product to the app target.
For a Swift package, the equivalent dependency is:

```swift
.package(
    url: "https://github.com/sirKings/ondevice-ai.git",
    exact: "0.1.0-alpha2"
)
```

Add `.product(name: "OnDeviceAIApple", package: "ondevice-ai")` to the consuming
target. SwiftPM resolves the prebuilt SDK frameworks and companion sources.
Initialize in your SwiftUI `App.init` or equivalent startup:

```swift
import OnDeviceAI
import OnDeviceAIApple

OnDeviceAi.shared.initialize(
    provider: AppleProviders.onDevice(),
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

The released Swift interface provides a cancellable callback bridge. A retained
view model owns the bridge and active operation:

```swift
import Foundation
import OnDeviceAI
import SwiftUI

@MainActor
final class StudyExplanation: NSObject, ObservableObject, AppleStreamObserver {
    @Published private(set) var text = ""
    private let streams = AppleAiStream()
    private var operation: AppleStreamOperation?

    func explain(_ topic: String) {
        guard operation == nil else { return }
        text = ""
        operation = streams.stream(
            prompt: "Explain \(topic) in three short sentences.",
            observer: self
        )
    }

    func stop() { operation?.cancel() }

    nonisolated func onEvent(event: InferenceEvent) {
        MainActor.assumeIsolated {
            if let update = event as? InferenceEventTextUpdated { text = update.text }
            if let complete = event as? InferenceEventCompleted { text = complete.response.text }
            if event is InferenceEventFailed { text = "Explanation unavailable." }
        }
    }

    nonisolated func onFinished(outcome: AppleStreamOutcome) {
        MainActor.assumeIsolated {
            operation = nil
            switch outcome {
            case .completed: break
            default: text = "Explanation did not complete."
            }
        }
    }
}
```

Bind `text` to your view and call `stop()` when it leaves the foreground. Keep
the view model and operation alive until `onFinished`: cancellation requests
cleanup asynchronously. Configure or shut down the global runtime only while
idle.

The package targets ARM64 iOS 17+, but actual Foundation Models generation
requires iOS 26+, eligible Apple Intelligence hardware/settings and a ready
model. Handle unavailable states before enabling the feature. The
[SwiftUI example](https://github.com/sirKings/ondevice-ai/blob/main/samples/ios/README.md) supplies lifecycle handling and
user-facing notices.

## KMP: share the feature, supply the platform provider

In an existing Android/iOS KMP module, add the shared runtime and platform
adapters:

```kotlin
// Shared module build.gradle.kts
val aiVersion = "0.1.0-alpha2"

kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:runtime:$aiVersion")
        }
        androidMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:adapter-mlkit:$aiVersion")
        }
        iosMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:adapter-apple-ios:$aiVersion")
        }
    }
}
```

Move `explainTopic` into `commonMain`, then initialize the runtime from the
platform application. Android supplies the configured ML Kit provider above.
iOS constructs its provider directly in Kotlin:

```kotlin
// iosMain
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeIosStudyAi(): AppleProvider {
    val local = AppleProvider.onDevice()
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
    return local
}
```

Gradle resolves the native iOS implementation. Embed your application's dynamic
Kotlin framework normally in Xcode; this KMP route needs no SwiftPM dependency.
See the [complete framework configuration](https://github.com/sirKings/ondevice-ai/blob/main/docs/ios-gradle.md). Your screens can
be native Android/SwiftUI or Compose Multiplatform.

For live Kotlin UI updates, collect `OnDeviceAi.stream(prompt)` in a caller-owned
coroutine. `InferenceEvent.TextUpdated.text` is cumulative: replace the preview
instead of appending it. Treat it as provisional until completion. Each
collection starts a new request; cancelling the collection cancels that request.

## Extend one feature at a time

Once the explanation works, [the use-case guide](https://github.com/sirKings/ondevice-ai/blob/main/docs/use-cases.md) covers typed
study cards using `@Serializable`, conversation sessions and retrieval from
local documents. Those feature APIs are Kotlin-first. Native Swift applications
can expose application-specific shared Kotlin wrappers; alpha2 does not provide
a complete Codable/async interface for every workflow.

Cloud execution is an explicit choice. Gemini and Apple Private Cloud Compute
have separate provider identities and permissions; local failure does not grant
cloud permission. PCC also needs Apple's assigned managed entitlement and its
own platform eligibility.

Try the [example apps and recordings](https://github.com/sirKings/ondevice-ai/blob/main/samples/README.md) before building
your UI. SwiftUI and CMP recordings show actual Apple generation in an eligible
simulator; the Android recording is a permanently labelled scripted UI
walkthrough. [Media provenance](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/README.md) records their distinct scope.

This is an experimental alpha. APIs and storage formats can change, and each
application must qualify its devices, models and workloads. To help improve the
library, [report an integration issue](https://github.com/sirKings/ondevice-ai/issues)
with the SDK version, platform/provider and a small synthetic reproduction.
Keep private prompts, credentials and device identifiers out of the report.
[Support scope](https://github.com/sirKings/ondevice-ai/blob/main/docs/support.md) lists the current boundaries.
