# Independent Gradle iOS native consumer

This acceptance fixture installs only Gradle SDK dependencies. It owns the
arbitrarily named **dynamic** `ConsumerCore` framework and exports only its own
test entry point. It has no Swift package, SDK umbrella, SDK checkout dependency,
manual bridge, local-project substitution, or Maven Local fallback.
Its `iosMain` selects `adapter-apple-ios` and `adapter-onnx-ios`; their shared
contract modules arrive transitively.

Prepare a new ignored directory, selecting the exact Maven repository and GAV:

```sh
python3 validation/consumers/kmp-ios-native/prepare.py prepare \
  --sdk-group dev.ondevice.ai --sdk-version 0.1.0-SNAPSHOT \
  --sdk-repository /absolute/path/to/staged/maven/repository \
  --output build/kmp-ios-native-consumer-01
```

The command copies the wrapper, version catalog, fixture sources, and one tiny
authored ONNX graph. `consumer-inputs.json` binds every original and copied file.
Only the selected SDK group resolves from the explicitly selected repository;
Maven Central remains available for ordinary Kotlin/coroutines/Okio dependencies.
The preparer performs no dependency resolution or build.

From the prepared directory, using JDK 17:

```sh
./gradlew linkDebugFrameworkIosArm64 linkDebugFrameworkIosSimulatorArm64 \
  --no-daemon --no-configuration-cache --console=plain
```

The fixture uses the compiler's default native caching. Keep free disk space
for compiler caches and native linking as well as any runtime model cache.
Earlier fixture revisions set `kotlin.native.cacheKind=none`; Kotlin 2.4.21
reports that property as unsupported, so it has been removed. Those recorded
successful runs did not establish that compiler caches were disabled.

`verifyResolvedSdkInputs` confirms both native bridge classifiers resolve
transitively, records all SDK KLIB hashes, checks embedded static archive
signatures, and rejects publisher home paths in cinterop manifests. Its receipt
is `build/acceptance/resolved-sdk-inputs.json`.

The minimal Swift executable imports only `ConsumerCore`. Compile the simulator
executable from the prepared directory (these are normal own-framework flags):

```sh
SDK_PATH="$(xcrun --sdk iphonesimulator --show-sdk-path)"
FRAMEWORK_DIRECTORY="$PWD/build/bin/iosSimulatorArm64/debugFramework"
xcrun swiftc -parse-as-library -target arm64-apple-ios17.0-simulator \
  -sdk "$SDK_PATH" -F "$FRAMEWORK_DIRECTORY" -framework ConsumerCore \
  -Xlinker -rpath -Xlinker "$FRAMEWORK_DIRECTORY" \
  swift/main.swift -o build/ConsumerApp
xcrun simctl spawn SIMULATOR_ID "$PWD/build/ConsumerApp" "$PWD/assets/tokens.onnx"
```

Success prints `KMP_IOS_NATIVE_CONSUMER_PASS`. The test-only Kotlin `runBlocking`
entry point checks global initialization, local Apple availability, PCC missing
entitlement, the original native notice/source-information hashes, real authored
ONNX embeddings, explicit unload, and released memory. It performs no Apple text
generation, trained-model download, cloud request, or physical-device test.
Application UI code should use its own coroutine scope and suspend APIs.

Check the declared input hashes before and after execution using the original
plan SHA printed during preparation:

```sh
python3 validation/consumers/kmp-ios-native/prepare.py check \
  --directory build/kmp-ios-native-consumer-01 --expected-plan-sha256 PLAN_SHA256
```

Generated `build/`, `.gradle/`, and `.kotlin/` directories are allowed after a
build; additional consumer source/build inputs are rejected. This checker reads
the prepared inputs and does not reread SDK sources.

## Opt-in trained LiteRT and ONNX coexistence

Add `--with-litert` to preparation to select `adapter-litert-ios` as a third
ordinary Gradle dependency. This profile copies a separate test-only Kotlin/Swift
entry point, a bounded host runner, and the reviewed Qwen model lock. It never
copies or downloads model weights. Build the same two framework tasks and compile
the same Swift main, naming the simulator executable
`build/ConsumerApp-iosSimulatorArm64`. Then run the copied host runner:

```sh
python3 run_trained.py --model /absolute/path/to/installed/model.litertlm \
  --expected-plan-sha256 PLAN_SHA256 \
  --runtime com.apple.CoreSimulator.SimRuntime.iOS-27-2
```

