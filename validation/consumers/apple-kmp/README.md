# KMP application with an Apple Swift companion

This independent consumer uses the chosen release coordinates
`io.github.sirkings.ondeviceai:*:0.1.0-alpha1` from
`../../../build/maven-staging-alpha`. Its exclusive repository filter reserves
the entire chosen SDK group for that directory. Missing SDK artifacts fail;
there is no SDK source dependency, composite build, substitution, Maven Local,
or public SDK fallback. Build plugins and ordinary third-party dependencies use
the same pinned catalog as the repository and can use their existing caches.

The application owns one static Kotlin framework named `OnDeviceAI`. Its Gradle
dependencies supply the core, global runtime, native Apple bridge, session,
structured output, and retrieval APIs as KLIBs. The generated Swift companion
uses this application framework as its only Kotlin binary. Do not add the
standalone SDK's aggregate framework or standalone Swift package to this host.

From the repository root, after staging the chosen alpha SDK:

```sh
./gradlew -p validation/consumers/apple-kmp --offline --max-workers=2 assembleOnDeviceAIReleaseXCFramework
```

The `consumerSdkGroup`, `consumerSdkVersion`, and `consumerStagingDirectory`
Gradle properties can select another explicitly staged immutable SDK release. A relative staging
directory is resolved from this consumer's settings directory. The exclusive
filter always follows `consumerSdkGroup`; changing the coordinate never permits
public SDK fallback. This app's own group/version are
`dev.ondevice.ai.validation:0.1.0-alpha1`.

`verifyStagedSdkInputs` always runs before Release framework linking/assembly.
It resolves only `iosArm64CompileKlibraries` and
`iosSimulatorArm64CompileKlibraries`, then compares every resolved SDK KLIB with
its exact staged GAV filename and SHA-256. A missing or different staged KLIB
fails even when Gradle already holds the immutable coordinate in its cache.
The task prints counts and a binding hash, without cache paths. Run this check
alone with `./gradlew -p validation/consumers/apple-kmp --offline verifyStagedSdkInputs`.

For release verification, use the build helper instead of invoking Gradle
directly so it also records producer provenance for the app-owned framework:

```sh
python3 apple/scripts/build_distribution_framework.py kmp --output validation/consumers/apple-kmp/build/producer
```

Supply the helper's provenance JSON file to:

```sh
validation/consumers/apple-kmp/verify_host.sh \
  /absolute/path/to/app-owned-framework-provenance.json \
  /absolute/path/to/verified-kotlin-notice-bundle
```

The script creates `build/companion` with the packager's `kmp-companion` mode and
`--backends apple`. This package contains the application's framework plus the
Foundation Models and constraint Swift sources; it has no remote Swift package
or backend binary download. Supply the exact bundle produced by the
[runtime notice collector](../../notices/README.md); it is verified against
the pinned original attribution inputs and copied unchanged. The output
directory must be new. The host's local
Swift package dependency points at that generated directory. The script builds
the host for generic ARM64 iOS simulator and device destinations with signing
disabled. It then uses the existing bounded harness to create one owned
simulator, run the single construction/ownership XCTest, and delete that
simulator. It never contacts a physical device.

`KmpAppleHost` compiles native `AppleProviders.onDevice()` construction and passes
the resulting public core provider into common `KmpApplicationRuntime`. The
common code lends that same provider reference to session, structured, and RAG
constructors. Shared core event and observer types cross the Swift/Kotlin
boundary. The host includes identity and global-initialization assertions, and
the common code exposes typed operation entrypoints, so accidental duplicate
Kotlin type universes cannot satisfy this source graph.

The generic builds compile the operation methods without executing them. The
single XCTest constructs the native provider, checks Swift/Kotlin reference
identity, initializes and shuts down the same idle global runtime from both
languages, and verifies the bundled first-party license exists. It never calls
the operation methods, availability probes, token counters, inference,
embedding, model loading/downloads, PCC, or cloud generation. The embedding
provider is construction-only and fails if accidentally used. Successful builds
and this test prove the exact staged artifacts, generated companion, shared
types, and idle runtime ownership fit together. Native model availability,
generation behavior, public distribution, and release clearance require their
own evidence.
