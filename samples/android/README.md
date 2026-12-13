# OnDevice AI Lab for Android

Build a chat interface, turn answers into typed study cards, keep conversations,
and ask questions about local notes—all through the OnDevice AI SDK.

[SDK quick start](../../docs/getting-started/android.md) ·
[See the code](app/src/main/kotlin/dev/ondevice/ai/sample) ·
[Model setup](docs/models.md) · [Tests](docs/testing.md)

## See the lab

<p align="center"><a href="../../docs/media/demos/android-lab.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="../../docs/media/demos/android-lab.png" /><img src="../../docs/media/demos/android-lab.gif" alt="OnDevice AI Android lab showing the labelled scripted workflow" width="260" /></picture></a></p>

[Download the MP4](../../docs/media/demos/android-lab.mp4?raw=true). The recording
shows the **Scripted demo** on an Android emulator: fixed responses through the
real SDK workflow, with no model inference. Real local and Gemini providers are
separate, explicit choices.

## What you can try

- **Stream a chat:** send a prompt, stop a response, and try again after cleanup.
- **Create a study card:** decode a response into a validated Kotlin object.
- **Keep a conversation:** save turns, resume history, and explicitly compress older context.
- **Ask your notes:** index app-owned text, search local embeddings and supply relevant passages to generation.
- **Choose a provider:** explore the system model, import a verified LiteRT/ONNX pack, or configure the Gemini launcher.

The launcher is a small **Firebase Gemini** example. **Advanced examples** opens
the local chat, knowledge and model-management lab. Scripted output is always
labelled; it is not a fallback for a failed real provider.

## Start with global initialization

Open [SampleApplication.kt](app/src/main/kotlin/dev/ondevice/ai/sample/SampleApplication.kt).
Its `onCreate()` registers the launcher's provider once:

```kotlin
val gemini = FirebaseGeminiProvider(firebaseApp = FirebaseApp.initializeApp(this))
OnDeviceAi.initialize(
    provider = gemini,
    maxOutputTokens = 1024,
    policy = preferLocal(allowedCloudProviders = setOf(gemini.descriptor.id)),
)
```

Then [BasicChatController](app/src/main/kotlin/dev/ondevice/ai/sample/BasicChatScreen.kt)
collects `OnDeviceAi.stream(prompt)` in its owned coroutine. The app cancels work
when foreground eligibility is lost and waits for cleanup before another request.
Initialization itself performs no generation.

The user-facing launcher sends prompts to Google's Gemini service when you
choose **Send**. The advanced lab uses instance-owned SDK clients for its local
workflows. See the [complete startup and ownership guide](docs/development.md#start-with-global-initialization).

## Build and run

This sample is the ordinary `:sample-android` module in this SDK checkout, using
direct project dependencies. Sample application classes are excluded from SDK
publication. To add the published library to your own app, use
[Maven Central installation](../../docs/getting-started/android.md).

### Open in Android Studio

1. Open the repository root in Android Studio and let Gradle sync finish.
2. Select **sample-android**, the **demoDebug** variant, and an Android target.
3. Run **OnDevice AI Lab**, then choose **Advanced examples** to explore local workflows.

Requirements: Android API 26+, Android SDK 36 and JDK 17. Host unit tests also
need JDK 25 for the upstream LiteRT-LM AAR. Model eligibility depends on the actual
device and installed assets; the Android version alone does not establish it.

From the repository root:

```sh
./gradlew :sample-android:assembleDemoDebug
```

The app builds without Firebase configuration and shows a setup notice for its
Gemini launcher. Advanced scripted workflows need no cloud configuration or
model weights. [IDE setup, APK installation and device helper](docs/development.md#build-and-run).

## Configure Firebase for the demo

The Firebase project owner registers `dev.ondevice.ai.sample`, supplies the
ignored `app/src/demo/google-services.json`, enables Firebase AI Logic and
registers the installation's App Check debug token. The launcher currently uses
`gemini-3.5-flash-lite`; it needs Internet access. No custom proxy or Gemini API
secret is needed.

Follow the [Firebase and App Check setup](docs/development.md#configure-firebase-for-the-demo),
including service eligibility and use terms. Keep App Check tokens private.
Without configuration, **Send** stays disabled; the launcher does not substitute
a scripted Gemini answer.

## Explore the advanced examples

Open [AdvancedExamplesActivity](app/src/main/kotlin/dev/ondevice/ai/sample/AdvancedExamplesActivity.kt):

- **Chat:** start with **Scripted demo**, then explicitly select a ready system
  model or an imported LiteRT model for actual local generation.
- **Knowledge:** add the example notes, load the search model and choose
  **Index notes**. Search for `How can I repair a flat bicycle tire with a pump?`.
  **Answer from notes** also needs a ready text provider for a real generated answer.
- **Models:** check availability, explicitly request an OS model download, import
  the verified pack, and load or unload the text and search models.

Advanced workflows use `localOnly()` and register only the selected provider.
They do not share the launcher's Gemini configuration. See
[local workflow behavior and limits](docs/models.md#explore-the-advanced-examples).

## Go further

### Optional verified model pack

[Prepare and import the pinned model pack](docs/models.md#optional-verified-model-pack)
for SmolLM2 text generation and MiniLM semantic search. Weights are downloaded
only by an explicit preparation command and remain outside Git and ordinary APKs.

### SDK composition

[Follow the workflow implementation](docs/development.md#sdk-composition) for
`ChatSession`, `StructuredAi`, `OfflineRetriever` and `RagAi`, with source links.

### Resource and data ownership

[Read the ownership guide](docs/development.md#resource-and-data-ownership) before
adapting model budgets, lifecycle cleanup, app-private persistence or backups.

## Tests

The `automation` flavor is an isolated, offline test host with separate app data.
It never instruments the user-facing demo. [Recorded device results and the full
test guide](docs/testing.md) distinguish deterministic UI checks from actual model execution.

```sh
./gradlew :sample-android:testAutomationDebugUnitTest :sample-android:ktlintCheck
python3 -m unittest discover -s samples/android -p 'test_*.py'
```

### Optional larger-model experiment

[Try the Qwen profile](docs/testing.md#optional-larger-model-experiment) for the
separate hands-on app and real-model acceptance harness.

### Optional reliability suites

[Run integrity, concurrency and recovery suites](docs/testing.md#optional-reliability-suites)
only after preparing the model pack and selecting the owned test host. The guide
preserves installation/data-protection checks, cleanup ownership and evidence scope.

[All examples](../README.md) · [Native SwiftUI](../ios/README.md) ·
[Compose Multiplatform](../cmp/README.md) · [SDK documentation](../../README.md)
