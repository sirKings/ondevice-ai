# Contributing

This repository is an early KMP library foundation. Start with a focused issue or
design discussion for changes to public contracts, privacy rules, or persistence.

## Development

Install JDK 17 and Android SDK 36, and use the checked-in Gradle wrapper. Both the
Gradle daemon and Kotlin compiler toolchain select JDK 17. Apple tests
also need macOS, a compatible Xcode, and an installed ARM64 iOS simulator runtime.
Set `ANDROID_HOME` or configure `sdk.dir` in your ignored `local.properties`.

Run `./gradlew jvmTest testAndroidHostTest ktlintCheck koverVerify` for shared tests,
Android host tests, formatting checks, and the JVM line-coverage gate. On macOS,
also run `./gradlew iosSimulatorArm64Test compileKotlinIosArm64 checkKotlinAbi`.
`./gradlew check` runs the complete locally supported checks.

Changes to the Apple Swift companion additionally require Xcode 27 SDK compilation
and `apple/scripts/test.sh` after `./gradlew :adapter-apple:syncAppleFramework`.
The script needs an installed iOS 27+ runtime and uses a disposable simulator.

Use `./gradlew ktlintFormat` to format changes. All public declarations need KDoc,
explicit visibility, and explicit types. Add deterministic behavioral tests for
success, expected failure, cancellation, and privacy boundaries where applicable.
Virtual-time tests do not replace real concurrency or native-device tests.

## Compatibility

Public API snapshots are tracked in each module's `api` directory. Review the
diff before running `./gradlew updateKotlinAbi`; do not refresh snapshots merely
to make a failing check pass. The 0.x API can evolve, but changes must be explicit.
Source, binary, behavioral, database, and vector-index compatibility are separate.

## Provider implementations

Providers must report their actual execution destination, expose content-free
availability probes, respect cancellation, and release resources. Remote token
counting is remote data processing. Never embed production cloud secrets in a
mobile artifact. Provider refusals and authentication failures are terminal;
routine fallback cannot bypass them. Use the test kit and the contracts in
[docs/architecture.md](docs/architecture.md).

## Pull requests

Explain the problem, the resulting behavior, and validation. Keep unrelated
refactoring separate. Never attach private prompts, documents, embeddings, keys,
or sensitive device logs to public issues or test fixtures. Contributions are
licensed under the repository's Apache-2.0 license.
