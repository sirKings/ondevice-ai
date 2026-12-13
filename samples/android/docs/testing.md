# Android testing and device acceptance

All commands below run from the repository root. This is the SDK source example;
for installation in your own application, use the [published Android quick start](../../../docs/getting-started/android.md).

## Tests

The [global initialization receipt](../results/pixel-8-global-init-2026-12-06.md)
records ten passing Pixel checks for the basic launcher and advanced examples,
plus the cross-platform initialization tests.

The first [Pixel 8 acceptance receipt](../results/pixel-8-android17-2026-12-06.md)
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

The separate [Qwen2.5-1.5B-Instruct guide](../../../validation/text-models/README.md)
downloads and verifies a pinned 1.60 GB INT8 LiteRT model. Its runner transfers
the weights into the isolated test host and selects one real inference method
covering streaming, native typed JSON, cancellation, reload and release. It uses
`-PsampleLargerModelTests=true -PsampleModelTests=false`; the two model test
profiles cannot be enabled together. Weights stay outside Git and the APK.
This experiment preserves the ordinary SmolLM2 catalog and import limits.
For hands-on prompts, the separate **OnDevice AI Qwen** (`qwenDebug`) variant
stays installed with its verified model. Follow the
[manual install guide](../../../validation/text-models/README.md#try-the-model-yourself).
Its global SDK initialization is in
[QwenSampleApplication](../app/src/qwen/kotlin/dev/ondevice/ai/sample/QwenSampleApplication.kt).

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

- `integrity` runs [one method](../app/src/modelAcceptance/kotlin/dev/ondevice/ai/sample/SampleModelIntegrityAcceptanceTest.kt)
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
- `concurrency` runs [one method](../app/src/modelAcceptance/kotlin/dev/ondevice/ai/sample/SampleConcurrencyAcceptanceTest.kt)
  with real LiteRT and ONNX owners sharing an
  admission budget. It checks repeated loads, rejection before an extra native
  load, cancellation while queued, cancellation after actual visible output,
  native terminal acknowledgement, surviving independent requests, reuse, and
  unloading. Native operations are serialized. Reservation values are estimates;
  this does not simulate an OS out-of-memory event or establish peak memory.
- `recovery` runs [two separately selected methods](../app/src/modelAcceptance/kotlin/dev/ondevice/ai/sample/SampleProcessRecoveryAcceptanceTest.kt).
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
[device execution report](../../../validation/device/results/2026-12-07/README.md)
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
