# Native CPU embeddings

For KMP iOS applications, the prepared **`0.1.0-alpha2`** adds
[`adapter-onnx-ios`](../adapter-onnx-ios/README.md) and the Kotlin factory
`createIosOnnxEmbeddingProvider(...)`. Publication is pending. The
[Gradle iOS guide](../docs/ios-gradle.md) covers the app-owned dynamic framework;
no Swift backend injection or SwiftPM dependency is needed. Native Swift apps
continue to use `OnDeviceAIOnnx` from the [SwiftPM package](../apple/README.md).
The provider and custom backend contract below remains shared by both paths.

`OnnxEmbeddingProvider` implements the local-only retrieval embedding contract on
Android and iOS using a pinned ONNX Runtime 1.24.3 CPU binding. The initial scope
is single-sentence BERT-family INT64 input and FLOAT token-output models with the
explicit [ASCII WordPiece profile](../embedding-tokenizer/README.md). No trained
model, vocabulary, model download, cloud call, or model license is bundled.

Android uses `AndroidOnnxEmbeddingBackend` (API 24+, Java 17 SDK, ARM64/ARMv7/x86/x86_64).
KMP iOS uses `adapter-onnx-ios`; native Swift uses the separate `OnDeviceAIOnnx`
product and `OnnxNativeBackend`. Both paths target iOS 17+ on ARM64 devices and
ARM64 simulators. JVM is a contract-test target;
the Android binding's host tests use the matching desktop native runtime.

## Explicit setup

```kotlin
val vocabulary = WordPieceVocabulary(verifiedVocabularyLines)
val tokenizer = BertWordPieceTokenizer(vocabulary)
val model = OnnxEmbeddingModel(
    path = installedModel.path.toString(),
    id = installedModel.manifest.id,
    revision = installedModel.manifest.sha256,
    dimensions = modelDimensions,
    vocabularySize = vocabulary.tokenCount,
    estimatedResidentBytes = measuredPeakBytes,
    maxSequenceTokens = modelSequenceLimit,
    padToMaximum = modelHasFixedSequenceLength,
    tokenTypeIdsName = if (modelHasSegmentInput) "token_type_ids" else null,
    outputName = tokenOutputName,
)
val embeddings = OnnxEmbeddingProvider(
    backend = AndroidOnnxEmbeddingBackend(), // Android; see adapter-onnx-ios for KMP iOS.
    model = model,
    tokenizer = tokenizer,
    resources = sharedLocalInferenceResources,
)
when (val loaded = embeddings.load()) {
    is InferenceResult.Success -> useWithOfflineRetriever(embeddings)
    is InferenceResult.Failure -> handleLoadFailure(loaded.error)
}
// Drain application-owned requests before releasing the model.
embeddings.unload()
```

Configuration variables and helper functions represent application-owned metadata
and behavior. Types live in `dev.ondevice.ai.onnx`, `.tokenizer`, `.resources`, and
`.core`. An installed `ModelStore` result is one way to supply a trusted graph;
the application must also verify the matching vocabulary and license. Keep the
graph and any model-associated files intact for the loaded lifetime. A path or
caller-provided revision is not an attestation of model-file integrity.

## Closed model and preprocessing contract

Input names are configurable and must exactly match the model's required inputs:
`input_ids`, `attention_mask`, and optionally `token_type_ids`. Inputs must be
INT64 rank 2, batch 1 (or dynamic batch metadata), with a dynamic sequence axis or
an explicitly configured fixed padded length. Output must be FLOAT rank 3
`[1, sequence, dimensions]` with the configured fixed dimension. Sequence limits
are 2..512 and dimensions 1..4096. Preallocated output prevents the model from
selecting a larger returned output buffer. Internal graph memory still depends on
the trusted model. The Apple binding also rejects overridable initializers.

The provider accepts one text per native call and reports batch capacity 1.
Document and query prefixes are explicit ASCII strings. The complete formatted
text, CLS and SEP are tokenized before native work. Over-budget input fails;
it never truncates. Fixed-length models require `padToMaximum`; only trailing
padding is added. Code-point capacity is a raw-input bound, not an exact token
budget. Choose chunking and prefixes to fit the model's actual sequence limit.

The shared implementation computes a Double masked mean over active positions,
including CLS and SEP, then L2-normalizes and converts to Float32. Padding is
excluded; nonfinite tensors and zero means are invalid output. The index profile
binds model revision, vocabulary/tokenizer fingerprint, runtime revision, token
limit, padding, input/output names, pooling, normalization, and task formatting.
Changing these semantics requires a new compatible index identity.

This tokenizer deliberately rejects non-ASCII source text. It is not a general
Hugging Face tokenizer configuration loader and does not claim arbitrary model
preprocessing parity. Compatibility for further models, Unicode tokenizer profiles,
trained-model quality, and a measured device/corpus envelope remain release work.
The opt-in [MiniLM acceptance harness](../validation/embeddings/README.md) pins one
FP32 export and checks the exact preprocessing and numerical profile against an
independent reference; it does not select or distribute an application model.

## Ownership and cancellation

Loading/unloading is explicit, serialized, and exposed through `state`. Status
never initializes the SDK. Share one `LocalInferenceResources` with downloaded
text providers competing for the same memory and execution budget. Reservations
are estimates, not OS memory limits; include native arenas, runtime overhead,
token/output buffers and expected peaks. A failed unload retains its reservation.

Native methods return promptly and execute blocking work on worker threads.
Per-run termination is synchronized with retirement of run options. Cancellation
waits for the native call to stop and temporary tensors to be released before
another operation or unload proceeds. Initialization is not interruptible; a
cancelled initialization must finish and dispose its candidate. A load cancelled
before execution admission releases its reservation without touching the SDK.
No bounded cancellation time is promised by the native runtime.

Cleanup failures quarantine owned resources for an explicit unload retry. An
unrecoverable SDK deletion failure can require process termination; memory
accounting must not claim those resources were freed. Do not call unload from
an already cancelled cleanup scope. Providers, models, scheduling, foreground
eligibility, file protection, backups, retention, and shutdown remain host-owned.

## SDK choice and validation

The bindings disable SDK telemetry before model/session creation. The pinned
Android AAR has no startup provider or network permissions; the evaluated Apple
slices have no-op telemetry methods. Newer evaluated Android 1.30/1.32 artifacts
add automatic telemetry initialization, so upgrading requires a fresh startup,
packaging, ownership and model-compatibility audit. See the
[runtime decision](../docs/decisions/0003-embedding-runtime.md).
The Gradle catalog uses a strict SDK version constraint; a conflicting transitive
upgrade must fail resolution rather than silently change startup behavior.

Common tests cover exact input budgets, profile identity, pooling, resource
admission, failures, and cancellation. Real native SDK tests execute authored
[weight-free ONNX graphs](../native-test-fixtures/onnx/README.md) through Android
host and iOS simulator bindings; they verify tensor exchange, shape validation,
and ownership. They do not substitute for trained-model or Android/iOS device
acceptance, peak-memory, energy, sustained inference, and recovery tests.

Local consumer checks also build debug and R8 release Android APKs with LiteRT
and ONNX together, inspect the merged manifest, and verify 16 KiB ELF load and
APK ZIP alignment for the packaged 64-bit libraries. Alignment checks do not
establish execution on a device configured with 16 KiB pages.
