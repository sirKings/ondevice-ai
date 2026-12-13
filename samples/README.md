# Build something with OnDevice AI

Explore the SDK through three UI integrations: an Android feature lab, a native
SwiftUI chat, and a Compose Multiplatform app with a shared Kotlin controller.
Each example makes initialization, provider choice and request cancellation
visible in application code.

[Install the library in your own app](../README.md#quick-start) ·
[Android example](android/README.md) · [SwiftUI example](ios/README.md) ·
[Compose Multiplatform example](cmp/README.md)

## See the examples

Animated walkthroughs appear below; select one to download its MP4. These are captures of
the actual source examples; the provider mode and capture environment are
recorded in the [media notes](../docs/media/README.md).

| Android feature lab | Native SwiftUI chat | Compose Multiplatform |
| --- | --- | --- |
| <a href="../docs/media/demos/android-lab.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="../docs/media/demos/android-lab.png" /><img src="../docs/media/demos/android-lab.gif" alt="Android sample: explicitly scripted chat and typed output" width="210" /></picture></a> | <a href="../docs/media/demos/swiftui-chat.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="../docs/media/demos/swiftui-chat.png" /><img src="../docs/media/demos/swiftui-chat.gif" alt="SwiftUI: real Apple on-device response in an iOS simulator" width="210" /></picture></a> | <a href="../docs/media/demos/cmp-chat.mp4?raw=true"><picture><source media="(prefers-reduced-motion: reduce)" srcset="../docs/media/demos/cmp-chat.png" /><img src="../docs/media/demos/cmp-chat.gif" alt="Compose: real Apple on-device response through shared Kotlin on iOS" width="210" /></picture></a> |
| [Open the Android guide →](android/README.md) | [Open the SwiftUI guide →](ios/README.md) | [Open the CMP guide →](cmp/README.md) |

The Android walkthrough uses the explicitly labelled **Scripted demo**. It
shows UI and SDK orchestration with fixed output, without model inference.
The SwiftUI and CMP clips show actual Apple on-device generation in an iOS 27.2
simulator. Scripted fixtures are never presented as successful real-model or
cloud inference.

### Real local models on Android and iOS

[![Qwen2.5 on a physical Pixel 9 beside Apple's on-device model in an iOS simulator](../docs/media/demos/android-apple-side-by-side.png)](../docs/media/demos/android-apple-side-by-side.mp4?raw=true)

Left: Qwen2.5-1.5B-Instruct INT8 through LiteRT-LM on Pixel 9 Pro XL.
Right: Apple's on-device model through the Compose Multiplatform sample in an
iOS 27.2 simulator. These are independent SDK-source recordings with different
prompts, shown at normal speed. [Recording details](../docs/media/README.md#android-and-apple-side-by-side).

## Choose what you want to explore

### Android: chat, study cards and your notes

Start with a small Firebase Gemini streaming screen, then open **Advanced
examples** to explore local chat, typed study cards, persistent conversations
and note retrieval. The lab offers labelled scripted output, an Android system
model and verified imported LiteRT/ONNX models as separate choices.

- **Initialization:** [SampleApplication.kt](android/app/src/main/kotlin/dev/ondevice/ai/sample/SampleApplication.kt).
- **Start here:** [Android run guide](android/README.md#build-and-run).
- **Try next:** [advanced workflows](android/README.md#explore-the-advanced-examples),
  [model setup](android/docs/models.md) and [testing](android/docs/testing.md).

The Gemini launcher needs app-owner Firebase configuration and App Check.
Without it, the app builds and explains setup; it does not generate a substitute
answer. Advanced local workflows use their own explicit provider configuration.

### Native iOS: SwiftUI and cancellable streaming

See how a SwiftUI app registers Apple's on-device provider, streams snapshots
into a retained view model, and waits for cleanup after Stop or foreground loss.
The debug-only scripted mode is an explicit UI-learning option.

- **Initialization:** [OnDeviceAiIosApp.swift](ios/OnDeviceAiIos/OnDeviceAiIosApp.swift).
- **Start here:** [SwiftUI run guide](ios/README.md#build-and-run).
- **Try next:** [stream ownership](ios/README.md#initialization-is-at-the-app-entry-point)
  and [offline UI mode](ios/README.md#explicit-offline-ui-mode).

### Compose Multiplatform: one shared screen

Explore a shared Compose screen and Kotlin request controller in Android and
iOS hosts. The iOS host uses the Kotlin-native Apple provider; the Android host
uses a visibly labelled scripted provider. No model weights are bundled.

- **Initialization:** [Android application](cmp/androidApp/src/main/kotlin/dev/ondevice/ai/sample/cmp/CmpApplication.kt)
  and [iOS entry point](cmp/shared/src/iosMain/kotlin/dev/ondevice/ai/sample/cmp/MainViewController.kt).
- **Start here:** [CMP run guide](cmp/README.md).
- **Try next:** [module map](cmp/README.md#modules-and-entry-points)
  and [validation](cmp/README.md#validation).

## Install a package or work on the source

To add the library to an existing app, use **Maven Central** for Kotlin or
**SwiftPM** for native Swift. Follow the [Android](../docs/getting-started/android.md),
[Swift](../docs/getting-started/swift.md) or [KMP](../docs/getting-started/kmp.md)
consumer guide.

The examples in this directory are SDK-source integrations in this checkout.
They let contributors test changes alongside the library. Their code and models
are excluded from library publication. Their detailed build and test operations
live in the linked development guides.

App deployment minimums do not establish real-model eligibility. Apple system
models, Android system models, downloaded weights and cloud services each have
separate requirements. [Provider support and limitations →](../docs/support.md)
