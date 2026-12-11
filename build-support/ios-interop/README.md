# iOS native archives for Gradle consumers

This is maintainer build support. Applications consume an `adapter-apple-ios`,
`adapter-onnx-ios`, or `adapter-litert-ios` Gradle dependency. Each brings its
shared contract module transitively. These native modules are excluded from the
standalone Swift Kotlin umbrella to avoid bundling the same vendor runtime twice.
Applications consume the native adapter's Gradle
dependency; they do not run these producers, install SwiftPM products, or build
an additional Kotlin framework. The application owns one **dynamic** KMP
framework (`isStatic = false`, Kotlin's default). Static framework assembly drops
the Foundation Models weak-link requirements before the final application link.

The adapter build invokes `prepare_native_bridge.py` lazily for the selected
`iosArm64` or `iosSimulatorArm64` cinterop task. Android and JVM tasks do not
compile Swift or open/download an iOS runtime archive. Native archives are
embedded in the target's `cinterop-nativeBridge` KLIB. The C ABI contains no
Kotlin runtime. Kotlin documents `staticLibraries` as experimental; its
[definition-file reference](https://kotlinlang.org/docs/native-definition-file.html#include-a-static-library)
describes archive embedding and automatic final linking.

## Maintainer inputs

Apple bridge builds currently require macOS and Xcode 27.2 (Swift 6.4.2) to compile
the SDK's guarded Foundation Models/PCC APIs. Producer sources are
`apple-bridge/Sources/*.swift`, the public C header/module map, and the shared
constraint parser in `apple/Sources/OnDeviceAIConstraints/ConstraintSchema.swift`.
The archive targets iOS 17. Foundation Models strong autolinking is suppressed
at Swift compile time; the library-owned `.def` carries
`-weak_framework FoundationModels`. Every call remains subject to OS/device
availability, and the PCC entitlement remains the app's responsibility.

ONNX uses only the reviewed official Microsoft 1.24.3 static archive. No Gradle
task downloads it. The default local input is
`build/native-ios-cache/onnxruntime.xcframework.zip`, written by an explicit
`apple/scripts/prepare-onnx.py --cache-inner-archive` preparation run.
For a clean checkout, download the exact official NuGet URL from
`validation/dependencies/native-components.json` yourself, then pass its local
path (or the original inner XCFramework ZIP):

```sh
./gradlew :adapter-onnx-ios:compileKotlinIosSimulatorArm64 \
  -Pios.onnx.archive=/absolute/path/microsoft.ml.onnxruntime.1.24.3.nupkg
```

The preparer checks the pinned size and SHA-256 before extraction, verifies the
retained original LICENSE and ThirdPartyNotices, extracts only the selected
static binary/header set, and slices ARM64 for the correct platform. It never
uses a publisher's installed runtime as an unverified fallback. The generated
`OnnxIosRuntimeNotices` iOS API exposes the original text, its digests, and the
upstream source URL to application developers without another download.

LiteRT uses the reviewed, source-built **static CPU** bundle. The default input is
`build/native-ios-cache/litertlm-0.20.0-ios-cpu1`, populated by the explicit
`python3 build-support/litert-static/prepare_bundle.py` preparation command.
Override it with `-Pios.litert.staticBundle=/absolute/path/to/bundle` when reviewing
a local copy. There is no dynamic vendor framework fallback. The retained inventory in
`litert-notices/inventory.json` binds the exact bundle manifest. The helper checks
the source commit, C API version, selected platform archive, C headers, and
portable system linker options before embedding the archive. Internal upstream
symbols are localized in the reviewed bundle so ONNX and LiteRT can share the
same final app image.

`prepareLiteRtIosNotices` needs only the retained original notice objects in this
checkout and can run on Linux without native binaries. Its generated
`LiteRtIosRuntimeNotices` iOS API exposes all original UTF-8 bytes and hashes,
the original notice inventory, and source availability information. The retained
files include both static build inputs and configured header dependencies, with
their provenance scopes preserved. The portable generator and runtime test both
verify byte-for-byte delivery.

`bridge.def` contains producer-relative `libraryPaths`; `-Xproject-dir` is a
producer tool argument. Consumers need neither path. Device ARM64 and simulator
ARM64 archives are separate platform artifacts. Archive timestamps are normalized
using `ZERO_AR_DATE=1`.

## Focused checks

```sh
python3 -m unittest discover -s build-support/ios-interop -p 'test_*.py' -v
./gradlew :adapter-apple:iosSimulatorArm64Test :adapter-onnx:iosSimulatorArm64Test
./gradlew :adapter-apple-ios:iosSimulatorArm64Test :adapter-onnx-ios:iosSimulatorArm64Test
./gradlew :adapter-litert-ios:compileKotlinIosArm64 :adapter-litert-ios:iosSimulatorArm64Test \
  -Pios.litert.staticBundle=/absolute/path/to/reviewed/static/bundle
```

Simulator ONNX tests use small authored graphs from `native-test-fixtures/onnx`,
forwarded to the spawned process by the test task. These tests exercise the real
runtime, rather than a downloaded language model. Apple tests cover C ABI
contracts and availability/error/cancellation paths; they do not establish
eligible hardware, positive Apple Intelligence generation, or PCC service access.

`probe.py` isolates Swift+C static archive embedding and independent Kotlin
program/framework linking. `framework_probe.py` copies a generated cinterop KLIB
into a new consumer directory, then compares final ordinary Swift executable
links using static and dynamic KMP frameworks without SDK-specific flags. All
probe outputs must be new directories below this directory's ignored `build/`.
They perform no remote publication or physical-device inference.
