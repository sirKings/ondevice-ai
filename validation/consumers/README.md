# Staged artifact consumer smoke builds

Separate [standalone Swift](apple-swift/README.md) and
[app-owned KMP iOS](apple-kmp/README.md) fixtures verify the new local alpha
distribution paths. They use the [release workflow](../../docs/releases/apple-distribution.md)
and keep the provisional snapshot builds below independent.

These are three independent Gradle builds that consume provisional
`dev.ondevice.ai:*:0.1.0-SNAPSHOT` artifacts from this checkout's
`build/maven-staging`. They have no SDK project dependencies, composite builds,
dependency substitutions or Maven Local repository. Exclusive repository
filtering prevents the SDK group from falling back to a public repository.
Google/Maven Central and the plugin portal provide ordinary transitive/build
dependencies. The root version catalog supplies the actual Kotlin/AGP pins.

No coordinate here is claimed to be published publicly. Run root
`stageLibraries` first; a missing staged artifact must fail rather than silently
compile the corresponding SDK source project.

From the repository root:

```sh
./gradlew -p validation/consumers/jvm run
./gradlew -p validation/consumers/kmp compileCommonMainKotlinMetadata compileKotlinJvm compileKotlinIosArm64 compileKotlinIosSimulatorArm64
./gradlew -p validation/consumers/android assembleDebug
```

Use the existing Java/Android SDK and Kotlin/Native/Xcode toolchains. The Android
build needs `ANDROID_HOME` or its own ignored `local.properties`; SDK paths and
credentials are not recorded here. Append `--offline` only when the needed
tooling/transitive dependencies are already cached. Snapshot caching is disabled
for these builds so a later local staging run can be inspected deliberately.

The JVM application uses the published **`ScriptedProvider`** testkit fixture
with synthetic data, then initializes the public global runtime, collects its
stream, checks normalized nonempty completion and confirms that collection
drained. Its output is labelled `artifact_smoke_not_device`. It performs no cloud
or native inference and does not establish model quality or hardware support.

The KMP build compiles common source against public runtime, session, structured
schema and retrieval/RAG constructors for JVM and iOS device/simulator targets.
It creates no XCFramework or Swift package, runs no simulator/device and does not
claim Swift binary compatibility.

The Android application compiles and packages public runtime plus actual
LiteRT/ONNX Android adapter constructors. Its model paths and tiny vocabulary
are compile fixtures; no files are downloaded, loaded or generated. The manifest
removes INTERNET, contains no launcher, and needs no Firebase configuration. This
is an AAR/variant/transitive-dependency resolution smoke, without installation,
device execution or native model acceptance.

Successful builds are only evidence for their exact frozen staged artifacts and
toolchains. They do not replace ABI, coverage, device criteria, release metadata,
license/security review or a separately verified public distribution. No execution
result is claimed by this source definition; retain actual run evidence before
marking the consumer gate passed.

## Public Maven Central consumers

Prepare separate consumers of the selected release without changing the local
snapshot fixtures above:

```sh
python3 validation/consumers/prepare_central.py prepare \
  --policy validation/releases/signing-policy.json \
  --output build/central-consumers-01
python3 validation/consumers/prepare_central.py check \
  --directory build/central-consumers-01
```

Preparation copies the existing JVM, Android and KMP source/build fixtures,
substitutes the policy's immutable group/version, and gives each project its own
pinned Gradle wrapper and copied version catalog. Generated settings exclusively
resolve that SDK group from `https://repo.maven.apache.org/maven2`; there is no
SDK source project, composite build, staging repository or Maven Local fallback.
Android's independent Guava adapter checks use the same selected group/version.
The input plan binds original and copied file hashes, the policy snapshot and
public origin. `check --expected-plan-sha256 FULL_DIGEST` can pin a reviewed plan;
checking prepared inputs does not reread the original fixture or catalog files.

These commands prepare/check files only: no dependency resolution, Gradle build,
model operation or public artifact acceptance is performed. Wait until the
selected version is published before running the prepared consumers:

```sh
build/central-consumers-01/jvm/gradlew -p build/central-consumers-01/jvm run
build/central-consumers-01/android/gradlew -p build/central-consumers-01/android assembleDebug verifyPatchedGuava
build/central-consumers-01/kmp/gradlew -p build/central-consumers-01/kmp compileCommonMainKotlinMetadata compileKotlinJvm compileKotlinIosArm64 compileKotlinIosSimulatorArm64
```

The generated projects can be moved together or individually: their Gradle
settings do not depend on the SDK checkout. Usual JDK, Android SDK and Apple
toolchains still apply. Repository configuration and copied-input checks do not
prove a fresh network download; retain the actual published-artifact resolution
and build results separately. The JVM smoke remains scripted; Android/KMP checks
do not run models or establish device support.
