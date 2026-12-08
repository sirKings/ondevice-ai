# Standalone Swift artifact consumer

This Swift-only package consumes the prepared `OnDeviceAIApple` standalone
distribution through its three SDK products and its notices product. It contains
no Gradle build and has no dependency on this checkout's `apple/` source package.
`ONDEVICEAI_SWIFT_PACKAGE_PATH` is mandatory; there is no fallback.

First prepare the private standalone release using
`apple/scripts/package_distribution.py`. Give this consumer the generated local
package root containing `Package.swift`, `distribution.json`, `Sources/`, and
`Artifacts/{OnDeviceAI,onnxruntime,CLiteRTLM}.xcframework.zip`. These must be the
verified local archives produced by the packager. Public repository, tag, release,
remote URL, and model-weight downloads are not prerequisites.

From the repository root, in an exclusive Xcode/simulator CPU window:

```sh
sh validation/consumers/apple-swift/run.sh /absolute/path/to/prepared/standalone
```

The runner checks the distribution kind and version, requires all three binary
targets to reference local archives, checks both SDK headers for the public
contracts used below, and copies only this consumer manifest and tests to a new
temporary directory. It records input archive SHA-256s in
`artifact-consumer-input.json`. The SDK and native source files are not copied
into the consumer. The existing bounded test harness creates, boots, and removes
its own iOS simulator and uses `CODE_SIGNING_ALLOWED=NO`; it never selects a
physical device. The temporary evidence path is printed and retained.

The XCTest target proves the following against those exact prepared artifacts:

- All three SDK products import and link together; Apple provider and unloaded
  LiteRT/ONNX backend constructors and cleanup work without model weights.
- The application-owned global runtime registers a scripted local provider
  without probing it, normalizes cumulative snapshots, and delivers completion.
- Cancellation is idempotent, delivers one terminal callback after collection
  drains, and allows the application to shut down its global runtime.
- An explicitly unavailable local provider fails without starting inference.
- Native JSON constraint/request, structured-generation options, session
  snapshot mutation, Unicode chunking, and embedding profile public APIs work.
- First-party and native notice resources can be located through the generated
  public `OnDeviceAINotices.directoryURL` API.

The typed Kotlin `structuredSchema<T>` serializer workflow is not represented as
a native Swift schema builder. The Swift fixture uses the public closed JSON
constraint vocabulary. The fixture does not establish native inference quality,
installed-model correctness, Foundation Models availability, physical-device
acceptance, signing, legal clearance, or public publication readiness. Its
classification is `artifact_smoke_not_device`.

The preparation checks can run offline without Swift, Xcode, Gradle, a simulator,
or a device. Their ZIP/header fixtures are authored text and contain no native
binaries or trained models:

```sh
python3 -m unittest discover -s validation/consumers/apple-swift -p 'test_*.py'
```

Source definition alone is not a passed consumer gate. Keep the actual simulator
test result and the generated input hash report before marking the gate passed.
