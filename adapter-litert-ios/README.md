# LiteRT local generation for KMP iOS

This guide targets **`0.1.0-alpha2`, whose publication is pending**. The
artifact becomes available from Maven Central after publication. It is not
included in `0.1.0-alpha1`; use the same alpha2 version for all SDK modules.

Add the native CPU adapter to `iosMain` and use your application's ordinary
dynamic Kotlin framework:

```kotlin
val onDeviceAiVersion = "0.1.0-alpha2"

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

The CPU runtime stores discardable weight caches under the app's
`Caches/OnDeviceAI/LiteRT/<SHA-256 of the standardized full model path>` directory. The adapter
creates and checks this writable directory before native initialization; it does
not write caches beside the model. A trusted model may therefore remain in a
read-only location. Reloading the same installed path can reuse its cache;
different model paths receive separate directories even when filenames match.

Budget disk space as well as resident memory. The tested 1.60 GB Qwen model
generated an additional **1,553,141,640-byte** CPU weights cache; this is one
measured profile, not a bound for other models. Cache files are separate from the
`LocalInferenceResources` memory reservation. The app may reclaim its unused
model cache after cancelling/joining inference and successfully unloading the
provider. iOS may also purge Caches content, so treat it as regenerable data and
follow the platform's backup rules for model files stored elsewhere. See Apple's
[file-system storage guidance](https://developer.apple.com/documentation/foundation/using-the-file-system-effectively).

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
The separate [Gradle iOS acceptance record](../validation/releases/results/2026-12-11/gradle-ios/README.md)
records real Qwen text, native JSON, cancellation/reload and simultaneous ONNX
checks. Those scoped simulator cases do not establish physical-device
performance, energy use, model quality or minimum-OS qualification.
