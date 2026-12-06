# Native embedding runtime and tokenizer profile

Status: provisional binding implemented; trained-model and device acceptance open.

The first native embedding binding targets ONNX Runtime 1.24.3 CPU on Android
and iOS. Android uses the official API 24+ AAR; Apple uses the unchanged iOS
XCFramework inside the official Microsoft NuGet package. No model is selected,
downloaded, or licensed implicitly by this decision.

We evaluated newer packages rather than assuming an old telemetry API was enough.
The Android 1.30/1.32 artifacts add a startup `TelemetryInitializer` provider and
HTTP telemetry transport. Disabling telemetry only after constructing a session
would be too late. The selected 1.24.3 AAR has no startup provider, network
permissions, or Java telemetry transport. The evaluated ARM64 device/simulator
Apple 1.24.3 binary telemetry entrypoints are no-ops and have no observed network
transport imports. Both bindings still explicitly disable telemetry before model
initialization. Java's environment must be created before its disable API can be
called; the binding does not claim a pre-environment Java toggle.

This evidence is scoped to these pinned artifacts, not a general SDK security
clearance. Dependency/security review and native upgrade acceptance remain
release requirements. Model artifacts must be application-owned and trusted;
the closed tensor profile does not sandbox arbitrary ONNX graphs or their files.
The Gradle SDK constraint is strict, so an incompatible transitive upgrade fails
resolution. Apple preparation verifies the exact binary archives below.

The usual Apple CocoaPods archive host failed TLS hostname verification during
evaluation. We did not bypass TLS. The official NuGet archive supplies the same
complete static iOS framework with valid TLS. `apple/scripts/prepare-onnx.py`
checks both archive layers, extracts the original framework into ignored build
assets, and retains upstream license notices in the Swift product.

Pinned Apple provenance:

- Version: 1.24.3; source commit `3a728b75062256951b6e19ce718907cf1a1d4cf0`.
- Outer 125,168,387-byte NuGet SHA256:
  `e4ab3b236c1b803e1e7167fe9a75caa1b82a2fd4ae82abbd130937c07517bcdb`.
- Inner 50,209,008-byte XCFramework ZIP SHA256:
  `c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142`.
- Minimum binary OS: iOS 15.1; the Swift companion targets iOS 17.

Native execution uses INT64 IDs/masks/segment IDs and preallocated FLOAT token
outputs. The library owns explicit per-run stop/drain/release and performs shared
masked-mean/L2 postprocessing. Native SDK stop is best effort, and initialization
can be non-interruptible. Resource admission retains estimates until confirmed
teardown; it is not a measured physical-memory limit.

For preprocessing, platform lowercase/NFD operations do not establish general
Hugging Face tokenizer parity. The first profile therefore implements and names
the tested ASCII WordPiece subset, rejects unsupported source characters, and
versions the complete vocabulary order, word limit, case behavior and task
prefixes. Full Unicode/AddedToken profiles need their own pinned normalization
reference, conformance fixtures and model evaluation before they are advertised.

Primary artifacts and references:

- [Android AAR](https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.24.3/onnxruntime-android-1.24.3.aar)
- [Java sources](https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.24.3/onnxruntime-android-1.24.3-sources.jar)
- [Microsoft Apple package](https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/1.24.3/microsoft.ml.onnxruntime.1.24.3.nupkg)
- [ONNX Runtime installation](https://onnxruntime.ai/docs/install/)
- [BERT tokenization reference](https://github.com/google-research/bert/blob/master/tokenization.py)
- [Pinned WordPiece reference](https://github.com/huggingface/tokenizers/blob/v0.23.3/tokenizers/src/models/wordpiece/mod.rs)
