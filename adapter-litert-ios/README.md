# LiteRT local generation for KMP iOS

This is the **unreleased implementation on `main`**. It is not included in
`0.1.0-alpha1`. Select a matching staged development version until a release
containing this artifact is published.

Add the native CPU adapter to `iosMain` and use your application's ordinary
dynamic Kotlin framework:

```kotlin
val onDeviceAiVersion: String by project

kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Shared"
            isStatic = false
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:runtime:$onDeviceAiVersion")
        }
        iosMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:adapter-litert-ios:$onDeviceAiVersion")
        }
    }
}
```

Continue your usual KMP framework embedding/signing in Xcode. The dependency
carries a source-built static LiteRT-LM 0.20.0 CPU runtime and its native bridge.
No SwiftPM package, handwritten Swift backend, special umbrella, separately
embedded SDK framework or SDK-specific app linker flags are required. The native
targets are ARM64 devices and ARM64 simulators; use an iOS 17+ application
deployment target. See the [Gradle iOS guide](../docs/ios-gradle.md).

The factory is in `dev.ondevice.ai.litert`:

```kotlin
fun createIosLiteRtProvider(
    model: LiteRtModel,
    resources: LocalInferenceResources,
    providerId: ProviderId = ProviderId("litert-local"),
): LiteRtProvider
```

Retain the provider in your application and explicitly load its trusted,
already installed `.litertlm` model:

```kotlin
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.litert.createIosLiteRtProvider
import dev.ondevice.ai.runtime.OnDeviceAi

val local = createIosLiteRtProvider(
    model = installedModel,
    resources = sharedResources,
)

// Call initializeIosAi(local) once from an application-owned startup coroutine.
suspend fun initializeIosAi(provider: LiteRtProvider): InferenceResult<Unit> {
    val loaded = provider.load()
    if (loaded is InferenceResult.Success) {
        OnDeviceAi.initialize(provider, maxOutputTokens = 128)
    }
    return loaded
}

// After successful initialization, from shared Kotlin:
suspend fun summarize(note: String) =
    OnDeviceAi.generate("Summarize this note: $note")
```

`installedModel` and `sharedResources` are application-owned `LiteRtModel` and
`LocalInferenceResources`. Verify the model's integrity, license and runtime
compatibility before installation; supply measured memory estimates and model
token limits. Share one resource limiter across downloaded-model providers
using the same device budget. No weights, model license or download is bundled.
Construction and global initialization do not load a model.

Handle load/generation failures in your application. At shutdown, cancel and
join generation jobs, call `OnDeviceAi.shutdown()`, then call `local.unload()`
from a live cleanup coroutine and handle its `InferenceResult<Unit>`. Keep the
installed model files intact while loaded. See the
[LiteRT contract guide](../adapter-litert/README.md) for explicit ownership,
token estimates, constraints and cancellation/drain behavior.

Original runtime notices are available through
`dev.ondevice.ai.litert.LiteRtIosRuntimeNotices`. Use `sourceInformation` for
source/patch availability, `noticeManifestJson` for the file mapping, and
`paths` with `bytes(path)` or `text(path)` to expose the retained original
notices in the application's legal/about view. `sha256(path)` and the manifest
SHA-256 properties identify the original material.

This CPU runtime uses the pinned source's LLGuidance constraint configuration.
Native configuration/link tests do not establish successful generation with
Qwen or another trained model, physical-device performance, energy use or
minimum-OS qualification.
