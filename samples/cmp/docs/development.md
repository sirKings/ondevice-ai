# Compose Multiplatform example development

This guide covers the repository source example, framework preparation and test
commands. Run commands from the repository root. To install the released SDK in
your own app, use the [KMP quick start](../../../docs/getting-started/kmp.md).

One Kotlin chat screen and controller run on Android and iOS. This example shows
the library's global initialization, cumulative streaming, cancellation and UI
lifecycle ownership without requiring a cloud account or model download.

The iOS application initializes **Apple's actual on-device provider from Kotlin**,
using the SDK's Gradle dependency. The app includes no Swift package or custom
Swift backend. The [Gradle iOS guide](../../../docs/ios-gradle.md) explains the native
packaging and dynamic-framework requirement. The native Gradle adapters are
available in **`0.1.0-alpha2`**; they are not included in the published
`0.1.0-alpha1` artifacts. This source example uses repository project
dependencies; applications installing the SDK use the guide's Maven coordinates.

The Android application uses an explicitly labelled scripted offline provider.
iOS UI tests select that same deterministic fixture with `--sample-scripted`.
It never substitutes scripted output after a real provider fails. The
[Android lab](../../android/README.md) has Firebase Gemini and downloaded-model
workflows; the [native SwiftUI example](../../ios/README.md) is the standalone Swift path.

## Modules and entry points

Open the repository root in Android Studio. The ordinary `:sample-cmp-android`
application depends on `:sample-cmp-shared`. Neither sample module is published
as an SDK artifact.

- [CmpApplication](../androidApp/src/main/kotlin/dev/ondevice/ai/sample/cmp/CmpApplication.kt)
  initializes the library once on Android.
- [MainViewController.kt](../shared/src/iosMain/kotlin/dev/ondevice/ai/sample/cmp/MainViewController.kt)
  initializes it for the Swift iOS host.
- [CmpApp](../shared/src/commonMain/kotlin/dev/ondevice/ai/sample/cmp/CmpApp.kt) and
  [CmpChatController](../shared/src/commonMain/kotlin/dev/ondevice/ai/sample/cmp/CmpChatController.kt)
  are shared by both applications.

The iOS Kotlin entry point initializes the library once:

```kotlin
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.runtime.OnDeviceAi

OnDeviceAi.initialize(AppleProvider.onDevice(), maxOutputTokens = 128)
```

Android's scripted entry point uses:

```kotlin
OnDeviceAi.initialize(ScriptedDemoProvider(), maxOutputTokens = 128)
```

The controller then collects `OnDeviceAi.stream(prompt)` from an
application-owned coroutine scope. The screen displays cumulative snapshots and
commits only a complete response. Stop/background/disposal cancels collection;
another request remains disabled until provider cleanup finishes. Application
state survives screen recreation. Prompts and replies are held in memory only.

Replace Android's `ScriptedDemoProvider()` with a configured provider when
extending the example. Model installation/loading and any remote allowlist are
explicit. The iOS screen checks content-free Apple model availability; unsupported
devices and OS versions are reported as unavailable. The
[runtime guide](../../../runtime/README.md) explains provider ownership and explicit
cloud authorization. This sample does not configure Gemini, PCC, downloaded
models, persistent sessions, structured output or RAG.

At iOS startup, the sample checks status for up to 30 seconds while a cold model
reports `MODEL_NOT_READY`, waiting 500 ms between probes. Other unavailability
reasons return immediately. This sample-only warmup generates no text and retains
the same initialized provider; its deadline leaves an explicit unavailable
message. Cancellation and status failures are preserved.

## Android

Install the Android SDK Platform **37.1** (`platforms;android-37.1`) for Compose
Multiplatform 1.13's Android dependencies, then select **sample-cmp-android** and
run it. The sample keeps `targetSdk = 36` and `minSdk = 26`; the compile SDK does
not raise its minimum supported Android version. AGP 9.3.1 supports the expanded
minor-SDK DSL used by both sample modules. Its package
`dev.ondevice.ai.sample.cmp` is separate from the Android lab application.
Minimum Android version is API 26. The app and its instrumentation have no
Internet permission.

