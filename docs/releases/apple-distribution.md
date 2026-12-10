# Local Swift and KMP iOS distribution candidates

The selected alpha is `io.github.sirkings.ondeviceai` / `0.1.0-alpha1`.
The two consumer paths have different Kotlin framework owners:

- A native Swift app uses a self-contained Swift Package with a prebuilt core.
  Its consumer build invokes no Gradle and uses no checkout fallback.
- A KMP app consumes Maven KLIBs, exports them through its own `OnDeviceAI`
  umbrella and compiles the Swift companion against that single core.

These are local candidates, not public packages. The parent Central namespace is
verified, while publisher setup, complete notices/source mapping, final signed-app
embedding and broader device acceptance remain separate gates. No artifact is
uploaded, signed or tagged by this workflow.

## Matrix and inputs

The package declares iOS 17+ and contains ARM64 device/simulator slices. Tests
use iPhone 17 / iOS 27.2 simulators. Minimum-OS, Intel simulator, Catalyst, macOS
and physical-hardware qualification are not established. Extra ONNX slices do
not expand the first-party matrix.

Maintainers need macOS, JDK 17, Xcode 27.2, the pinned Kotlin/Gradle toolchain and
cached dependencies. The producer uses Gradle offline. SDK archives and
[notice evidence](../../validation/notices/README.md) must already exist;
packaging downloads neither SDKs nor weights.

## Standalone Swift candidate

```sh
python3 apple/scripts/build_distribution_framework.py standalone \
  --output build/apple-distribution/producer-review-1

python3 apple/scripts/package_distribution.py standalone \
  --framework apple-bindings/build/XCFrameworks/release/OnDeviceAI.xcframework \
  --provenance build/apple-distribution/producer-review-1/provenance.json \
  --onnx-archive /path/to/Microsoft.ML.OnnxRuntime.1.24.3.nupkg \
  --litert-archive /path/to/CLiteRTLM.xcframework.zip \
  --native-notices validation/notices/build/native-review-1 \
  --kotlin-notices validation/notices/build/runtime-review-1 \
  --version 0.1.0-alpha1 \
  --output build/apple-distribution/standalone-review-1

validation/consumers/apple-swift/run.sh \
  build/apple-distribution/standalone-review-1
```

Use new output directories; packaging requires their parent to exist. The fixed
producer runs the Release task, fingerprints physical main-source inputs before
and after the build, and records source/toolchain/log/tree hashes. It includes
ignored files in those source roots. This is worktree-candidate evidence, not a
clean, hermetic or independently attested build.

The packager checks provenance against exact bytes, module/header identity,
ARM64 static-object platforms, allowed files and recognized private paths.
Release optimization remains a producer assertion. KLIB normalization and final
DWARF path remapping are separate compiler settings; neither binary patching nor
a private-path exception is used.

Output contains `Package.swift`, local `Artifacts/*.xcframework.zip` targets,
Swift sources, resource-backed native notices, `LICENSE` and `distribution.json`.
ONNX/LiteRT archives retain their exact pins. The first-party ZIP is deterministic.
Swift users add this prepared directory as a local Xcode package. The native
[sample](../../samples/ios/README.md) shows global initialization and streaming.

`OnDeviceAINotices.directoryURL` exposes the supplied evidence. Its presence does
not establish complete Kotlin/native attribution, corresponding source or app
compliance. All three archives are included; product selection does not prove
lazy downloads. Exporting session/structured types does not automatically provide
ergonomic Swift Codable/async façades for Kotlin generics and lifecycle APIs.

The [isolated Swift consumer](../../validation/consumers/apple-swift/README.md)
checks pins and the complete file inventory before testing synthetic streaming,
cancellation, unavailability, public structured/session/retrieval entry points,
three-product coexistence and notice access. It loads no trained model and makes
no cloud request. Simulator ownership/cleanup and test deadlines are bounded.

## App-owned KMP core

Default coordinates remain provisional snapshots. Explicit overrides stage the
alpha separately, without replacing the earlier snapshot repository:

