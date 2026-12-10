# OnDevice AI

An experimental Kotlin Multiplatform library for mobile inference, structured
output, local sessions and retrieval, licensed under Apache-2.0.

The selected first alpha is `io.github.sirkings.ondeviceai:*:0.1.0-alpha1`.
No Maven Central or public SwiftPM package has been published. Build from the
checkout and its examples; local build defaults remain
`dev.ondevice.ai:*:0.1.0-SNAPSHOT`. See the
[draft alpha release notes](docs/releases/alpha-release-notes.md) and
[experimental support scope](docs/support.md) for tested configurations and
remaining limitations.

## Quick start

Initialize once with your provider, then call `OnDeviceAi` from a coroutine.
This runnable fixture uses fixed synthetic output; add `runtime` and `testkit`
as project dependencies when trying it inside this checkout:

```kotlin
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.runtime.OnDeviceAi
import dev.ondevice.ai.testkit.ScriptedProvider
import kotlinx.coroutines.flow.flowOf

val local = ScriptedProvider(
    descriptor = ProviderDescriptor(ProviderId("demo-local"), ExecutionLocation.ON_DEVICE),
    streamBehavior = {
        flowOf(ProviderEvent.TextDelta("Hello"), ProviderEvent.Completed())
    },
)
OnDeviceAi.initialize(local)

// Inside a caller-owned coroutine:
when (val result = OnDeviceAi.generate("Say hello")) {
    is InferenceResult.Success -> println(result.value.text)
    is InferenceResult.Failure -> handleFailure(result.error)
}
```

`handleFailure` is application error handling. Use `OnDeviceAi.stream(prompt)`
for a cold `Flow<InferenceEvent>` with cumulative text updates. Initialization
registers providers; it does not download weights, load native models, or check
availability. Configure and load a real provider explicitly before using it.
The default policy is `localOnly()`.

The [sample applications](samples/README.md) show global initialization and
streaming with Android Compose, native SwiftUI, and Compose Multiplatform.
See the [runtime guide](runtime/README.md)
for configuration and lifecycle, or use `HybridAi` directly for instance-owned
dependency injection.

## Implemented

- Shared provider capabilities, availability, token budgets, typed results, and errors.
- Local-first routing with explicit remote-provider allowlists and fresh preflight checks.
- Cold coroutine streams with request/attempt identities and cumulative text updates.
- Bounded provider fallback before visible output, cancellation propagation, and protocol checks.
- Deterministic scripted providers and finite-stream conformance helpers.
- JVM, Android API 24+, iOS ARM64, and iOS ARM64 simulator build targets.
- Explicit API mode, checked-in ABI snapshots, ktlint, a JVM coverage gate, and CI.
- An Apple Foundation Models callback bridge and Swift companion for on-device AI and PCC.
- A Gemini cloud adapter with authenticated HTTPS proxy transport and bounded SSE decoding.
- An Android ML Kit system-model adapter with lifecycle guards and explicit OS-managed downloads.
- Verified, resumable app-managed model downloads with atomic installation.
- Shared estimated-memory admission and cancellable execution limits for local workloads.
- Explicit downloaded-model load/unload and bounded LiteRT-LM CPU inference bindings.
- Typed prompt generation, descriptor-derived schemas, strict validation, and bounded syntax repair/correction.
- Explicit native schema negotiation and constrained decoding paths for LiteRT, Gemini, and Apple.
- Versioned chat sessions, bounded rolling context, and explicit local-only memory compression.
- Transactional SQLDelight session persistence with complete source turns and summary provenance.
- Unicode-safe document chunking, local embedding contracts, and versioned exact vector retrieval.
- Atomic SQLite vector indexing and per-provider budgeted RAG generation with source citations.
- Native ONNX CPU embeddings with exact ASCII WordPiece budgets and shared resource admission.

The [Apple companion](apple/README.md) compiles against the real SDK, with simulator
tests for the bridge and eligibility/error handling. Live inference on eligible
hardware and entitled PCC access remain device-validation requirements. The
[Gemini adapter](adapter-gemini/README.md) uses an application-owned proxy that
keeps Google credentials off mobile devices; its protocol is tested with synthetic
responses. The [Android system adapter](adapter-mlkit/README.md) compiles against
the real ML Kit SDK and has host tests for its protocol and lifecycle behavior.
Actual model inference still requires supported-device validation. The
[optional Firebase adapter](adapter-gemini-firebase/README.md) adds managed Gemini
access on Android without an application-owned proxy. It needs Firebase project
configuration and App Check; live cloud validation requires that configuration.
The [downloaded-model adapter](adapter-litert/README.md) provides Android and iOS native
bindings with explicit lifecycle and shared resource limits; its supported
model/device envelope remains a production-release validation requirement.
The [model store](model-management/README.md) manages trusted manifests and model
files independently of runtime ownership. The [structured-output module](structured-output/README.md)
validates completed JSON before Kotlin deserialization and pins bounded corrections
to their original provider. Its native-required mode uses a documented bounded
schema profile and never silently downgrades unsupported schemas. The
[sessions module](sessions/README.md) persists complete turns through a store
boundary, fits context per backend, and commits derived local summaries with
version checks. The optional [SQLDelight store](session-storage-sqldelight/README.md)
provides durable SQLite persistence; applications own drivers, encryption, backups,
and lifecycle scheduling. Session behavior and storage have synthetic tests;
device lifecycle, recovery, and performance acceptance remain release requirements.
The [retrieval engine](retrieval/README.md) provides incremental local indexing,
exact search, and budgeted RAG generation, with optional
[SQLite persistence](retrieval-storage-sqldelight/README.md). The
[native embedding adapter](adapter-onnx/README.md) provides Android and iOS CPU
bindings with an explicit [ASCII tokenizer profile](embedding-tokenizer/README.md).
An opt-in [trained-model compatibility harness](validation/embeddings/README.md)
pins MiniLM assets and an independent tokenizer/vector reference. Unicode profiles,
broader model/corpus quality, and measured device acceptance remain release work.
The first [physical Android result](validation/embeddings/results/pixel-8-android17-2026-12-06.md)
records passing Pixel 8 checks and scoped timing/memory observations.
Production telemetry remains subsequent work.