From the repository root:

```sh
./gradlew :sample-cmp-android:assembleDebug
```

The connected UI test task installs the sample application and its test APK.
Use a disposable emulator or test device for automated runs; do not target a
user installation whose saved state must be preserved:

```sh
./gradlew :sample-cmp-android:connectedDebugAndroidTest
```

## iOS

Open [OnDeviceAiCmp.xcodeproj](../iosApp/OnDeviceAiCmp.xcodeproj) and select the shared
**OnDeviceAiCmp** scheme. Choose an ARM64 iOS simulator, or configure your own
development team for a physical device. The application deployment target is
iOS 17. Apple on-device generation needs iOS 26+ and eligible hardware/settings
and ready models. PCC and cloud fallback are not enabled. No Firebase
configuration or managed PCC entitlement is required.

Xcode's **Build Kotlin framework** phase invokes the root Gradle task
`:sample-cmp-shared:embedAndSignAppleFrameworkForXcode`. Set a working `JAVA_HOME`
for your installed JDK if Xcode cannot find Java. The app links one generated
dynamic `CmpSample` framework containing the SDK and shared Compose screen.
The native bridge is carried by the KLIB dependency; no standalone `OnDeviceAI`
framework or app-written Swift backend is added.

For a command-line simulator build without an Xcode-triggered Gradle process:

```sh
./gradlew :sample-cmp-shared:linkDebugFrameworkIosSimulatorArm64
xcodebuild -project samples/cmp/iosApp/OnDeviceAiCmp.xcodeproj \
  -scheme OnDeviceAiCmp -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath build/cmp-ios \
  SKIP_KOTLIN_BUILD=YES ARCHS=arm64 ONLY_ACTIVE_ARCH=YES \
  CODE_SIGNING_ALLOWED=NO build
```

`SKIP_KOTLIN_BUILD=YES` requires the matching framework to have been built first;
the test build phase embeds that app-owned dynamic framework. It does not supply
a stub or skip linking. The Xcode project also supports the
device/release framework paths. Generated frameworks and derived data remain
ignored build outputs.

## Validation

Shared controller tests exercise the real `OnDeviceAi` facade with deterministic
providers: completed streaming, input bounds, safe failures, cancellation before
dispatch, cancelled owners and cleanup that must drain before another request.
These common tests can run on Android host and ARM64 iOS simulator targets:

```sh
./gradlew :sample-cmp-shared:testAndroidHostTest \
  :sample-cmp-shared:iosSimulatorArm64Test \
  :sample-cmp-shared:ktlintCheck :sample-cmp-android:ktlintCheck
```

Android UI tests check full streaming and Activity recreation. The checked-in
Xcode UI tests check default Gradle-linked native provider startup and the shared
screen's deterministic completion and Stop behavior. The two streaming tests
explicitly pass `--sample-scripted`; the Stop case also passes
`--sample-slow-stream`. Tests dismiss the visible first-keyboard iOS
tutorial when it appears on a fresh simulator. A separate native-generation test
uses the real Apple provider when available and explicitly skips when it is
unavailable. The scripted checks establish sample integration; they do not
establish model accuracy or real local/cloud inference. Use the repository's Apple
sample test runner for bounded simulator execution.

The explicit `--sample-slow-stream` fixture emits one preview chunk and waits for
cancellation, so Stop can be tested without racing a finite response. Ordinary
scripted mode still streams the complete response.

The Compose Multiplatform plugin is pinned in the root version catalog, with the
Compose compiler plugin aligned to the repository's Kotlin version. See
[JetBrains compatibility guidance](https://kotlinlang.org/docs/multiplatform/compose-compatibility-and-versioning.html)
and [iOS accessibility/testing support](https://kotlinlang.org/docs/multiplatform/compose-ios-accessibility.html).
