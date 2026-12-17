# Offline image-conversation experiment

This is the first Android-only feasibility experiment for image + text chat:
select **one photo**, ask an initial question, then ask **two follow-up questions**
without attaching it again. Replies stream as text. The app has **no INTERNET
permission**, downloads no weights and uses one native LiteRT conversation to
retain the visual context between successful turns.

This experiment calls **LiteRT-LM 0.20.0 directly**. It does not add multimodal
support to the published OnDevice AI API, routing, session persistence, Swift or
KMP iOS bindings. Those changes follow a passing model/device experiment. The
current shared API and its text-only behavior remain independently tested.

## Model candidate

The public [LLaVA-OneVision 0.5B LiteRT conversion](https://huggingface.co/litert-community/LLaVA-OneVision-0.5B)
documents image input and declares Apache-2.0, as does its
[upstream model](https://huggingface.co/llava-hf/llava-onevision-qwen2-0.5b-ov-hf).
Both sources are ungated. The [checked-in pin](llava-onevision-0.5b.lock.json)
records the model, source revisions, accompanying metadata and CPU experiment
profile. The installer accepts a downloaded, trusted local file and performs no
model download itself.

| Field | Candidate pin |
|---|---|
| Repository | `litert-community/LLaVA-OneVision-0.5B` |
| Revision | `5df98ee09d9659a29056d82ddbbb8aabf0e07351` |
| Filename | `LLaVA-OneVision-0.5B.litertlm` |
| Size | `828,669,952` bytes (about 829 MB) |
| SHA-256 | `5bf4a139cf9739cdc3968a0fde93cc49970dd20e533082fb66191872868f0ea8` |
| License | Apache-2.0, public ungated artifact |

The [immutable conversion metadata](https://huggingface.co/api/models/litert-community/LLaVA-OneVision-0.5B/revision/5df98ee09d9659a29056d82ddbbb8aabf0e07351?blobs=true)
binds the file's size and LFS SHA-256. Its manifest specifies a 2048-token
context, `fast_vlm` image processing and minimum runtime 0.19.0. The current
artifact has its own scoped Pixel record below; historical upstream measurements
concern other files/runtime versions.
The earlier Qwen2.5-1.5B text results do not establish image support.

The experiment configures CPU text generation and a CPU vision encoder,
`maxNumTokens = 2048`, `maxNumImages = 1`, and a per-response limit of 256 tokens.
These are bounded experiment settings, not measured memory or latency guarantees.
Android ARM64, API 26+ and compatible runtime/model support are required.
The pinned [LiteRT multimodal guide](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/docs/api/kotlin/getting_started.md#5-multi-modality)
documents image content and separate vision-backend configuration.

Download the fixed public artifact explicitly, then let the installer verify its
pinned SHA-256 before any model use:

```sh
mkdir -p validation/multimodal/build/assets/llava-onevision-0.5b
curl --fail --location --proto '=https' --proto-redir '=https' \
  --output validation/multimodal/build/assets/llava-onevision-0.5b/model.litertlm \
  'https://huggingface.co/litert-community/LLaVA-OneVision-0.5B/resolve/5df98ee09d9659a29056d82ddbbb8aabf0e07351/LLaVA-OneVision-0.5B.litertlm'
```

Retain the conversion/upstream cards, manifest and Apache licence attribution
alongside the weights. The `build/` cache is ignored by Git. The earlier Gemma 3n
candidate remains a separate gated model requiring the operator's licence
acceptance; this experiment uses the distinct public LLaVA model.

## Build and check without weights

From the repository root, use the existing Android/JDK toolchains. Host tests
need JDK 25 to load the upstream AAR's class files:

```sh
./gradlew :experiment-vision-android:testDebugUnitTest \
  :experiment-vision-android:assembleDebug :experiment-vision-android:assembleDebugAndroidTest \
  :experiment-vision-android:ktlintCheck :experiment-vision-android:lintDebug
python3 -m unittest discover -s validation/multimodal -p 'test_*.py'
```

These checks exercise fake-native lifecycle behavior, integrity checks, installer
ownership and compilation. They do not execute a trained vision model. Neither
weights nor model downloads are included in default CI or library publication.
The instrumentation APK contains three model-free Android photo-import checks
using authored colour shapes: bounded decoding, EXIF rotation/metadata stripping,
and malformed-input cleanup. They do not inspect personal media or exercise
vision inference. Run those on an explicitly selected device separately from the
model experiment; their pending app-owned MediaStore fixtures are removed after
each check.

The [17 December Pixel 9 Pro XL record](results/2026-12-17/pixel9-photo-import.json)
passed all three photo-import checks and an empty-app cold launch on Android 17
/ API 37. Both newly installed test packages were removed. The record binds the
tested APKs and source inputs; it does **not** establish trained-model vision
inference or image-grounded follow-up answers.

A separate [LLaVA model run](results/2026-12-17/pixel9-llava-model.json) completed
the actual image input and two follow-ups through LiteRT-LM 0.20.0 on the same
Pixel. All three responses streamed and native cleanup completed. The controlled
fixture has a red square on the left and a blue circle on the right. The model
answered the left-colour follow-up correctly (`Red.`), but answered `Blue.` to
the right-shape question. This is an integration result with a recorded quality
limitation, not evidence of generally accurate visual reasoning. It does not
qualify real-model cancellation, background recovery, persistence, other images,
other hardware, iOS, or sustained memory/energy/performance.

## Install on an explicitly selected Pixel

Connect an unlocked ARM64 phone with USB debugging enabled and select its serial
from `adb devices`. The installer requires free device storage for the model and
APK plus at least 1 GiB of headroom for caches and other runtime work. From the
repository root:

```sh
python3 validation/multimodal/install_android.py \
  --serial SERIAL \
  --model-file validation/multimodal/build/assets/llava-onevision-0.5b/model.litertlm \
  --model-sha256 5bf4a139cf9739cdc3968a0fde93cc49970dd20e533082fb66191872868f0ea8 \
  --output validation/multimodal/build/first-install
```

Use a new output directory each time. The installer verifies local bytes, builds
and inspects the ARM64 APK, and refuses an existing
`dev.ondevice.ai.experiment.vision` installation. It transfers the model into
private app storage, checks the device-side hash and publishes its profile last.
The app rechecks the model before loading. Successful installation leaves the
experiment installed and open. A failure removes only a confirmed new owned
installation; an uncertain competing installation is preserved and reported.
The ordinary SDK examples and manual Qwen app are separate packages.

## Opt-in synthetic model acceptance

After installing the pinned model, install the test APK only if its package is
absent; the command deliberately omits replacement flags. Select the trained
test explicitly and opt in using the instrumentation argument:

```sh
adb -s SERIAL install -t validation/multimodal/android/build/outputs/apk/androidTest/debug/experiment-vision-android-debug-androidTest.apk
adb -s SERIAL shell am instrument -w -r \
  -e class dev.ondevice.ai.experiment.vision.VisionModelAcceptanceTest \
  -e visionModelAcceptance true \
  dev.ondevice.ai.experiment.vision.test/androidx.test.runner.AndroidJUnitRunner
```

This case otherwise skips. It verifies the installed model, authors a private
PNG, asks three fixed questions, writes bounded synthetic answers/timings to
`files/vision-experiment/acceptance.json`, and drains/closes native resources
before deleting its fixture. Semantic observations are recorded separately from
the completion assertions. Remove only the newly installed test package after
the run; the manual app and verified model may remain for local use.

## Run the conversation

1. Open **OnDevice AI Vision** and tap **Load model**. Model hashing and native
   initialization run off the UI thread. They may take time; Stop waits for safe
   native cancellation and cleanup.
2. Tap **Choose photo** and select a local photo containing several distinct
   objects. The app copies it into private cache, corrects orientation and
   normalizes it to a JPEG with a longest edge of at most 1024 pixels. Inputs are
   limited to JPEG/PNG/WebP, 20 MiB and 16,384 pixels per source dimension.
3. Ask **What objects are visible in this photo?** Wait for completion.
4. Ask **What colour is the object on the left?**, then a question about a
   different detail. Check the actual photo yourself. The same native conversation
   holds the image; subsequent messages send text without reattaching the image.
5. Start a new conversation and try **Stop** during generation. Wait until cleanup
   finishes, then ask again. Background the screen during a response and return.

The app retains at most three completed turns, 1024 characters per question and
16,384 response characters. The upstream context window may be exhausted before
these limits. Native request failures are reported without exposing raw model
diagnostics. There is no exact image-token-count claim.

Stop, foreground loss during generation, or a failed response clears native
conversation history after draining. The next request resends the selected image.
This avoids continuing from a cancelled native history whose rollback is not
guaranteed. A cleanup failure quarantines the handles and blocks further work.
Selected image files stay alive through native cleanup. Chat is in memory and is
not restored after closing the screen. At most ten photos can be selected per
screen lifetime. Audio, multiple images, durable replay, context compression and
iOS vision are subsequent work.

## Record the result separately from installation

The installer's `report.json` proves installation/integrity only and explicitly
sets `inferenceAssessed` to false. For a real experiment, retain the SDK commit,
runtime/model revision and hash, device model/OS, whether initial and follow-up
answers use the photo, cancellation/reuse outcome, and observed timings. Use
synthetic photos and keep personal images, prompts, responses, serial numbers
and raw diagnostic logs out of public PRs. A successful build or installation is
not a recorded vision inference pass.
