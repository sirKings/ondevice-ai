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

The fixture disables Kotlin/Native compiler caches to bound validation disk
usage when linking the embedded native runtimes. This is a resource choice for
the acceptance project, not an SDK linkage setting or a consumer requirement.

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
