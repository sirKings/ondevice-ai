# Native iOS providers from Gradle

This guide targets **`0.1.0-alpha2`, available from Maven Central**. These native
Gradle factories are not in `0.1.0-alpha1`. Native Swift applications use the
standalone SwiftPM package; KMP applications use the Gradle artifacts below.

## Application setup

Your application owns its ordinary Kotlin framework. Its name is unrestricted,
and it does not need to export SDK modules or import an SDK Swift package.
Use a **dynamic framework** for native Apple providers: a static framework loses
the system weak-link settings before the final Xcode application link.

```kotlin
// Shared module build.gradle.kts
val onDeviceAiVersion = "0.1.0-alpha2"

kotlin {
    listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "Shared" // Your application's framework.
            isStatic = false
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:runtime:$onDeviceAiVersion")
        }
        iosMain.dependencies {
            implementation("io.github.sirkings.ondeviceai:adapter-apple-ios:$onDeviceAiVersion")
            // Optional local embeddings:
            implementation("io.github.sirkings.ondeviceai:adapter-onnx-ios:$onDeviceAiVersion")
            // Optional downloaded text models:
            implementation("io.github.sirkings.ondeviceai:adapter-litert-ios:$onDeviceAiVersion")
        }
    }
}
```

Use `mavenCentral()` in the application's Gradle repositories. Continue using
the normal KMP framework integration with Xcode, such as
`embedAndSignAppleFrameworkForXcode`. The library requires no SwiftPM dependency,
Swift backend implementation, framework search paths or SDK-specific app linker
flags. The alpha2 iOS KLIBs carry the native code and its linker metadata.
The app still embeds/signs its own dynamic Kotlin framework as usual.

## Apple models

Initialize once in the application's iOS Kotlin startup code:

```kotlin
// iosMain
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeIosAi() {
    OnDeviceAi.initialize(AppleProvider.onDevice(), maxOutputTokens = 128)
}
```

Shared features then use the same `OnDeviceAi.generate(...)` and
`OnDeviceAi.stream(...)` APIs as Android. Your application owns its coroutines.
The [CMP example](../samples/cmp/README.md) uses this initialization directly and
displays actual model availability. Its scripted UI-test mode is explicit.

Status checks can prepare local resources when Apple reports an available model
whose context metadata is still uninitialized. The adapter prewarms without a
prompt and waits cooperatively for the actual capacity; it does not generate a
dummy response. Keep the main event loop available by calling suspend APIs from
coroutines rather than blocking the UI thread. Construction and global
initialization do not perform this preparation.

Construction does not download weights or perform inference. Foundation Models
needs iOS 26+ and actual Apple Intelligence eligibility/settings/model readiness;
an unavailable OS or device produces an unavailable status. The native bridge
targets iOS 17+ and weak-links the system framework. Compilation targets and
availability guards do not establish minimum-OS or hardware qualification.

PCC has its own factory:

```kotlin
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.privateCloudCompute

val pcc = AppleProvider.privateCloudCompute(entitlementGranted = false)
```

Pass `true` only after configuring Apple's assigned managed entitlement. PCC
also requires iOS 27+ and actual eligibility. This provider is always remote;
selecting it grants no router permission. Configure an explicit provider
allowlist using the [runtime guide](../runtime/README.md#configure-once). PCC permission does
not authorize Gemini.

## Upgrading a KMP app from alpha1

Use the same alpha2 version for all SDK modules. Add the appropriate
`adapter-apple-ios`, `adapter-onnx-ios` or `adapter-litert-ios` dependency to
`iosMain`, then create its provider with the Kotlin factory. Shared feature code
continues to accept the common provider interfaces.

Keep your ordinary app-owned dynamic framework and normal Xcode integration.
The new adapters supply implementations previously supplied through an
app-written callback backend. Custom backends remain supported. Native Swift
apps continue to use the standalone SwiftPM products.

## Local embeddings

Create the iOS backend entirely from Kotlin:

```kotlin
import dev.ondevice.ai.onnx.OnnxEmbeddingModel
import dev.ondevice.ai.onnx.createIosOnnxEmbeddingProvider
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.tokenizer.BertWordPieceTokenizer

fun createEmbeddings(
    installedModel: OnnxEmbeddingModel,
    tokenizer: BertWordPieceTokenizer,
    resources: LocalInferenceResources,
) = createIosOnnxEmbeddingProvider(installedModel, tokenizer, resources)
```

Call `load()` explicitly from an application-owned coroutine, handle its result,
and call `unload()` when finished. The model and vocabulary must be trusted,
compatible and already installed. The provider retains the same closed BERT
tensor contract, ASCII WordPiece profile, pooling and resource ownership as the
[ONNX adapter](../adapter-onnx/README.md). No model weights are bundled.

The embedded runtime's original notices and applicable source information are
available through `OnnxIosRuntimeNotices.license`, `.thirdPartyNotices` and
`.nativeSourceInformation`, with corresponding SHA-256 values. Make required
notices available in the application's legal/about view.

## Downloaded text models

The LiteRT iOS factory also uses Kotlin only:

```kotlin
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.createIosLiteRtProvider
import dev.ondevice.ai.resources.LocalInferenceResources

fun createLocalTextModel(
    installedModel: LiteRtModel,
    resources: LocalInferenceResources,
) = createIosLiteRtProvider(installedModel, resources)
```

Retain the provider, call `load()` from an application-owned coroutine and
initialize `OnDeviceAi` after a successful load. Cancel and join active requests,
shut down the global facade and call `unload()` when finished. The application
installs a trusted, compatible `.litertlm` file and supplies its token limits and
memory estimates. No weights are included or downloaded automatically.

This module embeds a source-built LiteRT-LM 0.20.0 CPU runtime with LLGuidance
constraints. Consumers receive it through the KLIB dependency. Building the SDK
itself uses a separate pinned producer bundle; applications never prepare that
bundle. See the [LiteRT iOS guide](../adapter-litert-ios/README.md) for lifecycle
and `LiteRtIosRuntimeNotices`, including byte-preserving original notices and
source information for the derivative runtime.

## Verification boundaries

Local staged consumers use an ordinary app-owned framework and exercise Apple
status, missing PCC entitlement, authored ONNX inference, and real Qwen
generation/native JSON/cancellation/reload with embeddings in the same app image.
See the [Gradle acceptance record](../validation/releases/results/2026-12-11/gradle-ios/README.md).

The [Apple model acceptance](../validation/releases/results/2026-12-11/apple-model/README.md)
also records actual local streaming, provider reuse and native JSON on iOS 27.0
and 27.2 in an independent UIKit app, plus real generation in the CMP app.
These are warm-environment simulator checks of the pre-release SDK, including
local `dev.ondevice.ai:0.1.0-SNAPSHOT` stage05 Apple artifacts. They do not
establish alpha2 artifact-byte or public package-consumer verification.
Separate [public alpha2 consumers](../validation/releases/results/2026-12-11/alpha2-package-release.json)
resolved all 30 SDK KLIBs from Central, matched them to the signed release and
linked both device and simulator frameworks using all three native providers.
The standalone SwiftPM consumer also passed six exact-tag tests. These checks
do not qualify eligible physical Apple hardware, entitled PCC, live Gemini,
model quality or general performance. See the [support scope](support.md).
