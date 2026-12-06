# Opt-in trained embedding compatibility

This harness pins the official `sentence-transformers/all-MiniLM-L6-v2` FP32 ONNX
export at commit `1110a243fdf4706b3f48f1d95db1a4f5529b4d41`. The upstream
[model card](https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/blob/1110a243fdf4706b3f48f1d95db1a4f5529b4d41/README.md)
declares Apache-2.0. Its exact card, graph, vocabulary, tokenizer, and configuration
files have size/SHA-256 pins in [assets.lock.json](assets.lock.json). The graph is
90,405,214 bytes; weights and the vocabulary remain ignored local build assets.
No model files are distributed in this repository or downloaded by normal tests.

The selected profile has 384 dimensions, empty query/document prefixes, masked
mean pooling including CLS/SEP, and L2 normalization. The **256 total-token**
limit comes from the sentence embedding configuration. The transformer's 512
position embeddings and tokenizer limit do not increase this profile's limit.
Overflow is rejected without truncation.

## Prepare verified local assets

From the repository root, with Python 3.12:

```sh
python3 validation/embeddings/prepare.py
```

This explicit command downloads only fixed full-commit HTTPS URLs, verifies all
nine assets, and installs each file atomically below `validation/embeddings/build/assets`.
Matching cached files are reverified and reused. To work offline, supply an
existing tree with the same relative filenames:

```sh
python3 validation/embeddings/prepare.py --source-dir /absolute/path/to/model-files
```

Custom paths must be real directories without symlink ancestors. On macOS, use
`/private/tmp` instead of its `/tmp` alias. Preparation performs no inference,
remote code loading, credential handling, or upload. Keep the exact model card
with any separately distributed model assets and review their license obligations.

## Independent reference

The checked-in [reference.json](reference.json) is generated from the authored
[corpus](corpus.json) with Rust Hugging Face Tokenizers 0.23.3, Python ONNX Runtime
1.24.3, and NumPy 2.2.6. The complete binary-wheel dependency graph is pinned by
version and SHA-256; no source package build is required.

```sh
python3 -m venv validation/embeddings/build/venv
validation/embeddings/build/venv/bin/python -m pip install \
  --require-hashes --only-binary=:all: \
  -r validation/embeddings/requirements-reference.txt
validation/embeddings/build/venv/bin/python validation/embeddings/reference.py
```

The reference executes the verified graph locally with only the CPU provider,
one intra-op thread, and one inter-op thread. It disables SDK telemetry and Hub
network access, explicitly disables tokenizer padding/truncation, and implements
Double masked-mean/L2 pooling outside Kotlin. Every case is also evaluated with
explicit padding to 256 tokens. The fixture records package versions, platform,
artifact identity, exact token IDs, normalized vectors, and corpus digest.

The default command checks the committed fixture. Replacing it requires an
explicit `--write` and review of the model, dependencies, tokenizer semantics,
and numerical changes. An upgrade must not simply regenerate away a regression.

There are 14 cases: four synthetic documents, four queries with fixed top results,
and six probes for casing, punctuation, supported whitespace, an unknown long
word, ASCII symbols, and the exact sequence boundary. Numerical acceptance uses
maximum component error `1e-4`, cosine similarity at least `0.99999`, and norm
error at most `1e-5`. These are compatibility regression checks, not a retrieval
quality benchmark or a measured mobile performance envelope.

## Native acceptance

After asset preparation, run the actual Android binding on its desktop host JVM:

```sh
./gradlew -PembeddingAcceptance=true :adapter-onnx:testAndroidHostTest \
  --tests '*TrainedEmbeddingAcceptanceTest' :adapter-onnx:ktlintCheck
```

The flag adds a separate test source directory. Without it, the model tests are
absent from the test task, rather than reported as skipped or successful no-ops.
Explicit acceptance fails if assets or provenance are missing or changed. Gradle
tracks the lock, corpus, reference, and asset directory as test inputs. The tests
compare exact Kotlin token IDs and `OnnxEmbeddingProvider` vectors in both padding
modes, verify bounds/cleanup, and index/retrieve the corpus with `OfflineRetriever`.
The desktop native runtime validates the Android Java binding; it is not execution
on Android hardware.

For the iOS simulator, prepare the native SDK and aggregate Kotlin framework first:

