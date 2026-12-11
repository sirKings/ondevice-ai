# ONNX embeddings for KMP iOS

This guide targets **`0.1.0-alpha2`, whose publication is pending**. The
artifact becomes available from Maven Central after publication. It is not
included in `0.1.0-alpha1`; use the same alpha2 version for all SDK modules.

Add the native embedding adapter to `iosMain`:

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
        iosMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:adapter-onnx-ios:$onDeviceAiVersion")
        }
    }
}
```

Use your normal KMP framework integration with Xcode. ONNX Runtime and the
native bridge travel with the dependency; no SwiftPM package, handwritten
Swift backend, special umbrella or SDK-specific app linker flags are required.
The supported native targets are ARM64 devices and ARM64 simulators, with an
iOS 17+ application deployment target. See the [Gradle iOS guide](../docs/ios-gradle.md).

The factory is in `dev.ondevice.ai.onnx`:

```kotlin
fun createIosOnnxEmbeddingProvider(
    model: OnnxEmbeddingModel,
    tokenizer: BertWordPieceTokenizer,
    resources: LocalInferenceResources,
    providerId: ProviderId = ProviderId("onnx-local-embeddings"),
): OnnxEmbeddingProvider
```

Use an already installed trusted model and its verified matching vocabulary:

```kotlin
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.onnx.createIosOnnxEmbeddingProvider
import dev.ondevice.ai.retrieval.EmbeddingPurpose
import dev.ondevice.ai.retrieval.EmbeddingRequest

val embeddings = createIosOnnxEmbeddingProvider(
    model = installedModel,
    tokenizer = verifiedTokenizer,
    resources = sharedResources,
)

// In an application-owned coroutine; handle failure before embedding.
val loaded = embeddings.load()
if (loaded is InferenceResult.Success) {
    val vectors = embeddings.embed(
        EmbeddingRequest(EmbeddingPurpose.QUERY, listOf("Where are my offline notes?")),
    )
}
```

`installedModel`, `verifiedTokenizer` and `sharedResources` are application-owned
`OnnxEmbeddingModel`, `BertWordPieceTokenizer` and `LocalInferenceResources`.
Construction performs no model I/O or loading. `load()` and `unload()` return
`InferenceResult<Unit>`; handle both results. Cancel and join embedding requests
before unloading, and keep the model files intact while loaded. Share one
resource limiter with other downloaded-model providers using the same budget.

Pass this embedding provider to your retrieval pipeline. Initialize
`OnDeviceAi` once with the application's text-generation provider when using
the global generation API; embeddings have their own explicit lifecycle.
No model, vocabulary or download is bundled. The closed BERT tensor contract,
ASCII WordPiece profile and pooling rules are in the
[ONNX contract guide](../adapter-onnx/README.md).

Original native runtime notices are accessible in Kotlin through
`dev.ondevice.ai.onnx.OnnxIosRuntimeNotices`: `license`, `thirdPartyNotices` and
`nativeSourceInformation`, with their SHA-256 values. Make the required notices
available in the application's legal/about view. Authored graph tests do not
establish trained-model quality or physical-device performance.