The runnable [Android example](samples/android/README.md) starts with a basic
global chat screen and offers advanced examples for persistent chat, typed study
cards, and local note retrieval. Its isolated automation flavor exercises the
same user interfaces and SDK workflows. Scripted responses are explicitly
labelled; real local models are optional and imported separately.
Open the repository root in Android Studio, let Gradle sync finish, and expand
`sample-android` in the Android view. Select its `demoDebug` variant and
`sample-android` run configuration to launch the example. The sample is an
ordinary root Gradle module and is excluded from SDK publication.

The [native iOS example](samples/ios/README.md) uses SwiftUI and Apple's on-device
provider. The [Compose Multiplatform example](samples/cmp/README.md) shares its
chat UI and request lifecycle between Android and iOS, with explicitly labelled
scripted output for offline learning and tests. Each application has its own
package identity and visible initialization entry point.

## Runtime configuration

Use the initialization DSL when configuring more than one option:

```kotlin
OnDeviceAi.initialize {
    provider(local)
    maxOutputTokens = 128
}
```

Choose one initialization form; initializing an already initialized global
runtime throws rather than replacing its configuration. `OnDeviceAi.isInitialized`
reports whether it is configured. Cancel and join caller-owned requests before
calling `OnDeviceAi.shutdown()`; shutdown requires an idle runtime and leaves
provider ownership with the application. A stream created under an earlier
initialization cannot be collected after shutdown and reinitialization. Use
`HybridAi(providers = listOf(local))` for independent, instance-owned clients.

Every stream collection performs a new execution. `TextUpdated` contains the
complete current text, including revisions from snapshot-based backends.
Cancellation propagates as coroutine cancellation, not an inference failure.

The default policy is `localOnly()`. Use
`preferLocal(allowedCloudProviders = setOf(registeredRemoteProvider.descriptor.id))`
to authorize specific remote destinations. PCC must be declared `REMOTE`, and
permission to use it never grants permission to use Gemini. Authorization happens
before provider status probes and token counting, not just generation.

Providers are trusted integrations: the router cannot prevent a dishonest adapter
from misreporting its destination. Applications supply model weights, cloud
authentication, initialized database drivers, and lifecycle policies. Optional
storage modules depend on SQLDelight. These modules enable no library telemetry.

## Building

Requirements: an installed JDK 17, Android SDK 36, and the Gradle wrapper. Set `ANDROID_HOME`
or an ignored `local.properties` containing `sdk.dir`. Apple compilation and tests
also require macOS, compatible Xcode, and an installed ARM64 iOS simulator runtime.
Versions are pinned in `gradle/libs.versions.toml` and the wrapper properties.
The Compose Multiplatform sample additionally compiles against Android SDK 37.1.
Gradle's daemon criteria and the Kotlin compiler toolchain both select JDK 17.
The LiteRT-LM Android host tests additionally need JDK 25 because its upstream AAR
contains Java 25 class files. Gradle discovers installed toolchains; set `JDK25_HOME`
to an existing JDK 25 installation if it is outside the usual installation paths.

```sh
./gradlew jvmTest testAndroidHostTest ktlintCheck koverVerify
./gradlew iosSimulatorArm64Test compileKotlinIosArm64 checkKotlinAbi
./gradlew check
```

The second command requires macOS. The full `check` includes ABI and locally
supported native checks. JVM coverage is measured with Kover and has a 90% line
coverage floor; it does not measure native device behavior or model quality.
Generate the detailed report with `./gradlew koverHtmlReport`.

The Apple Swift companion additionally needs Xcode 27 and an iOS 27 simulator for
its SDK-level tests. Prepare the pinned embedding SDK with
`python3 apple/scripts/prepare-onnx.py`, run
`./gradlew :adapter-apple:syncAppleFramework`, followed by
`apple/scripts/test.sh`. The script creates and removes its own test simulator.

## Design and contribution

See [architecture and guarantees](docs/architecture.md), the
[implementation roadmap](docs/roadmap.md), [contribution guide](CONTRIBUTING.md),
and [security policy](SECURITY.md). Provider adapters must pass shared contract
tests and their own native integration tests before being described as supported.
