# Contributing

This repository is an early KMP library foundation. Start with a focused issue or
design discussion for changes to public contracts, privacy rules, or persistence.

## Development

Install JDK 17 and Android SDK 36, and use the checked-in Gradle wrapper. Both the
Gradle daemon and Kotlin compiler toolchain select JDK 17. LiteRT-LM host tests
also require JDK 25 to load the upstream SDK's class files; set `JDK25_HOME` when
that installation is outside Gradle's usual discovery paths. The Compose sample
requires Android SDK 37.1. Python validation tools use Python 3.12 in CI.
Apple tests also need macOS, a compatible Xcode, and an installed ARM64 iOS
simulator runtime.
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

## Local verification and CI usage

Start with the tests closest to the change. For example, run a module's `jvmTest`
task for shared behavior or the native sample fixture tests for a SwiftUI change.
Broaden verification when the change crosses module/platform boundaries, affects
packaging, or produces a failure that a focused check cannot resolve. The full
candidate matrix remains required before release.

Keep work in small local commits and push a tested batch. Use the ordinary CI
scope selection for documentation and new result receipts instead of a skip-CI
commit marker: the inexpensive validation and secret guard should still run.
Code, configuration and workflow changes receive the full hosted checks. A
manual full run is available for release-candidate verification.

Protected branches should require the always-run `validation` check along with
the applicable build checks. GitHub treats a conditionally skipped job as a
successful check, so requiring the heavy jobs alone does not enforce validation.
See [GitHub's required-check guidance](https://docs.github.com/en/pull-requests/how-tos/merge-and-close-pull-requests/troubleshooting-required-status-checks).
Treat CI scoping, scanner pins and reviewed findings as security-sensitive
policy, and require maintainer review for changes.

Secret scanning checks a committed revision and reachable Git history. Run it
after committing the intended snapshot and before pushing:

```sh
python3 validation/security/guard.py --repo . --revision HEAD \
  --output validation/security/build/pre-push-review
```

Choose a new output directory for each review. Reports and verified tool caches
stay under ignored `build/` directories. Resolve new findings before pushing;
the exact reviewed prose exceptions do not authorize additional exceptions or
inline scanner suppression. See the [secret-scanning guide](validation/security/README.md)
for the pinned tools, report scope and limitations.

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

## Share the project

The [community launch kit](docs/community/README.md) contains platform-specific
announcement drafts, an introductory tutorial, media and submission guidance.
Keep alpha status and device/provider requirements visible when sharing examples.
