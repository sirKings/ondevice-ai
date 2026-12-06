# Compose Multiplatform sample

One Kotlin chat screen and controller run on Android and iOS. This example shows
the library's global initialization, cumulative streaming, cancellation and UI
lifecycle ownership without requiring a cloud account or model download.

The provider is an **explicitly labelled scripted offline demo**. It returns the
same fixed response to every prompt. No language model runs, no network is used,
and it never substitutes its output for a failed real provider. For actual Apple
Foundation Models inference, use the [native iOS example](../ios/README.md); the
[Android example](../android/README.md) includes Firebase Gemini and advanced local
model workflows.

## Modules and entry points

Open the repository root in Android Studio. The ordinary `:sample-cmp-android`
application depends on `:sample-cmp-shared`. Neither sample module is published
as an SDK artifact.

- [CmpApplication](androidApp/src/main/kotlin/dev/ondevice/ai/sample/cmp/CmpApplication.kt)
  initializes the library once on Android.
- [MainViewController.kt](shared/src/iosMain/kotlin/dev/ondevice/ai/sample/cmp/MainViewController.kt)
  initializes it for the Swift iOS host.
- [CmpApp](shared/src/commonMain/kotlin/dev/ondevice/ai/sample/cmp/CmpApp.kt) and
  [CmpChatController](shared/src/commonMain/kotlin/dev/ondevice/ai/sample/cmp/CmpChatController.kt)
  are shared by both applications.

The initialization in both platform entry points is deliberately small:

```kotlin
OnDeviceAi.initialize(ScriptedDemoProvider(), maxOutputTokens = 128)
```

The controller then collects `OnDeviceAi.stream(prompt)` from an
application-owned coroutine scope. The screen displays cumulative snapshots and
commits only a complete response. Stop/background/disposal cancels collection;
another request remains disabled until provider cleanup finishes. Application
state survives screen recreation. Prompts and replies are held in memory only.

Replace `ScriptedDemoProvider()` at initialization with an application-owned real
provider when extending the example. Configure that adapter's native backend,
model availability/loading and any remote allowlist separately. The
[runtime guide](../../runtime/README.md) explains provider ownership and explicit
cloud authorization. This sample does not configure Gemini, PCC, downloaded
models, persistent sessions, structured output or RAG.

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

Open [OnDeviceAiCmp.xcodeproj](iosApp/OnDeviceAiCmp.xcodeproj) and select the shared
**OnDeviceAiCmp** scheme. Choose an ARM64 iOS simulator, or configure your own
development team for a physical device. Minimum iOS version is 17. No Apple
Intelligence entitlement or Firebase configuration is needed for this scripted
sample.

Xcode's **Build Kotlin framework** phase invokes the root Gradle task
`:sample-cmp-shared:embedAndSignAppleFrameworkForXcode`. Set a working `JAVA_HOME`
for your installed JDK if Xcode cannot find Java. The app links one generated
static `CmpSample` framework containing the SDK and shared Compose screen. It
does not link the standalone `OnDeviceAI` companion framework alongside it.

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
it does not supply a stub or skip linking. The Xcode project also supports the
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
Xcode UI tests check the shared screen's completion and Stop behavior using
Compose accessibility/test identifiers. The Stop test launches an explicitly
slower scripted fixture with `--sample-slow-stream`; ordinary execution keeps
the normal response cadence. Tests dismiss the visible first-keyboard iOS
tutorial when it appears on a fresh simulator. These establish sample integration,
not model accuracy or real local/cloud inference. Use the repository's Apple
sample test runner for bounded simulator execution.

The Compose Multiplatform plugin is pinned in the root version catalog, with the
Compose compiler plugin aligned to the repository's Kotlin version. See
[JetBrains compatibility guidance](https://kotlinlang.org/docs/multiplatform/compose-compatibility-and-versioning.html)
and [iOS accessibility/testing support](https://kotlinlang.org/docs/multiplatform/compose-ios-accessibility.html).
