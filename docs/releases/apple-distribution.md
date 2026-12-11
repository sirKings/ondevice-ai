# SwiftPM release and KMP iOS distribution

The selected alpha is `io.github.sirkings.ondeviceai` / `0.1.0-alpha1`.
The two consumer paths have different Kotlin framework owners:

- A native Swift app uses a self-contained Swift Package with a prebuilt core.
  Its consumer build invokes no Gradle and uses no checkout fallback.
- A KMP app consumes Maven KLIBs, exports them through its own `OnDeviceAI`
  umbrella and compiles the Swift companion against that single core.

The source repository has been public since 10 December 2026. The native SwiftPM
[`0.1.0-alpha1` prerelease](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha1)
was published on **11 December 2026 at 05:45:59 UTC**, with all three binary assets.
Its tag resolves to the frozen source commit
`b61a3a27fd22a889ca1f7d9c0eab4b9da6af780a`. An independent Swift-only consumer
resolved the public exact version and passed **six tests with zero failures**,
with normal process exit and owned-simulator cleanup. The
[public package receipt](../../validation/releases/results/2026-12-11/public-package-release.json)
records the release, asset checks and consumer evidence. See the
[Apple installation guide](../../apple/README.md#install-with-swift-package-manager)
for the consumer path.

The KMP app-owned companion remains a separate preparation path. This experimental
alpha's hosted Swift acceptance establishes package consumption; final signed-app
embedding, minimum-OS qualification, real model generation and broader hardware
acceptance remain separate checks. Maven consumption has its own release evidence.
The preparation tools themselves do not upload, sign or tag artifacts.

## Matrix and inputs

The package declares iOS 17+ and contains ARM64 device/simulator slices. Tests
use iPhone 17 / iOS 27.2 simulators. Minimum-OS, Intel simulator, Catalyst, macOS
and physical-hardware qualification are not established. Extra ONNX slices do
not expand the first-party matrix. Real Foundation Models generation needs iOS
26+, eligible Apple Intelligence hardware/settings and ready models. PCC needs
iOS 27+, eligible hardware/region and Apple's assigned managed entitlement;
simulator package acceptance does not establish that access.

Maintainers need macOS, JDK 17, Xcode 27.2, the pinned Kotlin/Gradle toolchain and
cached dependencies. The producer uses Gradle offline. SDK archives and
[notice evidence](../../validation/notices/README.md) must already exist;
packaging downloads neither SDKs nor weights.

## Standalone Swift release

On 10 December, `producer-release-01` produced a fresh Release framework and
`standalone-release-01` packaged it with the verified native and Kotlin notice
bundles. Its independent Swift-only consumer passed **six tests with zero
failures**, using those packaged archives with no SDK checkout fallback.
The candidate contains **167 file records and 152 resource records**. Its new
`OnDeviceAI.xcframework.zip` is **6,996,482 bytes**, SHA-256
`5eba9da85409fa148a1d6153bb7be21dbe2acab408de3783521b0ec7d6b8e2b4`.
The ONNX and LiteRT ZIPs retain their official pins. Producer provenance,
source-input records and the candidate manifest remain in the corresponding
ignored `build/apple-distribution/` directories. This 10 December result is the
local candidate check; the public-package acceptance on 11 December is recorded
below. Neither establishes final signed-app acceptance.

The published [release assets](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha1)
have server-reported sizes matching `standalone-release-01`. Their SHA-256 digests
match both that candidate and the root manifest:

- `OnDeviceAI.xcframework.zip`: **6,996,482 bytes**, SHA-256
  `5eba9da85409fa148a1d6153bb7be21dbe2acab408de3783521b0ec7d6b8e2b4`.
- `onnxruntime.xcframework.zip`: **50,209,008 bytes**, SHA-256
  `c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142`.
- `CLiteRTLM.xcframework.zip`: **94,534,683 bytes**, SHA-256
  `ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7`.

For another preparation, choose new output directories:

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
Maintainers can add this prepared directory as a local Xcode package. Native
Swift consumers use the published root package. The native
[sample](../../samples/ios/README.md) shows global initialization and streaming.

`OnDeviceAINotices.directoryURL` exposes the supplied evidence. The current
candidate includes **21 original Kotlin/runtime attribution records**, stored as
17 content-addressed objects plus their manifest and index, and reviewed
[native source-access information](../../validation/notices/native-source-information.md).
The local and public Swift consumers checked these resources, including the exact
native source-information bytes. This does not establish per-symbol vendor attribution
or downstream app compliance. All three archives are included; product selection
does not prove lazy downloads. Exporting session/structured types does not
automatically provide ergonomic Swift Codable/async façades for Kotlin generics
and lifecycle APIs.

The [isolated Swift consumer](../../validation/consumers/apple-swift/README.md)
checks pins and the complete file inventory before testing synthetic streaming,
cancellation, unavailability, public structured/session/retrieval entry points,
three-product coexistence and notice access. It loads no trained model and makes
no cloud request. Simulator ownership/cleanup and test deadlines are bounded.
The SDK Xcode command has a 900-second wall-clock limit and an explicit result
bundle; successful process exit remains required. The separate sample-app test
limit stays at 1,200 seconds. Native coexistence testing allows 30 seconds for
the first cold ONNX SDK initialization; this is not a model-load performance
guarantee.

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
It is not an independently installable hosted SwiftPM product for KMP apps.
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

The existing repository root is the published native Swift feed location. The
`monorepo-release-01` overlay was generated from `standalone-release-01` and
contains **164 bound files, six explicit `apple/Sources` targets, three remote
binary/checksum references and zero package dependencies**. Applying it added
152 files; the other 12 existing files were already byte-identical. The root
`Package.swift` and generated notice resources are included in the published tag.
The generator's saved plan retains its original `prepared_not_applied` status;
the subsequent application is a separate operation.

To reproduce preparation in a new ignored directory:

```sh
python3 apple/scripts/prepare_swift_feed.py \
  --candidate build/apple-distribution/standalone-release-01 \
  --release-base-url https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1 \
  --layout monorepo --output build/swift-feed/monorepo-review-1

swift package --package-path build/swift-feed/monorepo-review-1 dump-package \
  > build/swift-feed/monorepo-review-1-dump.json
```

The earlier 8 December `monorepo-01`/`monorepo-02` overlays contained 144 bound
files and had separate local manifest/fixture-test proof. Those counts and the
older `standalone-02` package remain historical. The refreshed overlay adds the
Kotlin attribution resources and native source-information document. Ordinary
Swift sources still match repository originals. Hash-bound upstream notice text
ZIP resources remain unchanged, while the three SDK XCFramework ZIPs are not
copied into Git. Raw manifest dumps stay in ignored local output. The historical
[delivery receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
retains the earlier preparation proof.

On 11 December, the
[hosted consumer](../../validation/consumers/apple-swift/README.md#hosted-swiftpm-acceptance)
resolved `https://github.com/sirKings/ondevice-ai.git` at exact version
`0.1.0-alpha1`, with no local binary or SDK source-checkout fallback. Its
`Package.resolved` revision matched F3 before and after testing and remained
unchanged. The public manifest's three asset URLs and checksum pins matched the
reviewed release inputs. All **six tests passed**, with zero failures or
unfinished tests, successful `xcodebuild` exit and successful owned-simulator
cleanup on iPhone 17 / iOS 27.2.

This check exercised synthetic streaming, cancellation, unavailability, public
contract access, native-product coexistence and notice resources. It loaded no
trained model, made no cloud request and used no physical device. It does not
establish Foundation Models/PCC eligibility, model quality, minimum-OS behavior
or signed-app framework embedding. The
[public package receipt](../../validation/releases/results/2026-12-11/public-package-release.json)
binds the release and acceptance results; [public delivery](public-delivery.md)
tracks the remaining application and release checks. Earlier local manifest
parsing and candidate results above remain dated preparation evidence.

POM metadata and namespace declarations remain separate from staging. The
signed-in portal now verifies `io.github.sirkings`; the explicit candidate may
declare `release.namespaceConfirmed=true`, while defaults remain unset. The
earlier namespace-negative check remains historical. The 8 December Maven
selection `build/maven-staging-alpha-docs-04` passed staging, required-documentation
audit, metadata validation and full ktlint: all 88 documentation archives have
verified module identity, and all 88 POMs match the selected public fields with
personal email absent. It is separate from the refreshed Apple consumer selection.
The [10 December notice stage](../../validation/releases/results/2026-12-10/documentation-frontend-stage.json)
records the later frontend notice correction and delivery checks; the older
stage does not describe that updated bundle. Neither documentation shape checks
nor retained notices establish universal source correspondence or a new ABI
pass. No remote destination or signing flow is enabled by coordinate overrides. See
[alpha readiness](alpha-readiness.md) for final source/history, notices, consumers,
signing and device gates.
