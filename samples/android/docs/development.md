# Android development and configuration

All commands below run from the repository root. This is the SDK source example;
for installation in your own application, use the [published Android quick start](../../../docs/getting-started/android.md).

## Build and run

Install Android SDK 36, JDK 17, and JDK 25. JDK 17 is the Kotlin/Java compiler
toolchain; host tests need JDK 25 to load the upstream LiteRT-LM AAR. Android
Studio's bundled runtime is usable when it is JDK 25. The application supports
Android API 26 and above, compiles and targets API 36, and packages `arm64-v8a`
and `x86_64` native libraries by default.

From the repository root on macOS, adapt these paths to your installations:

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
export JDK25_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"

./gradlew :sample-android:assembleDemoDebug
```

### Open in Android Studio

Open the repository root to see both the SDK modules and the sample application:

1. Choose **File → Open** and select the `ondevice-ai` repository directory.
   If that project is already open, keep the current window.
2. Let Gradle sync finish, or choose **File → Sync Project with Gradle Files**
   after updating the checkout. Use the repository's Gradle wrapper.
3. Select `demoDebug` for `sample-android` in **Build Variants**.
4. In the **Android** view, expand `sample-android` and its Kotlin/Java sources to find
   `dev.ondevice.ai.sample`, including `MainActivity` and `SampleScreen`.
   Select the `sample-android` run configuration to launch **OnDevice AI Lab**.

The sample uses direct project dependencies on the SDK modules.
For a direct filesystem view, switch the Project pane from
**Android** to **Project** and navigate to
`samples/android/app/src/main/kotlin/dev/ondevice/ai/sample`.

Alternatively, install the APK from the repository root using an explicit device
selector:

```sh
"$ANDROID_HOME/platform-tools/adb" devices -l
"$ANDROID_HOME/platform-tools/adb" -s DEVICE_SERIAL install -r \
  samples/android/app/build/outputs/apk/demo/debug/sample-android-demo-debug.apk
"$ANDROID_HOME/platform-tools/adb" -s DEVICE_SERIAL shell am start \
  -n dev.ondevice.ai.sample/.MainActivity
```

`-PsampleAbi=arm64-v8a` limits a build to an ARM64 phone; `x86_64` is also
supported. The build uses the repository SDK sources directly, so no local
Maven publication is required.

The host helper can build and install the same user-facing app on one selected
device. It updates the demo package with `install -r`, preserving its data, and
leaves the app installed:

```sh
python3 samples/android/sample_device.py --serial DEVICE_SERIAL install
```

The helper does not download model weights. Gradle may fetch build dependencies.


## Start with global initialization

The launcher [MainActivity](../app/src/main/kotlin/dev/ondevice/ai/sample/MainActivity.kt)
streams through the global API. Its
[SampleApplication](../app/src/main/kotlin/dev/ondevice/ai/sample/SampleApplication.kt)
registers one Firebase Gemini provider with explicit remote authorization:

```kotlin
val gemini = FirebaseGeminiProvider(firebaseApp = FirebaseApp.initializeApp(this))
OnDeviceAi.initialize(
    gemini,
    policy = preferLocal(allowedCloudProviders = setOf(gemini.descriptor.id)),
    maxOutputTokens = 1024,
)

