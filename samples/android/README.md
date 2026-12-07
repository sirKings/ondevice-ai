# OnDevice AI Lab for Android

A runnable example of the library's public APIs and the application used by its
sample UI and real-model acceptance tests. Start with a small Firebase Gemini
streaming example, then open the advanced workflows for persistence, structured
output, and local retrieval.

This is the `:sample-android` application module in the repository's root Gradle
build. Its sample classes are not published in the library artifacts. Separate
[native iOS](../ios/README.md) and [Compose Multiplatform](../cmp/README.md)
samples demonstrate other UI integrations.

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

The launcher [MainActivity](app/src/main/kotlin/dev/ondevice/ai/sample/MainActivity.kt)
streams through the global API. Its
[SampleApplication](app/src/main/kotlin/dev/ondevice/ai/sample/SampleApplication.kt)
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
[runtime guide](../../runtime/README.md) for configuration ownership and the
[Firebase adapter guide](../../adapter-gemini-firebase/README.md) for its contract.

### Configure Firebase for the demo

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

## Explore the advanced examples

Choose **Advanced examples** from the basic screen to open
[AdvancedExamplesActivity](app/src/main/kotlin/dev/ondevice/ai/sample/AdvancedExamplesActivity.kt).
This screen keeps the three-tab lab and its app controller. Its SDK workflows
remain instance-owned and demonstrate the more configurable `HybridAi`, sessions,
structured generation, and retrieval APIs alongside the simple global entry point.

**Chat** starts in **Scripted demo**. Send a short message, stop a stream, create
a typed study card, or compress older turns after building a conversation. Demo
responses are fixed and explicitly labelled; they are useful for learning the
flow and checking UI behavior. Each text backend has its own saved conversation.

For real text generation, choose **Android system model** or **Imported LiteRT
model**. Only the selected provider is registered for each operation. Requests
use the SDK's `localOnly()` policy; a failed real provider does not switch to the
scripted provider. These advanced workflows register no cloud provider and do
not share the launcher's Gemini registration. No Apple Private Cloud Compute
route is configured in this sample.

**Knowledge** saves local notes and offers four idempotent example notes. Import
the model pack, load the search model, add examples, and select **Index notes**.
Try searching for `How can I repair a flat bicycle tire with a pump?`. Search
runs local MiniLM embeddings and SQLite cosine ranking. **Answer from notes**
also needs a loaded real text model or an available system model to generate a
real answer. The scripted backend keeps its fixed response when selected.
Listed passages show context supplied to generation; they do not certify every
claim in the answer.

**Models** exposes system availability, the explicit system download action,
verified model import, individual text/search loads, and unloading. Availability
is reported from the actual system API and may be unavailable on a supported
Android version. Checking status does not request a model download. The system
download button explicitly asks the OS-managed service to download a model;
eligibility and completion remain controlled by that service.

The imported search profile currently accepts ASCII text only. The example
limits notes to 32 entries, 100-character titles, and 4,096-character bodies,
with a 512 KiB serialized notebook cap. Rejected saves preserve existing notes.
The small-model profile uses a 2,048-token context, requests at most 128 output
tokens, and uses conservative 128-code-point retrieval chunks with 16-code-point
overlap. LiteRT currently uses a conservative rendered UTF-8 byte estimate for
token admission, so usable prompt space can be smaller than the nominal context.
Keep prompts short. A successful structured response or completed RAG
stream establishes format and lifecycle behavior; model factual accuracy needs
separate evaluation.

## Optional verified model pack

Ordinary app builds, unit tests, and scripted UI tests do not download or bundle
model weights. The main APK contains a trusted
[model catalog](app/src/main/assets/model-catalog.json). Run the host preparation
tool explicitly to download the pinned files and produce an approximately
223 MiB pack (233,467,647 bytes of assets):

```sh
python3 samples/android/prepare_demo_pack.py
```

The standard-library-only tool follows HTTPS redirects, uses full immutable
repository revisions, bounds file reads, and checks every size and SHA-256.
Verified files are cached under `samples/android/build/assets`; repeated runs
verify and reuse the cache. It atomically writes a deterministic, uncompressed
ZIP at `samples/android/build/demo-models-v1.zip`. Both directories are ignored
by Git. The ZIP contains exactly:

```text
text/model.litertlm
text/MODEL_CARD.md
search/model.onnx
search/vocab.txt
search/MODEL_CARD.md
```

To prepare without network access, supply an existing directory with those same
relative names. Files still undergo the full pinned checks:

```sh
python3 samples/android/prepare_demo_pack.py \
  --source-dir /absolute/path/to/model-pack-files
```

The catalog pins these upstream Apache-2.0 model profiles and preserves their
model cards:

