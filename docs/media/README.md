# Example media

Captured on **13 December 2026** from the runnable examples in this repository.
Select a poster in the [example gallery](../../samples/README.md#see-the-examples)
to download its MP4. GIF previews play directly in the README; supported renderers
show the static PNG when reduced motion is requested. The brand and routing SVGs are project illustrations; the app
screenshots and recordings are actual captures.

## Android feature lab

[Poster](demos/android-lab.png) · [15-second walkthrough](demos/android-lab.mp4) ·
[Source](../../samples/android/README.md)

Android 37 ARM64 emulator, running the isolated `automation` test host. The clip
shows explicitly scripted chat and a validated typed study card through the
sample's SDK workflows. **No language model runs.** The video permanently labels
this mode; the screenshot also contains the fixed-response explanation.
The test host has no Internet permission, cloud configuration or model weights.

## Native SwiftUI

[Poster](demos/swiftui-chat.png) · [13-second walkthrough](demos/swiftui-chat.mp4) ·
[Source](../../samples/ios/README.md)

Real Apple on-device generation in an iOS 27.2 iPhone 17 Pro simulator. The app
uses its local Foundation Models provider and Swift stream callback bridge.
No scripted launch argument was selected for the final recording.

## Compose Multiplatform

[Poster](demos/cmp-chat.png) · [16-second walkthrough](demos/cmp-chat.mp4) ·
[Source](../../samples/cmp/README.md)

Real Apple on-device generation in an iOS 27.2 iPhone 17 Pro simulator, through
the Gradle-linked native provider and shared Kotlin controller. The Android
host's separate scripted mode is not the provider shown in this clip.

## Capture scope

These are SDK-source example demonstrations, captured with generic example
prompts in newly owned simulator/emulator instances. Those instances were
removed afterward. Physical phones and existing virtual devices were untouched.
No Gemini or Private Cloud Compute inference was performed.

The PNGs are original app screenshots. Videos contain the actual captured UI,
trimmed and encoded for a small repository footprint. GIF previews use eight
frames per second; MP4 files retain higher frame rates. Both use normal
playback timing, without audio or playback
acceleration. Android adds a permanent fixture-mode caption and a short final
frame hold. Platform, provider and sample setup remain part of each guide.

The demonstrations illustrate behavior in these environments. They do not
establish public artifact-byte verification, cold-start performance, model
quality or general device eligibility. See [support](../support.md) and the
[release record](../../validation/releases/results/2026-12-11/alpha2-package-release.json)
for their separate scopes.

[Asset dimensions, durations and checksums](assets.json)
