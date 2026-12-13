# Kotlin Multiplatform

## Repositories

Kotlin consumers resolve the SDK from Maven Central. `google()` supplies optional
ML Kit and Firebase dependencies:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

Kotlin imports remain `dev.ondevice.ai.*`; the published Maven group is
`io.github.sirkings.ondeviceai`.

Keep feature logic in `commonMain`, with native Android/iOS screens or a shared
Compose Multiplatform UI. The platform application supplies its configured model
provider; the same shared code can use ML Kit, Apple or loaded LiteRT providers.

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
        }
    }
}
```

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.core.TextResponse
import dev.ondevice.ai.runtime.OnDeviceAi

// Called once by the platform application during startup.
fun initializeSharedAi(local: InferenceProvider) {
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
}

suspend fun summarizeNotes(notes: String): InferenceResult<TextResponse> =
    OnDeviceAi.generate("Summarize these notes in three bullets:\n$notes")
```

On Android, create ML Kit using the [Android guide](android.md), or supply a
loaded LiteRT provider. On iOS, call the native factory directly from Kotlin:

```kotlin
// iosMain
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice

fun initializeIosAi(): AppleProvider {
    val local = AppleProvider.onDevice()
    initializeSharedAi(local)
    return local
}
```

Alpha2 adds native iOS code through Gradle's platform variants. Use normal
Xcode embedding/signing for your app's dynamic Kotlin framework; no SwiftPM
dependency, app-written Swift backend, SDK exports or special SDK linker flags
are needed. The [Gradle iOS guide](../../docs/ios-gradle.md) also covers optional
`adapter-onnx-ios` embeddings and `adapter-litert-ios` downloaded models.
Native Swift apps use the separate [SwiftPM route](swift.md). The new Gradle
artifacts are included in alpha2; alpha1 does not contain them.

For live UI updates, collect the stream in your screen's coroutine:

```kotlin
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.flow.collect

// Inside a caller-owned coroutine; preview and showFailure belong to your UI.
OnDeviceAi.stream("Explain photosynthesis simply.").collect { event ->
    when (event) {
        is InferenceEvent.TextUpdated -> preview = event.text
        is InferenceEvent.Completed -> preview = event.response.text
        is InferenceEvent.Failed -> showFailure(event.error)
        else -> Unit
    }
}
```

Text updates are cumulative: **replace** the preview instead of appending. Each
collection starts a fresh request; cancelling the collecting coroutine cancels
that request. Treat previews as provisional until completion.

The [CMP app](../../samples/cmp/README.md) demonstrates shared chat UI, request state and
cancellation. iOS initializes the real Apple provider from Kotlin; Android uses
a labelled scripted offline provider. Scripted iOS UI tests opt in explicitly,
and failed real models are never silently replaced with scripted output.

## Next steps

- [Typed output, session memory and local retrieval](../use-cases.md).
- [Full Gradle iOS configuration](../ios-gradle.md).
- [Provider and device support](../support.md).
- [Back to the library](../../README.md).
