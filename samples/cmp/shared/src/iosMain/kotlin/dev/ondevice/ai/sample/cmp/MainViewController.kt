package dev.ondevice.ai.sample.cmp

import androidx.compose.ui.window.ComposeUIViewController
import dev.ondevice.ai.apple.AppleProvider
import dev.ondevice.ai.apple.onDevice
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.UnavailableReason
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import platform.UIKit.UIViewController

private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
private var scriptedMode = false
private val controller by lazy {
    CmpChatController(applicationScope, if (scriptedMode) "Scripted response complete." else "On-device response complete.")
}

/** Called once from the Swift App initializer, before the first Compose screen is created. */
fun initializeCmpSample(
    useScriptedDemo: Boolean,
    slowScriptedTestMode: Boolean,
) {
    scriptedMode = useScriptedDemo
    // The production iOS path is a Gradle dependency and an ordinary Kotlin factory.
    val provider =
        if (useScriptedDemo) {
            ScriptedDemoProvider(waitForCancellationAfterFirstChunk = slowScriptedTestMode)
        } else {
            AppleProvider.onDevice()
        }
    OnDeviceAi.initialize(provider, maxOutputTokens = 128)
    if (!useScriptedDemo) {
        controller.showProviderStatus("Checking Apple model availability…")
        applicationScope.launch {
            val notice =
                try {
                    when (val availability = awaitCmpProviderReadiness(provider)?.availability) {
                        null -> "Apple model unavailable. Readiness timed out after 30 seconds. Check Apple Intelligence settings."
                        ProviderAvailability.Available -> "Apple model ready."
                        is ProviderAvailability.Unavailable ->
                            if (availability.reason == UnavailableReason.UNSUPPORTED_DEVICE) {
                                "Apple model unavailable. This device or OS does not support Apple Intelligence."
                            } else {
                                "Apple model unavailable. Check Apple Intelligence eligibility and settings."
                            }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    "Apple model availability could not be checked."
                }
            controller.showProviderStatus(notice)
        }
    }
}

fun mainViewController(): UIViewController =
    ComposeUIViewController {
        if (scriptedMode) {
            CmpApp(controller)
        } else {
            CmpApp(controller, "Apple on-device model", "Uses the local Apple model when it is available. No cloud fallback is enabled.")
        }
    }

/** The Swift scene lifecycle stops work when the application leaves the foreground. */
fun stopCmpSample() {
    controller.stop()
}
