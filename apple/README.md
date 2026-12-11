# Swift companions for Apple models, LiteRT-LM, and ONNX embeddings

The native Swift package is available as the public
[`0.1.0-alpha1` prerelease](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha1).
It includes the prebuilt Kotlin core and Swift companions for Apple's Foundation
Models, downloaded text models and local embeddings. Native Swift consumers do
not need to check out this repository or build a Kotlin framework.

## Install with Swift Package Manager

In Xcode:

1. Choose **File → Add Package Dependencies**.
2. Enter `https://github.com/sirKings/ondevice-ai.git`.
3. Select **Exact Version → `0.1.0-alpha1`**.
4. Add the products your application needs:

   - **OnDeviceAIApple**: Apple's on-device Foundation Models and Private Cloud Compute providers.
   - **OnDeviceAILiteRT**: the downloaded text-model backend.
   - **OnDeviceAIOnnx**: the local embedding backend.
   - **OnDeviceAINotices**: access to bundled attribution and source information.

For a Swift package, add this dependency:

```swift
.package(
    url: "https://github.com/sirKings/ondevice-ai.git",
    exact: "0.1.0-alpha1"
)
```

Add `.product(name: "OnDeviceAIApple", package: "ondevice-ai")` to your target's
dependencies, with the other products as needed. `OnDeviceAI` is the transitive
prebuilt core module; it is not a separate selectable product. SwiftPM resolves
the companion sources and checksum-pinned XCFramework assets from this release.

See the [native Swift quick start](../README.md#native-ios--swift) for initialization,
streaming and cancellation, or the [native SwiftUI example](../samples/ios/README.md)
for a complete application. On 11 December 2026, the independent public-package
consumer resolved this exact version and passed **six tests with zero failures**.
The [release evidence](../validation/releases/results/2026-12-11/public-package-release.json)
records the package revision and checks.

This alpha remains an experimental integration. The package declares iOS 17;
model APIs are availability-guarded. Real on-device Foundation Models generation
needs iOS 26+, eligible Apple Intelligence hardware, region/settings and ready
models. PCC needs iOS 27+, eligible hardware/region and Apple's assigned managed
entitlement. Simulator package tests do not establish real model availability,
PCC access, minimum-OS qualification or final signed-app embedding.

## Native entry point

```swift
import OnDeviceAI
import OnDeviceAIApple

OnDeviceAi.shared.initialize(
    provider: AppleProviders.onDevice(),
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

Initialize once in your SwiftUI `App.init` or equivalent application startup.
The unreleased backend adds bounded resource preparation when Apple reports an
available model whose context metadata is still zero. Status can prewarm a
prompt-free session and read back the actual capacity; this performs no text
generation. The cooperative deadline and cancellation cannot forcibly interrupt
Apple's internal resource loading. This fix is not in `0.1.0-alpha1`.

To select PCC, use
`AppleProviders.privateCloudCompute(entitlementGranted: true)` only after the
application has configured Apple's assigned managed entitlement. Without it, the
companion reports missing entitlement and does not start a PCC request. Apple's
API still enforces actual eligibility. The provider always declares PCC as remote;
permission to use PCC does not authorize Gemini.
Configure a routing policy that explicitly authorizes that PCC provider as well;
the `localOnly` policy in the example above rejects remote requests.

The aggregate framework exports `OnDeviceAi` and the
[cancellable callback bridge](../apple-bindings/README.md), so Swift screens do
not need to implement raw Kotlin `Flow` collection. Retain the stream operation
until `onFinished`; cancellation cleanup is asynchronous. Exported Kotlin generic
APIs do not automatically provide Swift Codable/async facades.

## KMP applications and Kotlin core ownership

The unreleased Gradle-only iOS modules let KMP applications use their own dynamic
framework with an ordinary `iosMain` dependency and Kotlin provider factory.
See the [Gradle iOS guide](../docs/ios-gradle.md). This path requires no SDK
SwiftPM package, custom Swift backend or specially named umbrella framework.
Native Swift applications use the standalone SwiftPM products above.

The older [app-owned-core companion workflow](../docs/releases/apple-distribution.md#app-owned-kmp-core)
describes the published `0.1.0-alpha1` integration. Its export/build steps are
specific to that earlier distribution and are not required by the new native
Gradle artifacts, which still await their next-alpha publication.

## Downloaded models

The separate `OnDeviceAILiteRT` Swift product implements `LiteRtBackend` with
`LiteRTNativeBackend()`. Use it as the backend for `LiteRtProvider`, with a trusted
installed model and shared `LocalInferenceResources`.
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
`OnnxNativeBackend()`. Use it as the backend for `OnnxEmbeddingProvider`, alongside
a trusted ONNX graph, matching vocabulary, and the same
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

## Maintainer/developer source checkout

The commands below develop the nested local `apple/Package.swift`. Native Swift
users installing the published root package do not need these steps.

### Prepare the local bridge and SDKs

From the repository root, with the pinned Kotlin toolchain and Xcode 27 SDK:

```sh
python3 apple/scripts/prepare-onnx.py
./gradlew :adapter-apple:syncAppleFramework
```

The sync task creates the ignored `apple/Frameworks/OnDeviceAI.xcframework` consumed
by the nested package's local binary target. The packaging-only `apple-bindings`
module aggregates the shared contracts and providers into one framework; the
original sync task remains an alias. Generated frameworks and build directories
must not be committed.

The ONNX preparation script downloads the official Microsoft ONNX Runtime 1.24.3
NuGet archive, verifies both archive layers against pinned SHA-256 hashes, and
extracts its unchanged static XCFramework. Supply `--archive` to use an already
downloaded official archive. It retains upstream license notices in the
`OnDeviceAIOnnx` product. The framework remains ignored build input.

The [distribution workflow](../docs/releases/apple-distribution.md) documents
Release production, local consumer checks and preparation of the published root
feed. Source-checkout build success alone does not establish hosted consumption.

### Swift tests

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
The runner executes tests sequentially and bounds the SDK `xcodebuild` command to
900 seconds (15 minutes). Expiry or interruption fails the run and requests
termination of its own build process group, then shuts down and removes its own
simulator. It accepts an optional package-directory/scheme pair for the separate
trained-model validation package.