// Inside a caller-owned coroutine:
OnDeviceAi.stream("Say hello").collect { event ->
    if (event is InferenceEvent.TextUpdated) preview = event.text
}
```

The configured cloud model is `gemini-3.5-flash-lite`. The screen has no database
or local-model setup requirement. It sends the prompt to Google's managed
Firebase/Gemini backend when you choose **Send**; it does not run the model on
the phone. No custom application proxy or Gemini API secret is needed.

The sample owns its provider and cancels active work when the screen loses the
foreground. Initialization performs no generation. Use the
[runtime guide](../../../runtime/README.md) for configuration ownership and the
[Firebase adapter guide](../../../adapter-gemini-firebase/README.md) for its contract.


## Configure Firebase for the demo

The Firebase project owner supplies the configuration and completes service
registration. Building the repository and running isolated tests need no cloud
account configuration.

1. In the existing Firebase project, register the Android application
   `dev.ondevice.ai.sample` and enable Firebase AI Logic with its Gemini backend.
2. Place that app's configuration at
   `samples/android/app/src/demo/google-services.json`. This filename is ignored
   by Git. It contains Firebase project/app identifiers and a Firebase API key;
   it is not a Google Gemini API secret. Do not replace it with an AI Studio key.
3. For local debug execution, the project owner registers the private App Check
   debug token produced for that installation. Follow the official
   [App Check debug setup](https://firebase.google.com/docs/ai-logic/app-check).
   Keep the token and debug build private; do not paste tokens into issues,
   repository files, or test reports. Production uses Play Integrity attestation.
4. Sync and run `demoDebug`. The example uses Firebase BoM `35.2.0` and Firebase
   AI Logic `18.2.0`.

Without the configuration file, the demo still builds but **Send** is disabled
with a setup notice. There is no scripted fallback. A configured project and
registered App Check installation are required before live Gemini validation;
offline tests establish no cloud-service availability or response quality.

The project operator must meet the selected service's
[eligibility and use terms](https://aistudio.google.com/docs/terms), including its
age requirements and UK distribution conditions. This example does not create
accounts, enable billing, or bypass service restrictions.


## SDK composition

[DefaultSampleRuntime](../app/src/main/kotlin/dev/ondevice/ai/sample/DefaultSampleRuntime.kt)
shows the workflow code. It creates a `ChatSession` for each backend, resumes
saved history, uses `LocalSessionCompressor` for explicit compression, and
combines `OfflineRetriever` with `RagAi` for note answers.

For example, with an already created or resumed session, streaming uses the
public coroutine API:

```kotlin
session.stream("Explain on-device AI in one sentence.").collect { event ->
    when (event) {
        is ChatEvent.TextUpdated -> preview = event.text
        is ChatEvent.Completed -> refreshSavedConversation()
        is ChatEvent.Failed -> showFailure(event.error)
        else -> Unit
    }
}
```

`TextUpdated` is the complete current text, so the example replaces the preview.
The saved conversation refreshes after a completed canonical turn. A failure or
cancelled partial response is not presented as a committed turn.

Typed output uses the same selected public provider:

```kotlin
@Serializable
data class StudyCard(
    val question: String,
    val answer: String,
    val tags: List<String> = emptyList(),
)

val result = StructuredAi(listOf(localProvider)).generate<StudyCard>(
    "Create a concise study card about the Moon.",
    options = StructuredGenerationOptions(
        mode = StructuredGenerationMode.NATIVE_REQUIRED,
        maxOutputTokens = 128,
        maxCorrectionAttempts = 0,
    ),
)
```

The app requests native constraints for the downloaded LiteRT provider and
validated prompt output for system/scripted providers. It does not silently
change the requested constraint mode when native generation fails. Inspect
`StructuredResult` before using its decoded value.

[AndroidSamplePlatform](../app/src/main/kotlin/dev/ondevice/ai/sample/AndroidSamplePlatform.kt)
owns ML Kit, LiteRT, and ONNX provider instances and model verification.
[SampleApplication](../app/src/main/kotlin/dev/ondevice/ai/sample/SampleApplication.kt)
initializes separate SQLDelight session and vector databases, a private JSON
note store, and shared local resources. The sample controller serializes UI
actions on its application-owned scope; tests call that same controller.


## Resource and data ownership

The shared `LocalInferenceResources` budget is 768 MiB: estimated 512 MiB for
text and 256 MiB for search, with serialized execution. These are admission
estimates, not measured peak RSS or an OS memory cap. Actual process memory also
includes model mappings, native runtime overhead, Compose, and databases.

Foreground loss cancels active work, waits for owned work to drain, and releases
models. This includes pausing for rotation or the document picker. Returning to
the app requires loading imported native models again. **Stop** waits for
cancellation cleanup before accepting another operation. A complete turn can win
a race with Stop; partial previews are not saved as complete turns. Native
cleanup must finish before reservations are released.

Chat turns and summaries use `sample-chats.db`, vectors use
`sample-vectors.db`, and note sources use `sample-notes.json`. They are app-private
SQLite/JSON data, with application backup disabled and no additional database
encryption supplied by this example. Clearing one chat affects the selected
backend's history. Native unloading retains installed models and saved data.

The `demo` app has `INTERNET` permission for the Firebase Gemini launcher. Its
advanced local workflows configure no remote destination. The isolated
`automation` app and its instrumentation APK have no `INTERNET` permission;
Firebase auto-initialization is disabled there and its basic launcher uses
explicitly labelled scripted output. No SDK telemetry export is configured.
Host-side model preparation and the explicit OS-managed model download are
separate actions that may use the network.
