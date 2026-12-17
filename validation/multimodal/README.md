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

The upstream [Gemma 3n E2B LiteRT model](https://huggingface.co/google/gemma-3n-E2B-it-litert-lm)
documents image input. Obtain the standard Android/Desktop INT4 file yourself
after accepting Google's Gemma terms on its model page. The installer accepts
an already downloaded, trusted local file; it does not sign in or download it.

| Field | Candidate pin |
|---|---|
| Repository | `google/gemma-3n-E2B-it-litert-lm` |
| Revision | `c03b6f60b8da6c5400b6838a2cf26420f80c0a01` |
| Filename | `gemma-3n-E2B-it-int4.litertlm` |
| Size | `3,655,827,456` bytes (about 3.66 GB) |
| SHA-256 | `2ed7bc3a0026c93d5b8a4544b352d9d00cd66ff0bac3ef6a20ac3d2cba4010d6` |
| License | Gemma terms; gated download requiring the operator's acceptance |

The [immutable upstream metadata](https://huggingface.co/api/models/google/gemma-3n-E2B-it-litert-lm/revision/c03b6f60b8da6c5400b6838a2cf26420f80c0a01?blobs=true)
binds the file's size and LFS SHA-256. Its Web and MediaTek files are different
artifacts. This candidate has **not yet passed this experiment on a physical
device**. The earlier Qwen2.5-1.5B text results do not establish image support.

The experiment configures CPU text generation plus a GPU vision encoder,
`maxNumTokens = 4096`, `maxNumImages = 1`, and a per-response limit of 256 tokens.
These are bounded experiment settings, not measured memory or latency guarantees.
Android ARM64, API 26+ and compatible GPU/runtime/model support are required.
The pinned [LiteRT multimodal guide](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/docs/api/kotlin/getting_started.md#5-multi-modality)
documents image content and separate vision-backend configuration.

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

## Install on an explicitly selected Pixel

Connect an unlocked ARM64 phone with USB debugging enabled and select its serial
from `adb devices`. The installer requires free device storage for the model and
APK plus at least 1 GiB of headroom for caches and other runtime work. From the
repository root:

```sh
python3 validation/multimodal/install_android.py \
  --serial SERIAL \
  --model-file /absolute/path/to/gemma-3n-E2B-it-int4.litertlm \
  --model-sha256 2ed7bc3a0026c93d5b8a4544b352d9d00cd66ff0bac3ef6a20ac3d2cba4010d6 \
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
