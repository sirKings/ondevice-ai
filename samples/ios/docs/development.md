# SwiftUI example development

This guide covers the repository source example, framework preparation and test
commands. Run commands from the repository root. To install the released SDK in
your own app, use the [Swift quick start](../../../docs/getting-started/swift.md).

A small SwiftUI app using the library's global API with Apple's on-device
Foundation Models provider. Open this example in Xcode; the
[Compose Multiplatform example](../../cmp/README.md) is the shared Kotlin UI option.

## Build and run

Use the repository's pinned Kotlin toolchain and Xcode 27 SDK. From the repository
root, prepare the local Swift package and its aggregate Kotlin framework:

```sh
python3 apple/scripts/prepare-onnx.py
./gradlew :apple-bindings:syncAppleFramework
open samples/ios/OnDeviceAiIos.xcodeproj
```

Select the **OnDeviceAiIos** scheme and an iPhone simulator or device. Choose your
own signing team for a physical device; the repository contains no signing
credentials or managed entitlements. The package references `../../apple` and
uses its `OnDeviceAIApple` product. Generated frameworks stay outside Git.

Xcode consumes the prebuilt **Debug Kotlin XCFramework**. Rerun the sync task
after changing SDK sources. A Swift Release build still links that debug Kotlin
artifact; it does not establish production packaging or release performance.
See the [Apple distribution notes](../../../apple/README.md#prepare-the-local-bridge-and-sdks).
Physical-device signing may also require your own unique bundle identifier.

The app supports iOS 17+. Actual local generation needs iOS 26+, eligible
hardware/language/region, and Apple Intelligence enabled with its model ready.
The example does not request an OS model download. A simulator build establishes
UI and integration behavior, not successful Foundation Models generation.

## Initialization is at the app entry point

[OnDeviceAiIosApp.swift](../OnDeviceAiIos/OnDeviceAiIosApp.swift) registers the provider
once, before creating the screen:

```swift
let provider = AppleProviders.onDevice()
OnDeviceAi.shared.initialize(
    provider: provider,
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

Kotlin default arguments are explicit at the Objective-C/Swift boundary. The
underlying Kotlin integration is still `OnDeviceAi.initialize(provider)`.
Initialization performs no model generation. This app authorizes local inference
only; Gemini and Apple Private Cloud Compute are not configured.

[ChatModel](../OnDeviceAiIos/ChatModel.swift) uses `AppleAiStream`, a thin Swift callback
bridge over `OnDeviceAi.stream`. Snapshots replace the current response. **Stop**,
leaving the foreground, or removing the screen cancels its request. **Send** stays
disabled until `onFinished` confirms the Kotlin collector has drained. Cancelled
or failed previews are cleared. The app
does not rely on Swift `Task.cancel()` to cancel a raw Kotlin `Flow`.

The app keeps no chat history, sends no telemetry, and displays static notices
instead of raw provider exceptions. Output may be inaccurate.

## Explicit offline UI mode

For a debug build, add `--scripted` in **Edit Scheme → Run → Arguments**. The screen
clearly labels its fixed response as **Scripted offline example**. It runs through
the actual global API and callback bridge but uses no model or network. It is
never selected as a fallback when Apple Intelligence is unavailable.

Automated tests use `--scripted-slow` with `--scripted` to make cancellation
observable, and `--unavailable` for a deterministic routing-failure fixture.
Release builds ignore these fixture-selection arguments.

## Tests

The checked-in scheme includes eight unit tests for request ownership, prompt
validation, cancellation drain, safe notices and explicit fixture selection.
Four UI tests exercise scripted completion, explicit stop, foreground loss and
an unavailable-provider notice without scripted fallback.

Run on an installed simulator, substituting its name if needed:

```sh
xcodebuild -project samples/ios/OnDeviceAiIos.xcodeproj \
  -scheme OnDeviceAiIos \
  -destination 'platform=iOS Simulator,name=iPhone 17' \
  -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO test
```

These deterministic checks require no account, cloud credentials or model
weights. They do not claim real-device Foundation Models or PCC acceptance.

Alternatively, `samples/scripts/test-apple-samples.sh native` creates, tests on,
and removes its own iOS 27+ simulator after the framework has been prepared. Run
it without an argument to test both Apple sample applications; prepare the CMP
framework first using the [CMP guide](../../cmp/README.md#ios). Each test command is
bounded, and result bundles remain under the ignored `build/apple-sample-tests`.