The external asset must match the copied Qwen2.5-1.5B INT8 lock: 1,597,922,856
bytes and SHA-256 `c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e`.
The host runner verifies the complete pin before and after execution; the Native
entry point checks the model size and emits `TRAINED_QWEN_SIZE_PASS`. It keeps the authored
ONNX model loaded while testing trained LiteRT text generation, native JSON-schema
generation, cancellation after the first text chunk and callback drain, explicit
unload/reload, further generation, and repeat ONNX embeddings. Both providers
share one memory budget; final reservations must return to zero.

The app also checks that native CPU cache files appear under its own
`Caches/OnDeviceAI/LiteRT` tree and that no cache beside the installed model is
created or changed. After successful unload, it removes only its newly created
cache bucket. The test preserves pre-existing model-directory caches.

Only fixed stage markers are printed; generated text is checked in memory.
Success prints `KMP_IOS_TRAINED_LITERT_ONNX_PASS`. The runner checks each fixed
marker exactly once, independently of cross-runtime stdout buffering. It creates
one disposable simulator, permits five minutes for first boot and eleven minutes
for the app process, and always shuts down/deletes only its recorded UUID. Reports
bind both host model hashes and all 15 copied input hashes. The fixture reserves
6 GiB of free validation disk space before starting, including native cache space.
The coroutine deadline is ten minutes with shorter generation deadlines; the host
process deadline also covers native initialization or teardown that can block.
This profile is an explicit simulator acceptance run, not an ordinary unit test
or UI integration example.

## Strict positive Apple model acceptance

Prepare with `--with-apple-model` instead of `--with-litert` to require actual
Apple model generation. The profiles are mutually exclusive. This 15-input
fixture still resolves only the selected Maven SDK group, owns a dynamic
`ConsumerCore`, and installs no Swift package or downloaded model weights.

The Kotlin diagnostic calls the public `IosAppleBackend.status` callback to
retain `AppleAvailability` and the bridge's context value. It allows 30 seconds
for readiness and waits 500 ms between completed `NOT_READY` probes. Disabled,
unsupported, entitlement, and quota states fail immediately. Unavailable context
values may be the bridge's positive placeholder; only `AVAILABLE` context is
used for inference. No availability or model-setting override is applied.

After readiness, `AppleProvider.onDevice()` is the only registered provider.
`OnDeviceAi.initialize(..., policy = localOnly(maxAttempts = 1))` must produce a
visible nonblank stream and one successful completion through `apple-on-device`,
then a second normal generation on the same initialized runtime, and a small
native JSON-constrained response. There is no generation retry or cloud fallback.
Only readiness transitions, provider identity, timing, and output counts are
printed. Prompts and generated text stay out of the log.

Build both framework slices as above, then package ordinary UIKit applications
using only the consumer-owned framework. The reviewed Info.plist is a declared
input. The helper links with UIKit, embeds only `ConsumerCore.framework`, bundles
the tiny authored ONNX asset, and signs the copied framework and app ad hoc for
local validation. It does not use an account, private signing key, or SwiftPM.
Original framework bytes remain unchanged; the normal embed signatures and all
packaged bytes are recorded separately.

```sh
python3 run_apple.py --expected-plan-sha256 PLAN_SHA256 --build-app iosArm64
python3 run_apple.py --expected-plan-sha256 PLAN_SHA256 --build-app iosSimulatorArm64
python3 run_apple.py --expected-plan-sha256 PLAN_SHA256 \
  --runtime com.apple.CoreSimulator.SimRuntime.iOS-27-2 \
  --name apple-model-27-2-01
```

The same app can be tested separately on iOS 27.0 with a new evidence name.
The runner creates its own iPhone 17 simulator, installs and launches the app,
bounds first boot and the app process to five minutes each, and cleans only its
UUID. Handled termination signals trigger bounded cleanup; repeated signals are
ignored during cleanup. A pass requires confirmed simulator absence, unchanged
15 input hashes and packaged bytes, every positive marker, no explicit failure
diagnostic, typed readiness, actual nonblank output counts, local provider
identity, and process exit zero. Unavailable is a **failure**, never a skip.

The strict profile uses a normal UIKit application/scene lifecycle and starts
work after its scene becomes active. Test-only synchronous Kotlin `runBlocking`
entry points run on a background queue while the main application run loop stays
free. Bare console executables are not the strict Apple model host. Application
UI integrations should use suspend APIs in their own coroutine scope.
