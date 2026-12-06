# Physical Android embedding acceptance

This standalone ARM64 instrumentation app consumes `adapter-onnx` through a
Gradle composite build. It stays outside the published library and the normal
root build. Its app/test packages are `dev.ondevice.ai.validation.embeddings` and
`dev.ondevice.ai.validation.embeddings.test`; neither APK requests INTERNET.
It has no launcher activity or personal-data permissions.

Use the [parent validation guide](../README.md) to prepare the pinned local model
assets and run the explicit device runner. The test APK receives those verified
assets under the ignored `app/build/verifiedAssets` directory. Model installation
streams into the target application's private files and verifies its size/digest
before atomic replacement. It does not read application documents or user data.

The four instrumentation tests cover reference tokens/vectors and padding,
retrieval and unchanged-source reuse, lifecycle/cancellation, and observational
latency/process-memory sampling. Each writes an independent JSON report to the
validation app's private files. Cancellation observations distinguish a request
before terminal acknowledgement from actual kernel entry, which the public
backend contract does not expose.

The process-memory snapshots are PSS/native-heap observations, not model-attributed
peaks. Load cache state is uncontrolled. The timing samples come from a debug
instrumentation app and are not production latency or energy guarantees. Device
clocks, animations, connectivity, thermal controls and battery settings are left
under the user's existing configuration.

The build uses AGP 9.3.1 with built-in Kotlin explicitly aligned to KGP 2.4.21,
matching the library's metadata. See the
[official alignment guidance](https://developer.android.com/build/migrate-to-built-in-kotlin#choose-a-kotlin-gradle-plugin-version).
AndroidX Test runner 1.7.0 and ext.junit 1.3.0 are test-only dependencies.
Compile/lint without any model or attached device from the repository root:

```sh
./gradlew -p validation/embeddings/android \
  :app:compileDebugAndroidTestKotlin :app:ktlintCheck
```
