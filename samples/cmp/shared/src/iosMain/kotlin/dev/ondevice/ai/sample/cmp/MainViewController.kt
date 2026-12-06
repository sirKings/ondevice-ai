package dev.ondevice.ai.sample.cmp

import androidx.compose.ui.window.ComposeUIViewController
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import platform.UIKit.UIViewController

private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
private val controller by lazy { CmpChatController(applicationScope) }

/** Called once from the Swift App initializer, before the first Compose screen is created. */
fun initializeCmpSample(slowScriptedTestMode: Boolean) {
    // The UI test's explicit slow fixture lets a visible Stop action win before completion.
    val provider = ScriptedDemoProvider(chunkDelayMillis = if (slowScriptedTestMode) 1_000 else 90)
    OnDeviceAi.initialize(provider, maxOutputTokens = 128)
}

fun mainViewController(): UIViewController = ComposeUIViewController { CmpApp(controller) }

/** The Swift scene lifecycle stops work when the application leaves the foreground. */
fun stopCmpSample() {
    controller.stop()
}