```sh
./gradlew --offline -Prelease.group=io.github.sirkings.ondeviceai \
  -Prelease.version=0.1.0-alpha1 \
  -Prelease.stagingDirectory=build/maven-staging-alpha stageLibraries

python3 validation/consumers/audit_staging.py \
  --repository build/maven-staging-alpha \
  --group io.github.sirkings.ondeviceai --version 0.1.0-alpha1

python3 apple/scripts/build_distribution_framework.py kmp \
  --output validation/consumers/apple-kmp/build/producer-review-1

validation/consumers/apple-kmp/verify_host.sh \
  validation/consumers/apple-kmp/build/producer-review-1/provenance.json \
  validation/notices/build/runtime-review-1
```

The producer's `kmp` mode builds the maintained fixture, not an arbitrary app.
The [fixture](../../validation/consumers/apple-kmp/README.md) shows exclusive SDK
resolution, explicit exports and the required `OnDeviceAI` umbrella base name.
Arbitrary framework-module aliases are not supported by this generator.

Its fingerprint also covers the selected staged SDK bytes. The generated
Apple-only companion has one app-owned Kotlin binary and no LiteRT/ONNX resolver.
Do not combine it with the standalone aggregate. Its runtime test checks provider
identity, shared Swift/Kotlin global initialization and idle shutdown without
inference. Generic simulator/device builds are compile/link evidence.

Before each Release link/assembly, `verifyStagedSdkInputs` binds every SDK KLIB
resolved by the two main iOS compile configurations to its exact staged GAV file
and SHA-256. It runs even when compilation is up to date. The local proof covers
24 resolved inputs and a warm-cache missing-file failure with exact restoration.

## Root feed preparation

Optional `--release-base-url` emits a draft remote manifest with final checksums;
it uploads nothing and does not verify reachable URLs. It uses the prepared
package's source layout, not this monorepo's root layout.

The maintainer selected the existing repository root for the native Swift feed.
Prepare its separate overlay without applying files to the checkout:

```sh
python3 apple/scripts/prepare_swift_feed.py \
  --candidate build/apple-distribution/standalone-02 \
  --release-base-url https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1 \
  --layout monorepo --output build/swift-feed/monorepo-review-1

swift package --package-path build/swift-feed/monorepo-review-1 dump-package \
  > build/swift-feed/monorepo-review-1-dump.json
```

The real overlay contains 144 bound files, six explicit `apple/Sources` targets,
three remote binary/checksum references and zero package dependencies.
`monorepo-02` is byte-identical to the `monorepo-01` overlay that passed
`dump-package`; all 22 focused feed tests pass. Ordinary sources match repository
originals. Hash-bound upstream notice text ZIP resources remain unchanged, while
the three SDK XCFramework ZIPs are not copied into the feed. Raw manifest dumps
stay in ignored local output; share the sanitized
[delivery receipt](../../validation/releases/results/2026-12-08/public-delivery.json).

The root manifest and generated notice resources remain unapplied in the working
checkout. URLs are planned, not checked or uploaded. Local manifest parsing
performs no dependency resolution or binary download and does not establish
public reachability. See [public delivery](public-delivery.md) for the remaining
asset, tag, publisher and signed-app gates.

POM metadata and namespace declarations remain separate from staging. The
signed-in portal now verifies `io.github.sirkings`; the explicit candidate may
declare `release.namespaceConfirmed=true`, while defaults remain unset. The
earlier namespace-negative check remains historical. The later documented Maven
selection `build/maven-staging-alpha-docs-04` passed staging, required-documentation
audit, metadata validation and full ktlint: all 88 documentation archives have
verified module identity, and all 88 POMs match the selected public fields with
personal email absent. It is separate from the earlier Apple consumer selection.
Generated documentation asset attribution remains open, including seven
JavaScript files and ten fonts in core; the documentation shape pass is not
clearance or a new ABI pass. No remote destination or signing flow is enabled
by coordinate overrides. See
[alpha readiness](alpha-readiness.md) for final source/history, notices, consumers,
signing and device gates.
