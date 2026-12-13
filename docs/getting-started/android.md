# Native Android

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

Use the ML Kit adapter for an eligible Android system model. For app-managed
model files instead, follow the [LiteRT setup](../../adapter-litert/README.md).

Declare the alpha2 dependencies:

```kotlin
// build.gradle.kts
dependencies {
    implementation("io.github.sirkings.ondeviceai:runtime:0.1.0-alpha2")
    implementation("io.github.sirkings.ondeviceai:adapter-mlkit:0.1.0-alpha2")
}
```

Initialize once from your application startup or application-owned DI container:

```kotlin
import dev.ondevice.ai.mlkit.MlKitProvider
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeLocalAi(isAppTopForeground: () -> Boolean): MlKitProvider {
    val local = MlKitProvider.create(executionAllowed = isAppTopForeground)
    OnDeviceAi.initialize(local, maxOutputTokens = 128)
    return local // The application retains and owns this provider.
}
```

`isAppTopForeground` is your application's lifecycle callback. It must report
whether the app is the top foreground application; do not replace it with
`{ true }`. The sample's [foreground tracker](../../samples/android/app/src/main/kotlin/dev/ondevice/ai/sample/ForegroundTracker.kt)
shows the wiring. ML Kit requires API 26+ and actual device/model eligibility.
Initialization does not download a model. Check readiness and collect an
explicit `local.download()` after user action when needed; see the
[ML Kit guide](../../adapter-mlkit/README.md).

Generate a note summary from a lifecycle-owned coroutine:

```kotlin
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.runtime.OnDeviceAi

suspend fun summarizeNote(note: String) {
    when (val result = OnDeviceAi.generate("Summarize this note in three bullets:\n$note")) {
        is InferenceResult.Success -> println(result.value.text)
        is InferenceResult.Failure -> println("Summary unavailable: ${result.error}")
    }
}
```

Replace the console output with application UI state. Cancel requests when the
screen leaves the foreground. The runnable [Android app](../../samples/android/README.md)
includes global initialization, Gemini chat, and advanced local examples to
explore alongside these APIs.

## Next steps

- [Allow Gemini fallback](../use-cases.md#prefer-local-inference-allow-gemini-fallback).
- [Generate typed objects, retain chat context and ask local notes](../use-cases.md).
- [Provider and device support](../support.md).
- [Back to the library](../../README.md).
