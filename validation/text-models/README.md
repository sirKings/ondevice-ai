# Larger-model Android acceptance

This opt-in experiment uses the fixed [Qwen2.5-1.5B-Instruct INT8 lock](qwen2.5-1.5b-int8.lock.json).
It preserves the sample's separate SmolLM2-135M catalog and import limits.
The model file is 1,597,922,856 bytes, approximately 1.60 GB. Weights and generated
results stay in ignored `build/` directories.

The [7 December Pixel 9 receipt](../device/results/2026-12-07/larger-model/README.md)
records a passing physical functional run and its limits.

The lock pins immutable revisions, sizes and SHA-256 values for the
[LiteRT conversion](https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/tree/60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b)
and [upstream model](https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct/tree/989aa7980e4cf806f80c7fef2b1adb7bc71aa306).
The conversion card, upstream card and Apache-2.0 `LICENSE` accompany the weights.

## Prepare verified files

From the repository root, explicitly download the four pinned files:

```sh
python3 validation/text-models/prepare.py
```

The default cache is `validation/text-models/build/assets/qwen2.5-1.5b-int8`.
Repeated runs hash and reuse valid cached files. To prepare offline, provide a
directory containing `model.litertlm`, `conversion-card.md`, `upstream-card.md`
and `LICENSE`; the same pinned checks apply:

```sh
python3 validation/text-models/prepare.py --source-dir /absolute/path/to/qwen-files
```

## Run on an explicitly selected device

Use an unlocked ARM64 Android device with its screen on. The prerequisite is at
least 3 GiB available system memory and Android's `lowMemory` flag cleared.
The test declares a conservative 4 GiB model reservation. That estimate controls
library admission; it is not an OS memory limit or protection against an
out-of-memory kill.

```sh
python3 samples/android/larger_model_device.py \
  --serial SERIAL \
  --model-dir validation/text-models/build/assets/qwen2.5-1.5b-int8 \
  --output validation/text-models/build/device-results/qwen-first-run
```

Replace `SERIAL` with the authorized device selector and choose a new output
directory. The runner verifies the local files, builds with
`-PsampleLargerModelTests=true -PsampleModelTests=false`, and bundles only the
small lock metadata in the test APK. It transfers weights separately into the
isolated host, then verifies them again before native loading. Ordinary builds
do not fetch or bundle weights.

Only `dev.ondevice.ai.sample.testhost` and its `.test` instrumentation package
are installed and removed. Existing test installations cause a refusal; the
ordinary sample app and its data are preserved.

The single selected test uses LiteRT-LM 0.20.0 on CPU with a 2,048-token context
and a 64-token output reserve. It exercises real streaming, Kotlin-validated
native JSON, active cancellation acknowledgement, reuse, reload and resource
release. `report.json` and `larger-model.json` record execution evidence,
content-free timings and process PSS/native-heap snapshots. These snapshots
are not peak model memory, quality evaluation or release performance claims.
Use the recorded results to assess the run; this guide does not assert a pass.
