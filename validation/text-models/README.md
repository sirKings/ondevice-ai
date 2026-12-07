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

## Exercise structured output, sessions and retrieval

The opt-in workflow suite uses the same Qwen files and the baseline sample's
pinned MiniLM graph and vocabulary. If that sample pack has not been prepared,
the first command explicitly acquires and verifies its separate five-asset pack:

```sh
python3 samples/android/prepare_demo_pack.py
python3 samples/android/larger_model_device.py \
  --serial SERIAL --suite workflows \
  --model-dir validation/text-models/build/assets/qwen2.5-1.5b-int8 \
  --embedding-dir samples/android/build/assets/search \
  --output validation/text-models/build/device-results/qwen-workflows-first-run
```

The runner requires exactly four passing methods and four validated reports:
`workflow-structured.json`, `workflow-session.json`, `workflow-index.json` and
`workflow-rag.json`. Real Qwen generation exercises typed raw output, rolling
context eviction, explicit local compression and SQLite summary reopening.
Real MiniLM embeddings exercise incremental replacement, cancellation before
commit, deletion, SQLite index reopening and budgeted RAG. Its combined 4.25 GiB
reservation is admission accounting, not measured peak memory.

The [final physical workflow receipt](../device/results/2026-12-07/qwen-workflows/README.md)
records all four methods passing on Pixel 9 Pro XL in the final `run03`. It supports
the scoped `CROSS-07`, `CROSS-08` and `CROSS-11` results. The model produced no
naturally malformed output; correction exhaustion used an explicitly injected
application validator. `CROSS-06` remains blocked for actual malformed-output
repair and refusal. The RAG case supplied two of eight retrieved passages, but
did not assess multi-turn RAG, so `CROSS-12` also remains blocked. Store reopening
here occurs in the same process; it does not establish a process restart or
automatic background compression.

## Run the provisional sustained CPU benchmark

The separate [five-minute profile](../performance/qwen-cpu-5min.json) declares
the workload, thresholds and measurement limits before execution. Read the
[benchmark guide](../performance/README.md), then use a new result directory:

```sh
python3 samples/android/qwen_benchmark.py \
  --serial SERIAL \
  --model-dir validation/text-models/build/assets/qwen2.5-1.5b-int8 \
  --output validation/text-models/build/device-results/qwen-benchmark-first-run
```

This builds a nondebuggable `benchmark` target derived from `release`, signed
with the local debug key for isolated testing. The separately debuggable test
package holds the transferred weights and exposes signature-protected read
access. The runner verifies package identities, signatures and debuggability,
requires the fixed prerequisites, and removes only confirmed owned test
installations. It preserves the ordinary and manual Qwen applications.

The [7 December physical benchmark receipt](../device/results/2026-12-07/qwen-benchmark/README.md)
records 81 measured requests over 303,243 ms, excluding one warmup. Nearest-rank
p95 first-visible and completion latency were 1,066 ms and 5,588 ms; process
lifetime `VmHWM` was 2,190,016,512 bytes and maximum observed thermal status was
1. These are observations for this fixed Pixel 9 Pro XL CPU profile. Sampled
PSS is not a true peak; `VmHWM` covers the whole process and is not model-only.
Native output-token usage remains unknown. Battery/energy qualification, RAG,
UI frame timing, a release signing/distribution candidate and the broader device
matrix remain unassessed. The production gate `CROSS-17` stays blocked.

CI only compiles the workflow sources and builds benchmark APKs with lock
metadata, without weights, installation or inference. Its offline Python tests
exercise runner/report fixtures. Hosted execution of these new steps is
`NOT_RUN`; local results do not establish a hosted pass.

## Try the model yourself

The Android module also has a `qwenDebug` build variant named **OnDevice AI Qwen**
(`dev.ondevice.ai.sample.qwen`). It opens a simple local prompt screen with Send
and Stop. Its separate application uses the SDK's global initialization and
has no network permission. The ordinary example and automation test packages
remain separate.
See [QwenSampleApplication](../../samples/android/app/src/qwen/kotlin/dev/ondevice/ai/sample/QwenSampleApplication.kt)
for the `OnDeviceAi.initialize(...)` call.

After preparing the files above, install the manual app on an explicitly chosen
unlocked ARM64 device:

```sh
python3 samples/android/qwen_sample.py \
  --serial SERIAL \
  --model-dir validation/text-models/build/assets/qwen2.5-1.5b-int8 \
  --output validation/text-models/build/manual-results/qwen-first-install
```

The installer refuses an existing Qwen app, verifies the APK and all transferred
files, then leaves this manual app and its private model files installed. It
does not install instrumentation or change either existing sample package.
Open **OnDevice AI Qwen**, wait for loading, enter a short prompt and tap Send.
Stop cancels an active response. The manual sample uses a 2,048-token context,
a default reply allowance of 256 tokens and selectable limits of 64, 128, 256
or 512. This manual configuration is separate from the frozen 2,048/64 automated
acceptance profile above. Each request keeps the limit chosen when Send was
tapped. The completion notice explains that replies may end at that limit;
the current backend does not report a finish reason, so the sample does not
claim it can identify a truncated reply. Model answer quality and sustained
performance require separate evaluation.
