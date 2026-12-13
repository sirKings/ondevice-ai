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

## Real Qwen on Android

[Original poster](demos/android-qwen-real.png) ·
[Real inference recording](demos/android-qwen-real.mp4)

Qwen2.5-1.5B-Instruct INT8 running on a **physical Pixel 9 Pro XL**, using
LiteRT-LM 0.20.0 on CPU. The dedicated Qwen sample has no Internet permission.
The model was already loaded when recording started; its actual response to a
generic photosynthesis question streamed and reached **Complete**. The output
is unchanged, including its two sentences despite the prompt requesting three.

The installed APK matches the historical SDK-source sample at
`ec4817b521a0a243dd114c9b213f9f349147ad1d`. This recording is not a fresh
alpha2 package-consumer build. No new model download or installation was needed.
The public MP4 retains the source video packets and timestamps while omitting
Android screenrecord's data tracks and metadata. The poster is the unchanged
device screenshot.

## Android and Apple side by side

[Preview](demos/android-apple-side-by-side.png) ·
[Download the side-by-side MP4](demos/android-apple-side-by-side.mp4)

The left panel shows the physical Android Qwen recording above. The right panel
shows the existing Compose Multiplatform source example using Apple's on-device
model in an iOS 27.2 simulator. They are **independent recordings with different
prompts**, shown at their original playback speed. This demonstrates two
integrations; it does not establish a matched performance or quality comparison.

The composition scales the full, uncropped app screens into labelled panels on
an original project illustration. Each side holds its own last in-app frame
after its recording finishes. Simulator teardown footage is omitted from the
Apple panel. Responses are neither generated nor replaced during editing.
The preview is a frame extracted from the composed video.

## Capture scope

These are SDK-source example demonstrations captured with generic prompts.
The original three walkthroughs used newly owned simulator/emulator instances,
which were removed afterward. The later real Qwen clip used the existing
Pixel 9 sample installation; Pixel 8 was untouched. No Gemini or Private Cloud
Compute inference was performed.

The original three gallery PNGs and Qwen poster are unchanged app screenshots;
the side-by-side PNG is an extracted composition frame. Videos contain the
actual captured UI, trimmed and encoded for a small repository footprint. GIF previews use eight
frames per second; MP4 files retain higher frame rates. Both use normal
playback timing, without audio or playback
acceleration. The Android feature-lab clip adds a permanent fixture-mode caption and a short final
frame hold. Platform, provider and sample setup remain part of each guide.

The demonstrations illustrate behavior in these environments. They do not
establish public artifact-byte verification, cold-start performance, model
quality or general device eligibility. See [support](../support.md) and the
[release record](../../validation/releases/results/2026-12-11/alpha2-package-release.json)
for their separate scopes.

[Asset dimensions, durations and checksums](assets.json)
