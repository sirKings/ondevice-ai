# SwiftUI chat example

See how a native Swift app uses OnDevice AI to stream a reply, stop a request and
recover safely when the model is unavailable. The default provider is Apple's
on-device Foundation Models; an explicit scripted mode makes the UI easy to try
without a model or account.

<p align="center"><a href="../../docs/media/demos/swiftui-chat.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="../../docs/media/demos/swiftui-chat.png" /><img src="../../docs/media/demos/swiftui-chat.gif" alt="SwiftUI chat and request controls" width="260" /></picture></a></p>

[Download the walkthrough · MP4](../../docs/media/demos/swiftui-chat.mp4?raw=true).
Recorded with real Apple on-device generation in an iOS 27.2 iPhone 17 Pro
simulator. This demonstrates the source example's local provider and stream;
it does not establish physical-device or Private Cloud Compute behavior.

[Install the SDK with SwiftPM](../../docs/getting-started/swift.md) ·
[Explore all examples](../README.md) · [Development and tests](docs/development.md)

## What to try

- Send a short prompt and watch cumulative response text arrive.
- Select **Stop**, then send another prompt after cancellation finishes.
- Background the app during a request and check that work stops.
- Try an unavailable device and inspect the static, actionable notice.

This app holds no chat history, sends no telemetry and uses local-only routing.
Gemini and Private Cloud Compute are not configured in this bundled example.
Model output may be inaccurate.

## Initialization is at the app entry point

[OnDeviceAiIosApp.swift](OnDeviceAiIos/OnDeviceAiIosApp.swift) registers the
provider once, before creating the screen:

```swift
let provider = AppleProviders.onDevice()
OnDeviceAi.shared.initialize(
    provider: provider,
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

[ChatModel.swift](OnDeviceAiIos/ChatModel.swift) owns an `AppleAiStream` and its
cancellation handle. **Send** remains disabled until `onFinished` confirms that
the Kotlin collector has drained. Cancelled or failed previews are cleared.
Use this ownership pattern when adapting the example to your application.

## Build and run

This is the **SDK source example**: its Xcode project uses the repository's local
`apple` package. Applications installing the library use the
[published SwiftPM quick start](../../docs/getting-started/swift.md).

With the pinned Kotlin toolchain and Xcode 27 SDK, run from the repository root:

```sh
python3 apple/scripts/prepare-onnx.py
./gradlew :apple-bindings:syncAppleFramework
open samples/ios/OnDeviceAiIos.xcodeproj
```

Select **OnDeviceAiIos**, choose an ARM64 simulator or your signed device, then
run. For a first walkthrough without a model, use the debug mode below. The
[development guide](docs/development.md#build-and-run) explains framework updates,
device signing and which debug artifacts the source example uses.

The app runs on iOS 17+. Actual Apple inference needs iOS 26+, eligible hardware,
language and region, and a ready Apple Intelligence model. The example does not
request an OS model download. A successful simulator build alone does not
establish model availability.

## Explicit offline UI mode

In a debug build, open **Edit Scheme → Run → Arguments** and add `--scripted`.
The screen says **Scripted offline example** and uses fixed text without model
or network calls. It passes through the real SDK stream and cancellation bridge.
It is never an automatic fallback for an unavailable Apple model.

## Tests

The scheme includes request-state unit tests and UI checks for completion,
cancellation, foreground loss and unavailable-provider notices. These use
explicit fixtures; they do not establish real-device model or PCC acceptance.
See [test commands and fixture options](docs/development.md#tests).

## Continue exploring

- [Compose Multiplatform](../cmp/README.md): share the UI and controller in Kotlin.
- [Android lab](../android/README.md): explore typed output, local sessions and retrieval.
- [SwiftPM integration](../../docs/getting-started/swift.md): add the SDK to your own app.
