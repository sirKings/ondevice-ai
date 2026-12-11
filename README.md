# OnDevice AI

Build AI features for **native Android**, **native iOS**, and **Kotlin
Multiplatform** apps. Use local models, explicitly allow cloud fallback, generate
Kotlin objects, keep conversation context, and answer questions from local notes.

- **Offline assistants:** summarize notes or explain study material with an OS
  model or an explicitly loaded LiteRT model.
- **Hybrid chat:** prefer local inference and allow a specific Gemini or Apple
  Private Cloud Compute provider when local inference cannot serve a request.
- **Typed features:** turn model output into validated `@Serializable` Kotlin
  objects, such as study cards or extracted tasks.
- **Conversation memory:** fit multi-turn chats into a model's context window,
  with optional SQLite persistence and explicit local summarization.
- **Ask your documents:** index app-owned text with local embeddings, retrieve
  relevant passages, and generate an answer with source references.

**`0.1.0-alpha2` publication is pending.** The instructions below target the
prepared next alpha; its Maven Central artifacts and SwiftPM tag are not yet
confirmed public. The published
[`0.1.0-alpha1`](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha1)
remains available with its [versioned instructions](https://github.com/sirKings/ondevice-ai/blob/0.1.0-alpha1/README.md).
The SDK is Apache-2.0 licensed; see
[support and limitations](docs/support.md) and the
[alpha notes](docs/releases/alpha-release-notes.md).

## Quick start

Choose your integration:

- [Native Android](#native-android): ML Kit local generation, with optional Gemini.
- [Native iOS / Swift](#native-ios--swift): Apple models and cancellable streaming.
- [Kotlin Multiplatform](#kotlin-multiplatform): shared Kotlin for native or Compose UI.
- [More use cases](#more-use-cases): cloud fallback, typed output, sessions and RAG.

Kotlin consumers use **Maven Central**. Add the repositories in your Gradle
settings; `google()` resolves the optional ML Kit/Firebase dependencies:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

Native Swift apps use **Swift Package Manager**, which delivers prebuilt
XCFrameworks and the Swift companion sources. Kotlin imports remain
`dev.ondevice.ai.*`; the Maven group is `io.github.sirkings.ondeviceai`.
The [release notes](docs/releases/alpha-release-notes.md) describe the tested scope.

## Native Android

Use the ML Kit adapter for an eligible Android system model. For app-managed
model files instead, follow the [LiteRT setup](adapter-litert/README.md).

Declare the alpha2 dependencies once publication completes:

```kotlin
// build.gradle.kts
dependencies {
    implementation("io.github.sirkings.ondeviceai:runtime:0.1.0-alpha2")
    implementation("io.github.sirkings.ondeviceai:adapter-mlkit:0.1.0-alpha2")
}
```

Initialize once from your application startup or application-owned DI container:

```kotlin
import dev.ondevice.ai.mlkit.MlKitProvider
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeLocalAi(isAppTopForeground: () -> Boolean): MlKitProvider {
    val local = MlKitProvider.create(executionAllowed = isAppTopForeground)
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
    return local // The application retains and owns this provider.
}
```

`isAppTopForeground` is your application's lifecycle callback. It must report
whether the app is the top foreground application; do not replace it with
`{ true }`. The sample's [foreground tracker](samples/android/app/src/main/kotlin/dev/ondevice/ai/sample/ForegroundTracker.kt)
shows the wiring. ML Kit requires API 26+ and actual device/model eligibility.
Initialization does not download a model. Check readiness and collect an
explicit `local.download()` after user action when needed; see the
[ML Kit guide](adapter-mlkit/README.md).

Generate a note summary from a lifecycle-owned coroutine:

```kotlin
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.runtime.OnDeviceAi

suspend fun summarizeNote(note: String) {
    when (val result = OnDeviceAi.generate("Summarize this note in three bullets:\n$note")) {
        is InferenceResult.Success -> println(result.value.text)
        is InferenceResult.Failure -> println("Summary unavailable: ${result.error}")
    }
}
```

Replace the console output with application UI state. Cancel requests when the
screen leaves the foreground. The runnable [Android app](samples/android/README.md)
includes global initialization, Gemini chat, and advanced local examples to
explore alongside these APIs.

## Native iOS / Swift

Use Apple's on-device Foundation Models provider from SwiftUI or UIKit. For
app-managed weights, the separate [LiteRT Swift product](apple/README.md#downloaded-models)
provides the native backend.

Add the package in Xcode:

1. Choose **File → Add Package Dependencies**.
2. Enter `https://github.com/sirKings/ondevice-ai.git`.
3. After publication, select **Exact Version → `0.1.0-alpha2`**.
4. Add **OnDeviceAIApple** to your app target. The optional products are
   **OnDeviceAILiteRT**, **OnDeviceAIOnnx**, and **OnDeviceAINotices**.

For a Swift package, declare:

```swift
.package(
    url: "https://github.com/sirKings/ondevice-ai.git",
    exact: "0.1.0-alpha2"
)
```

Add `.product(name: "OnDeviceAIApple", package: "ondevice-ai")` to the consuming
target's dependencies. SwiftPM downloads the prebuilt framework assets and
companion sources as part of package resolution. No SDK framework build is part
of this consumer setup. Alpha2 resolution remains pending until its tag and
assets are published.

Initialize once in your SwiftUI `App.init` or equivalent application startup:

```swift
import OnDeviceAI
import OnDeviceAIApple

OnDeviceAi.shared.initialize(
    provider: AppleProviders.onDevice(),
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

Stream a summary into a retained view model using the cancellable callback bridge:

```swift
import Foundation
import OnDeviceAI
import SwiftUI

@MainActor
final class NoteSummary: NSObject, ObservableObject, AppleStreamObserver {
    @Published private(set) var text = ""
    private let streams = AppleAiStream()
    private var operation: AppleStreamOperation?

    func summarize(_ note: String) {
        guard operation == nil else { return }
        text = ""
        operation = streams.stream(
            prompt: "Summarize this note in three sentences:\n\(note)",
            observer: self
        )
    }

    func stop() { operation?.cancel() }

    nonisolated func onEvent(event: InferenceEvent) {
        MainActor.assumeIsolated {
            if let update = event as? InferenceEventTextUpdated { text = update.text }
            if let complete = event as? InferenceEventCompleted { text = complete.response.text }
            if event is InferenceEventFailed { text = "" }
        }
    }

    nonisolated func onFinished(outcome: AppleStreamOutcome) {
        MainActor.assumeIsolated {
            operation = nil
            switch outcome {
            case .completed: break
            default: text = ""
            }
        }
    }
}
```

Call `stop()` when the screen leaves the foreground. Keep the model, bridge and
operation alive until `onFinished`; cancellation cleanup is asynchronous. The
[native iOS sample](samples/ios/README.md) adds user-facing notices and lifecycle
handling. Real Foundation Models generation needs iOS 26+, eligible hardware and
settings, and ready Apple Intelligence models; the app deployment minimum alone
does not establish eligibility.

## Kotlin Multiplatform

Keep feature logic in `commonMain`, with native Android/iOS screens or a shared
Compose Multiplatform UI. The platform application supplies its configured model
provider; the same shared code can use ML Kit, Apple or loaded LiteRT providers.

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

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.runtime.OnDeviceAi

// Called once by the platform application during startup.
fun initializeSharedAi(local: InferenceProvider) {
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
}

suspend fun summarizeNotes(notes: String): InferenceResult<TextResponse> =
    OnDeviceAi.generate("Summarize these notes in three bullets:\n$notes")
```

On Android, construct the provider as shown above. On iOS, call the native
factory directly from Kotlin:

```kotlin
// iosMain
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice

fun initializeIosAi(): AppleProvider {
    val local = AppleProvider.onDevice()
    initializeSharedAi(local)
    return local
}
```

Alpha2 adds native iOS code through Gradle's platform variants. Use normal
Xcode embedding/signing for your app's dynamic Kotlin framework; no SwiftPM
dependency, app-written Swift backend, SDK exports or special SDK linker flags
are needed. The [Gradle iOS guide](docs/ios-gradle.md) also covers optional
`adapter-onnx-ios` embeddings and `adapter-litert-ios` downloaded models.
Native Swift apps use the standalone SwiftPM route above. These new Gradle
artifacts become installable after alpha2 publication; alpha1 does not contain them.

For live UI updates, collect the stream in your screen's coroutine:

```kotlin
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.flow.collect

// Inside a caller-owned coroutine; preview and showFailure belong to your UI.
OnDeviceAi.stream("Explain photosynthesis simply.").collect { event ->
    when (event) {
        is InferenceEvent.TextUpdated -> preview = event.text
        is InferenceEvent.Completed -> preview = event.response.text
        is InferenceEvent.Failed -> showFailure(event.error)
        else -> Unit
    }
}
```

Text updates are cumulative: **replace** the preview instead of appending. Each
collection starts a fresh request; cancelling the collecting coroutine cancels
that request. Treat previews as provisional until completion.

The [CMP app](samples/cmp/README.md) demonstrates shared chat UI, request state and
cancellation. iOS initializes the real Apple provider from Kotlin; Android uses
a labelled scripted offline provider. Scripted iOS UI tests opt in explicitly,
and failed real models are never silently replaced with scripted output.

## More use cases

These examples use the Kotlin APIs on Android or in shared KMP code. Native Swift
can call your shared feature wrappers; the exported types do not provide a
complete Swift Codable/async façade for these advanced workflows.

### Prefer local inference, allow Gemini fallback

Choose this initialization **instead of** the single-provider initializer above.
Add `implementation("io.github.sirkings.ondeviceai:adapter-gemini-firebase:0.1.0-alpha2")`
to the Android dependencies and configure
Firebase AI Logic and App Check using the [Firebase guide](adapter-gemini-firebase/README.md).

```kotlin
import com.google.firebase.FirebaseApp
import dev.ondevice.ai.gemini.firebase.FirebaseGeminiProvider
import dev.ondevice.ai.routing.preferLocal
import dev.ondevice.ai.runtime.OnDeviceAi

// local is your configured, application-owned local provider.
val cloud = FirebaseGeminiProvider(firebaseApp = FirebaseApp.getInstance())
OnDeviceAi.initialize {
    provider(local)
    provider(cloud)
    maxOutputTokens = 128
    policy = preferLocal(allowedCloudProviders = setOf(cloud.descriptor.id))
}
```

KMP apps can use the [portable Gemini adapter](adapter-gemini/README.md) through
an application-owned authenticated HTTPS proxy. Firebase integration is Android
only. Apple [Private Cloud Compute](apple/README.md#native-entry-point) is another
remote destination and requires its own explicit authorization and entitlement.
Fallback is bounded and stops after visible output; permission for Gemini never
authorizes PCC. The SDK does not supply PII redaction or automatic battery/thermal
policies.

### Generate a typed study card

Add `implementation("io.github.sirkings.ondeviceai:structured-output:0.1.0-alpha2")`
and apply the Kotlin serialization compiler plugin to the consuming module:

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.structured.StructuredAi
import dev.ondevice.ai.structured.StructuredResult
import kotlinx.serialization.Serializable

@Serializable
data class StudyCard(val question: String, val answer: String)

suspend fun createStudyCard(local: InferenceProvider): StructuredResult<StudyCard> =
    StructuredAi(listOf(local))
        .generate<StudyCard>("Create a study card about photosynthesis.")
```

On success, use `result.response.value`. Completed output is validated before
deserialization, with bounded syntax repair/correction. Explicit native-required
mode is available for compatible providers; see [structured output](structured-output/README.md).

### Keep a multi-turn tutor conversation

Add `implementation("io.github.sirkings.ondeviceai:sessions:0.1.0-alpha2")`.
Construct a `ChatSession` with your providers and a store, then inspect
`create(...)` or `resume()` before sending. Given an opened session:

```kotlin
import dev.ondevice.ai.sessions.ChatResponse
import dev.ondevice.ai.sessions.ChatSession
import dev.ondevice.ai.sessions.ChatTurnId
import dev.ondevice.ai.sessions.SessionResult

suspend fun askTutor(
    session: ChatSession,
    turnId: ChatTurnId,
    question: String,
): SessionResult<ChatResponse> = session.send(userText = question, turnId = turnId)
```

Keep a stable, unique turn ID per logical message for retry recovery. Use an
application-initialized [SQLDelight store](session-storage-sqldelight/README.md)
for persistence; `MemorySessionStore` is ephemeral. Context is fitted per backend.
[Local compression](sessions/README.md#explicit-local-compression) is an explicit
suspending operation, not an automatically scheduled background job.

### Answer questions from local notes

Add `implementation("io.github.sirkings.ondeviceai:retrieval:0.1.0-alpha2")`.
Configure a local embedding provider, create or resume an `OfflineRetriever`, and
inspect its indexing results before asking:

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.retrieval.OfflineRetriever
import dev.ondevice.ai.retrieval.RagAi
import dev.ondevice.ai.retrieval.RagResponse
import dev.ondevice.ai.retrieval.RagResult

suspend fun answerFromNotes(
    indexedNotes: OfflineRetriever,
    local: InferenceProvider,
    question: String,
): RagResult<RagResponse> = RagAi(indexedNotes, listOf(local)).generate(question)
```

On success, `result.value.response.text` contains the answer and
`result.value.context.citations` identifies passages supplied as context. See
[chunking, indexing and retrieval setup](retrieval/README.md), the
[ONNX embedding adapter](adapter-onnx/README.md), and optional
[SQLite vector persistence](retrieval-storage-sqldelight/README.md). Text-generation
providers do not automatically supply embeddings; applications provide compatible
models and tokenizers. Citations identify context, not proof of a model's claims.

## Lifecycle and configuration

Initialize the global runtime once. Initialization registers providers; it does
not authenticate, probe readiness, download weights or load native models. Remote
processing defaults to denied through `localOnly()`.

Applications own providers and request jobs. Cancel and drain active requests
before `OnDeviceAi.shutdown()`, then explicitly close or unload owned providers.
For Swift, wait for active `onFinished` callbacks. The [runtime guide](runtime/README.md)
and [Swift bridge guide](apple-bindings/README.md) cover these lifetimes.

`StructuredAi`, `ChatSession` and `RagAi` own their configurations and do not inherit
the global runtime's providers or cloud policy. Use `HybridAi` directly when you
need independent text clients instead of a process-wide singleton.

## Examples and documentation

- [Native Android example](samples/android/README.md): Gemini launcher, local chat,
  typed cards, persistent conversations and local note retrieval.
- [Native iOS example](samples/ios/README.md): Apple on-device summaries/chat,
  SwiftUI streaming and cancellation.
- [Compose Multiplatform example](samples/cmp/README.md): shared chat UI, native
  Apple initialization on iOS and explicit offline fixtures.
- [Provider and device support](docs/support.md), [security policy](SECURITY.md),
  and [recorded device checks](validation/device/README.md).
- [Contributing and local checks](CONTRIBUTING.md), [architecture](docs/architecture.md),
  [roadmap](docs/roadmap.md), and [changelog](CHANGELOG.md).
