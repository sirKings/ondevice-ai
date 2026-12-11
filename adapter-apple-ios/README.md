# Apple providers for KMP iOS

This guide targets **`0.1.0-alpha2`, whose publication is pending**. The
artifact becomes available from Maven Central after publication. It is not
included in `0.1.0-alpha1`; use the same alpha2 version for all SDK modules.

Add `adapter-apple-ios` to `iosMain` and keep your application's own Kotlin
framework dynamic:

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
            implementation("io.github.sirkings.ondeviceai:adapter-apple-ios:$onDeviceAiVersion")
        }
    }
}
```

Continue your normal KMP framework embedding/signing in Xcode. The dependency
carries the native bridge; no SwiftPM package, handwritten Swift backend,
special umbrella framework or SDK-specific app linker flags are required.
See the [Gradle iOS guide](../docs/ios-gradle.md) for repository/version setup.

Initialize once from your iOS Kotlin startup code:

```kotlin
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.runtime.OnDeviceAi

fun initializeIosAi() {
    OnDeviceAi.initialize(AppleProvider.onDevice(), maxOutputTokens = 128)
}

suspend fun summarize(note: String) =
    OnDeviceAi.generate("Summarize this note: $note")
```

The factories are companion extensions in `dev.ondevice.ai.apple`:

```kotlin
fun AppleProvider.Companion.onDevice(): AppleProvider
fun AppleProvider.Companion.privateCloudCompute(
    entitlementGranted: Boolean = false,
): AppleProvider
```

Import `dev.ondevice.ai.apple.privateCloudCompute` to call the second factory.
Pass `true` only after configuring Apple's assigned managed entitlement. PCC
is a separate remote destination: register it in the same initialization and
explicitly allow its provider ID in the [runtime configuration](../runtime/README.md#configure-once).
That permission is separate from Gemini authorization.

The native integration targets iOS 17+ on ARM64 devices and ARM64 simulators.
On-device Foundation Models requires iOS 26+, eligible Apple Intelligence
hardware/settings and model readiness. PCC requires iOS 27+, eligibility and
the managed entitlement. Construction/initialization performs no inference or
model download; unavailable environments report unavailable status. These
availability guards do not establish positive hardware or minimum-OS qualification.

When Apple reports the model available with uninitialized context metadata, a
status query may prewarm its local resources and wait cooperatively for up to
30 seconds. It uses the actual reported capacity before allowing inference;
no dummy response is generated. Construction and global initialization do not
perform this preparation. Cancellation stops the adapter's polling, while the
system controls its internal resource-loading lifetime.

The application owns request coroutines. Cancel and join them before
`OnDeviceAi.shutdown()`. See the [Apple contract guide](../adapter-apple/README.md)
for structured output, token estimates and cancellation, and the
[runtime lifecycle guide](../runtime/README.md#ownership-and-shutdown).