```sh
python3 apple/scripts/prepare-onnx.py
./gradlew :adapter-apple:syncAppleFramework
validation/embeddings/run-apple.sh
```

The separate Swift validation package copies already verified assets into ignored
test resources and uses a newly created simulator that the runner removes afterward.
Native test execution is sequential and its build/test process has a ten-minute
deadline. Expiry or interruption fails the run and requests termination of its
own process group before simulator cleanup.
It checks Kotlin token IDs and the actual Swift/C binding's raw native tensors,
then independently pools them in Swift Double arithmetic before comparison and
synthetic ranking. Shared Kotlin pooling is covered separately by the common suite
and Android acceptance. The wrapper does not acquire model assets; initial SwiftPM
resolution can still fetch the pinned native SDK dependencies.

The tests' 256 MiB residency reservation is a declared admission estimate, not a
physical-memory measurement or a recommended production budget. Application device
acceptance must measure its real model/runtime peaks.

## Physical Android device

For a developer-authorized ARM64 device, use its explicit USB selector from
`adb devices -l`. A phone can appear twice when both USB and wireless debugging
are connected; the runner uses only the requested selector.

```sh
python3 validation/embeddings/run_android.py --serial YOUR_USB_SERIAL
```

Set `ANDROID_HOME` to the Android SDK if `adb` is not on `PATH`. Assets must have
already been prepared; this command never downloads a model. It builds and
installs a separate app and test APK, runs four instrumented tests, collects
reports from the validation app's private files, and removes the packages it
installed. It refuses to replace pre-existing validation packages. Neither APK
requests INTERNET or personal-data permissions, and the runner changes no device
settings. See the [Android harness](android/README.md) for its scope.

Results and raw instrumentation output are saved under ignored
`build/device-results`. Reports bind the graph, corpus, reference and tested APK
hashes; the selected device identifier is not saved. `--skip-build` explicitly
reuses existing APKs, with fixture provenance still checked. Rebuild after source
changes; the host source revision alone is not an APK build attestation.

The observational phase takes two warmups followed by ten timed samples for a
short query and the full 256-token input. It records load/unload duration,
process PSS/native-heap snapshots, and battery/thermal state. These debug-run
observations do not measure energy, true peak memory, or sustained performance.

Default CI runs the offline Python tests, compiles/lints the optional Kotlin tests,
compiles/lints the physical Android harness, compiles the Swift acceptance package
with metadata-only resources, and retains
the synthetic native tests. It does not run trained-model inference or download
trained weights. Run model acceptance explicitly when changing the runtime,
tokenizer, pooling, model profile, or native binding.

## Recorded compatibility run

On 2026-12-06, using Darwin 25.6.0 on ARM64 and the pinned assets/toolchain:

- The independent reference passed 14 cases and all four synthetic retrieval
  checks; padding changed components by at most `9.69e-8`.
- Both Android host acceptance tests passed, including shared Kotlin provider
  vectors, both padding modes, bounds, cleanup, and actual retrieval indexing.
- Both iOS simulator acceptance tests passed against the real Swift/C runtime.
- The Swift acceptance package also compiled with metadata-only resources,
  verifying the CI build requires no trained weights.

At that host/simulator run, no physical test device was available. A subsequent
[Pixel 8 / Android 17 run](results/pixel-8-android17-2026-12-06.md) passed all four
physical tests, including cancellation/drain and measured timing/memory snapshots.
Broader device behavior and production model/corpus acceptance remain open.

## Scope and interpretation

The library's current tokenizer rejects non-ASCII input. Its literal special-token
spellings are ordinary punctuation, while the upstream tokenizer recognizes
AddedTokens such as `[CLS]`. These intentional differences are excluded from
reference parity; general Unicode or complete upstream tokenizer parity is not
claimed. Query/document formatting is explicitly empty for this model.

Using the same graph/runtime through independent language bindings establishes
preprocessing, tensor handoff, padding, and pooling compatibility. It does not
independently establish ONNX-versus-PyTorch export correctness, general model
quality, or support for other exports, quantizations, tokenizers, and models.
Physical-device memory, latency, energy, lifecycle, cancellation and sustained
inference remain production acceptance requirements.

The offline preparation/reference gates run without third-party Python packages:

```sh
python3 -m unittest discover -s validation/embeddings -p 'test_*.py'
```