- [SmolLM2-135M-Instruct LiteRT conversion](https://huggingface.co/litert-community/SmolLM2-135M-Instruct/tree/f7e76881373410af03873a1d92e939495ba98f7b),
  revision `f7e76881373410af03873a1d92e939495ba98f7b`, for LiteRT-LM 0.20.0.
  Model card: 1,095 bytes, SHA-256
  `d6ea9850215b2af2856c65050c5bb37dba69d98f21f4a64e6e66c1586345d35c`.
- [all-MiniLM-L6-v2](https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/tree/1110a243fdf4706b3f48f1d95db1a4f5529b4d41),
  revision `1110a243fdf4706b3f48f1d95db1a4f5529b4d41`, for ONNX Runtime 1.24.3.
  The search profile has 384 dimensions, a 30,522-entry WordPiece vocabulary,
  and a maximum sequence of 256 tokens. Model card: 10,502 bytes, SHA-256
  `dcd602d2fd35c203a247304a06fec6654a12f7941b739f9221a064fe8dc3b7f0`.

Complete model/vocabulary checksums and source paths are in the catalog. Review
the included model cards and upstream terms when redistributing weights.

Transfer the ZIP to a location available in the phone's document picker. In
**Models**, choose **Import demo pack** and select it. Import unloads existing
native models, validates the archive's bounded closed inventory, and stages and
hashes every file before publication. The imported ZIP cannot change the trusted
catalog or execution profile. File verification runs again before native model
loading. Invalid archives leave previously verified installed files intact.

Import needs temporary room for the archive and extracted files, approximately
467 MB, in addition to any previously installed pack. A privately staged inbox
archive adds another approximately 233 MB until import succeeds. Imported files
remain private to that app ID. Load the text/search models explicitly after
import; importing alone does not start inference.

For a development device, the helper can instead install/update the demo and
stage the verified ZIP in its private import inbox:

```sh
python3 samples/android/sample_device.py --serial DEVICE_SERIAL install \
  --model-pack samples/android/build/demo-models-v1.zip
```

The helper verifies the pinned ZIP before transfer and its SHA-256 after staging.
Choose **Import prepared inbox pack** in **Models**, then load the desired model. The ZIP
is removed from the inbox only after successful import. This route uses `run-as`
against the debug application, so no broad external-storage access is needed.

## SDK composition

[DefaultSampleRuntime](app/src/main/kotlin/dev/ondevice/ai/sample/DefaultSampleRuntime.kt)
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

[AndroidSamplePlatform](app/src/main/kotlin/dev/ondevice/ai/sample/AndroidSamplePlatform.kt)
owns ML Kit, LiteRT, and ONNX provider instances and model verification.
[SampleApplication](app/src/main/kotlin/dev/ondevice/ai/sample/SampleApplication.kt)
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

## Tests

The [global initialization receipt](results/pixel-8-global-init-2026-12-06.md)
records ten passing Pixel checks for the basic launcher and advanced examples,
plus the cross-platform initialization tests.

The first [Pixel 8 acceptance receipt](results/pixel-8-android17-2026-12-06.md)
records the earlier eight-check suite, including genuine downloaded-model
workflows and an unavailable system-model observation. It predates the two basic
global chat UI tests.

Run unit tests and Kotlin style checks from the repository root:

```sh
./gradlew :sample-android:testAutomationDebugUnitTest :sample-android:ktlintCheck
python3 -m unittest discover -s samples/android -p 'test_*.py'
```

Unit tests cover the scripted provider, SDK workflow orchestration, controller
cancellation/foreground behavior, and verified pack installation. Python tests
use tiny offline fixtures for preparation integrity, HTTPS policy, cache reuse,
path handling, and deterministic ZIP output. They do not require model weights.

Instrumentation is restricted to the `automation` flavor,
`dev.ondevice.ai.sample.testhost`. Its test APK is
`dev.ondevice.ai.sample.testhost.test`. The normal `demo` application uses
`dev.ondevice.ai.sample` and keeps separate app data. The test runner rejects the
user application as an instrumentation target.

Build the isolated host and its default, weight-free UI test APK:

```sh
./gradlew \
  :sample-android:assembleAutomationDebug :sample-android:assembleAutomationDebugAndroidTest
```

The default UI suite exercises the basic global chat screen using the
automation flavor's scripted provider, plus advanced scripted streaming and persisted history,
cancellation, typed study cards, saved notes, and activity recreation. Real-model
acceptance is opt-in: it imports the prepared pack through the app, uses actual
local inference and retrieval, checks release behavior, and observes genuine
system-model readiness without requesting a download. System unavailability is
reported separately from successful system generation. Device observations do
not establish general model quality or a portable performance bound.

Run the default six UI tests on one unlocked, foreground-capable device:

```sh
python3 samples/android/sample_device.py --serial DEVICE_SERIAL test
```

The isolated test window keeps the screen awake while visible. It does not
unlock the phone or change device lock or screen-timeout settings.

Run all ten tests, including four real-model acceptance phases, with a pack
prepared explicitly beforehand:

```sh
python3 samples/android/sample_device.py --serial DEVICE_SERIAL test \
  --with-models --model-pack samples/android/build/demo-models-v1.zip
```

### Optional larger-model experiment

The separate [Qwen2.5-1.5B-Instruct guide](../../validation/text-models/README.md)
downloads and verifies a pinned 1.60 GB INT8 LiteRT model. Its runner transfers
the weights into the isolated test host and selects one real inference method
covering streaming, native typed JSON, cancellation, reload and release. It uses
`-PsampleLargerModelTests=true -PsampleModelTests=false`; the two model test
profiles cannot be enabled together. Weights stay outside Git and the APK.
This experiment preserves the ordinary SmolLM2 catalog and import limits.
For hands-on prompts, the separate **OnDevice AI Qwen** (`qwenDebug`) variant
stays installed with its verified model. Follow the
[manual install guide](../../validation/text-models/README.md#try-the-model-yourself).
Its global SDK initialization is in
[QwenSampleApplication](app/src/qwen/kotlin/dev/ondevice/ai/sample/QwenSampleApplication.kt).

### Optional reliability suites

Select `--suite integrity`, `--suite concurrency`, `--suite recovery`, or
`--suite reliability` to run the additional Android acceptance methods. Every
nonstandard suite requires both `--with-models` and a previously prepared
`--model-pack`. These selections run their own methods instead of the standard
six UI checks and four model phases. For example:

```sh
python3 samples/android/sample_device.py --serial DEVICE_SERIAL test \
  --suite reliability --with-models \
  --model-pack samples/android/build/demo-models-v1.zip \
  --output NEW_RELIABILITY_RESULT_DIRECTORY
```

- `integrity` runs [one method](app/src/modelAcceptance/kotlin/dev/ondevice/ai/sample/SampleModelIntegrityAcceptanceTest.kt)
  with eight rejected-import cases: corrupt ZIP
  directory, truncated archive, extra entry, traversal entry, asset digest
  mismatch, cancelled archive copy, archive write failure, and extracted-asset
  write failure. Each case verifies all five installed asset hashes, removal of
  staging files, subsequent real LiteRT generation, and resource release. The
  two write failures are injected after partial writes in private test files;
  the report records `actualDiskFullTested=false`. After each write failure clears,
  a valid import through the same installer must succeed, with all five verified
  assets and no staging entries, before real generation. It measures the total
  private file inventory, including runtime auxiliary files. The private test
  workspace must be removed. No device storage is filled.
- `concurrency` runs [one method](app/src/modelAcceptance/kotlin/dev/ondevice/ai/sample/SampleConcurrencyAcceptanceTest.kt)
  with real LiteRT and ONNX owners sharing an
  admission budget. It checks repeated loads, rejection before an extra native
  load, cancellation while queued, cancellation after actual visible output,
  native terminal acknowledgement, surviving independent requests, reuse, and
  unloading. Native operations are serialized. Reservation values are estimates;
  this does not simulate an OS out-of-memory event or establish peak memory.
- `recovery` runs [two separately selected methods](app/src/modelAcceptance/kotlin/dev/ondevice/ai/sample/SampleProcessRecoveryAcceptanceTest.kt).
  The seed persists a complete
  real conversation, notes and SQLite vectors, cancels a real partial preview,
  and saves an atomic oracle. After validating the seed receipt, the runner
  force-stops only its owned `dev.ondevice.ai.sample.testhost` process, preserving
  its APKs and data between invocations. Resume requires different observed
  process IDs and process nonce hashes, with the same fresh attempt hash in both
  receipts. It checks unchanged complete history, note-file and SQLite/index
  hashes and versions, searches without reindexing, and completes another real
  generation. This is process restart, not device reboot or interrupted SQLite
  commit recovery. The test calls the same sample runtime with dedicated model,
  Android SQLite and atomic note stores. Its activity only owns a visible test
  window; these assertions do not establish UI lifecycle behavior.
- `reliability` runs all four methods above: one integrity method, one concurrency
  method, and the two recovery methods. Their reports are `integrity.json`,
  `concurrency.json`, `recovery-seed.json`, and `recovery-resume.json`.

These suites use synthetic data in the isolated automation app. They do not
modify the personal demo app or establish equivalent iOS coverage. A suite's
presence is a harness inventory; consult the
[device execution report](../../validation/device/results/2026-12-07/README.md)
for recorded physical outcomes and unresolved release criteria.

The helper builds the appropriate APKs, requires exactly the expected test count,
and records reports under ignored `samples/android/build/device-results`. It
rejects pre-existing automation/test packages, so it never takes ownership of
someone else's installed test data. On completion or failure it stops and
removes only the isolated packages it installed; the user-facing demo stays
untouched. `--output NEW_DIRECTORY` selects a new result directory. Build once
and use `--skip-build` for a deliberate rerun of existing APKs. Both commands
accept `--abi arm64-v8a` or `--abi x86_64`; global `--adb` and `--aapt` options
override Android tool locations. Check `--help` for the full CLI.

If an install reply is lost or ambiguous, the runner preserves any resulting
installation and reports the affected package. Matching APK bytes do not prove
that this invocation owns its data. Automatic cleanup requires a confirmed
successful installation; uncertain packages are left untouched.

Give one runner exclusive use of the two isolated package IDs for the duration
of a run; do not concurrently install or instrument those packages from another tool.
