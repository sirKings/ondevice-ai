# Swift companions for Apple models, LiteRT-LM, and ONNX embeddings

This local Swift package implements `AppleBackend` with Apple's actual Foundation
Models framework. It builds with the repository's pinned Kotlin bridge and the
Xcode 27 SDK. The package deployment target is iOS 17; all model API access is
availability-guarded. On-device generation needs iOS 26+, while PCC needs iOS 27+,
Apple Intelligence-compatible hardware/region, and the managed PCC entitlement.

## Build the bridge first

From the repository root:

```sh
python3 apple/scripts/prepare-onnx.py
./gradlew :adapter-apple:syncAppleFramework
```

The task creates the ignored `Frameworks/OnDeviceAI.xcframework` consumed by the
local binary target. Generated frameworks and build directories must not be
committed. A hosted versioned binary distribution, checksum, signing, and release
artifact policy are production-release work; this package currently uses a local
artifact built from this checkout.

The [local distribution workflow](../docs/releases/apple-distribution.md) now
prepares a self-contained Release candidate for Swift users and an app-owned
companion for KMP users, with independent consumer checks. These candidates are
not a public SwiftPM feed or publication approval.

The preparation script downloads the official Microsoft ONNX Runtime 1.24.3
NuGet archive, verifies both archive layers against pinned SHA-256 hashes, and
extracts its unchanged static XCFramework. An already downloaded official archive
can be supplied with `--archive`. It retains upstream license notices in the
`OnDeviceAIOnnx` product. The framework remains ignored build input.

## Native entry point

```swift
import OnDeviceAI
import OnDeviceAIApple

let local = AppleProviders.onDevice()
let pcc = AppleProviders.privateCloudCompute(entitlementGranted: true)
// Pass providers to your shared Kotlin application configuration.
```

Only pass `true` after the application has configured Apple's assigned managed
entitlement. Without it, the companion reports missing entitlement and does not
start a PCC request. Apple's API still enforces actual eligibility. The provider
always declares PCC as remote; permission to use PCC does not authorize Gemini.

The [native SwiftUI example](../samples/ios/README.md) shows global initialization
and streaming from Swift. The aggregate framework exports `OnDeviceAi` and the
[cancellable callback bridge](../apple-bindings/README.md), so Swift screens do
not need to implement raw Kotlin `Flow` collection.

An existing KMP application should export `adapter-apple` and `core` from its own
shared framework and compile the Swift implementation against that framework.
The generated `OnDeviceAI` artifact is the standalone bridge for this checkout.
Do not embed multiple independently generated Kotlin runtimes in one application.
The packaging-only `apple-bindings` module aggregates the shared contracts and
providers into one Kotlin framework. The original sync task remains an alias.

## Downloaded models

The separate `OnDeviceAILiteRT` Swift product implements `LiteRtBackend` with
`LiteRTNativeBackend()`. Inject it into `LiteRtProvider` from your shared Kotlin
configuration with a trusted installed model and shared LocalInferenceResources.
It uses the checksum-pinned official LiteRT-LM 0.20.0 C XCFramework; the
Foundation Models product does not depend on this native runtime.

The initial binding supports CPU text generation. It owns engine/conversation
handles, enforces output caps, serializes native calls, and drains cancellation
before deleting native state. Counts remain explicitly estimated. Include and
embed/sign the dynamic CLiteRTLM framework in the final iOS app; a package build
alone does not prove application embedding or real-device inference. Verify both
in the application acceptance tests. No weights are distributed by this package.

## Local embeddings

The separate `OnDeviceAIOnnx` product implements `OnnxEmbeddingBackend` with
`OnnxNativeBackend()`. Inject it into `OnnxEmbeddingProvider` in shared Kotlin,
alongside a trusted ONNX graph, matching vocabulary, and the same
`LocalInferenceResources` used by downloaded text models. See the
[embedding adapter](../adapter-onnx/README.md) for the closed tensor contract,
ASCII tokenizer scope, explicit load/unload, and versioned index identity.

The C bridge uses the pinned SDK's CPU path, disables telemetry before session
creation, validates tensor metadata, and preallocates output. Its per-run stop
handle remains live until native execution drains. Failed cleanup retains
ownership for unload retry. Trained-model quality and measured device behavior
remain acceptance requirements; no embedding weights are included.

## Native schema guidance

The two text-generation companion products implement the optional structured backend protocols.
Foundation Models uses runtime dynamic schemas and validates final completeness;
LiteRT configures native grammar guidance at conversation and request level.
The shared `OnDeviceAIConstraints` helper reads a bounded whitelist without
collapsing duplicate or canonically equivalent JSON names. LiteRT preserves exact
UTF-8 identity; Foundation Models rejects ambiguous Swift string identities.

Schema construction, compatibility checks, and syntax tests require no model
weights or cloud requests. Successful generation, numerical fidelity on devices,
and the configured Gemini proxy/PCC entitlement still need acceptance testing.

## Swift tests

In this directory, select an installed ARM64 iOS simulator and run:

```sh
xcodebuild -scheme OnDeviceAIApple-Package \
  -destination 'platform=iOS Simulator,name=iPhone 17' \
  -derivedDataPath /tmp/ondevice-ai-apple-derived \
  CODE_SIGNING_ALLOWED=NO test
```

The Swift tests verify entitlement gating, provider classification, estimates, and
safe error mapping without making cloud requests. The common Kotlin suite tests
operation ownership, cancellation races, buffering, and late/duplicate callbacks.
Successful model generation and PCC access are not established by simulator tests.
The LiteRT and ONNX companions have separate deterministic lifecycle and C-boundary
tests. Authored weight-free ONNX graphs verify actual native tensor exchange;
the package also tests linking both native SDKs in one client. Run all products
with `scripts/test.sh` after preparing the SDK and building the aggregate bridge.
The runner executes tests sequentially and bounds `xcodebuild` to ten minutes.
Expiry or interruption fails the run and requests termination of its own build
process group, then shuts down and removes its own simulator. It accepts an optional package-directory/scheme
pair for the separate trained-model validation package.
