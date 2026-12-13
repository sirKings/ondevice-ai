# Compose Multiplatform chat example

One Kotlin screen and request controller, hosted by Android and iOS. Explore
OnDevice AI initialization, streamed response text, cancellation and lifecycle
ownership in a shared Compose UI.

<p align="center"><a href="../../docs/media/demos/cmp-chat.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="../../docs/media/demos/cmp-chat.png" /><img src="../../docs/media/demos/cmp-chat.gif" alt="Shared Compose chat and request controls" width="260" /></picture></a></p>

[Download the walkthrough · MP4](../../docs/media/demos/cmp-chat.mp4?raw=true).
Recorded with real Apple on-device generation in an iOS 27.2 iPhone 17 Pro
simulator, using the Gradle-linked Kotlin provider and shared Compose screen.
This does not establish physical-device or Private Cloud Compute behavior.

[Install the SDK in KMP](../../docs/getting-started/kmp.md) ·
[Explore all examples](../README.md) · [Development and tests](docs/development.md)

## What to try

- Send a prompt and observe cumulative snapshots in the shared screen.
- Stop a stream; send again after provider cleanup completes.
- Recreate an Android Activity or background the iOS host during a request.
- Inspect Apple readiness and the unavailable-device path on iOS.

The Android source example uses a labelled **scripted offline provider**. The
iOS default uses **Apple's actual on-device provider from Kotlin**; iOS UI tests
select the same scripted fixture explicitly. A failing real provider never
switches to scripted output. Prompts and replies stay in memory.

## Modules and entry points

- [CmpApplication.kt](androidApp/src/main/kotlin/dev/ondevice/ai/sample/cmp/CmpApplication.kt)
  initializes the Android application.
- [MainViewController.kt](shared/src/iosMain/kotlin/dev/ondevice/ai/sample/cmp/MainViewController.kt)
  initializes the SDK for the Swift iOS host.
- [CmpApp.kt](shared/src/commonMain/kotlin/dev/ondevice/ai/sample/cmp/CmpApp.kt) and
  [CmpChatController.kt](shared/src/commonMain/kotlin/dev/ondevice/ai/sample/cmp/CmpChatController.kt)
  implement the shared screen and request state.

The iOS initializer uses the native Gradle provider directly:

```kotlin
val local = AppleProvider.onDevice()
OnDeviceAi.initialize(local, maxOutputTokens = 128)
```

Android initializes `ScriptedDemoProvider()` in the same global facade. The
controller collects `OnDeviceAi.stream(prompt)` from an application-owned
coroutine scope. Stop, foreground loss or screen disposal cancels that request;
another request stays disabled until cleanup finishes.

## Android

This bundled sample uses SDK project dependencies. Open the repository root in
Android Studio, install Android SDK **37.1**, and run **sample-cmp-android**.
The ordinary application module depends on **sample-cmp-shared**.

```sh
./gradlew :sample-cmp-android:assembleDebug
```

The application supports API 26+, targets API 36 and compiles against 37.1 for
Compose Multiplatform 1.13. Its package is `dev.ondevice.ai.sample.cmp`; the app
and instrumentation have no Internet permission. No cloud account or model
download is needed for its labelled scripted mode.

## iOS

Open [OnDeviceAiCmp.xcodeproj](iosApp/OnDeviceAiCmp.xcodeproj), select
**OnDeviceAiCmp** and choose an ARM64 simulator or your signed iPhone. Xcode
builds and embeds this application's dynamic `CmpSample` Kotlin framework using
the root Gradle wrapper. See [framework and command-line setup](docs/development.md#ios).

The native SDK bridge arrives through the Gradle dependency; the host adds no
SwiftPM SDK package or handwritten Swift backend. The released adapters are
available in `0.1.0-alpha2`. To integrate them in another application, follow
the [Maven Central KMP quick start](../../docs/getting-started/kmp.md).

The app deploys to iOS 17+. Real generation requires iOS 26+, eligible Apple
Intelligence hardware/settings and ready models. Startup probes readiness for
up to 30 seconds without generating text. PCC, Gemini and cloud fallback are
not configured. Downloaded models, persistent sessions, structured output and
RAG are separate SDK features shown in other guides.

## Validation

Shared controller tests exercise the public facade with deterministic providers.
Android UI checks cover streaming and Activity recreation; iOS UI checks cover
native provider startup plus explicitly scripted completion and Stop. A
separate Apple generation test runs when its model is available and skips when
unavailable. See [test commands and scope](docs/development.md#validation).

## Continue exploring

- [Native SwiftUI](../ios/README.md): explore a Swift-owned screen and stream handle.
- [Android lab](../android/README.md): try typed objects, local memory and note retrieval.
- [Gradle iOS guide](../../docs/ios-gradle.md): provider packaging and framework requirements.
