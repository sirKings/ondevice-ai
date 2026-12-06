package dev.ondevice.ai.sample.cmp

import android.app.Application
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class CmpApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val chat by lazy { CmpChatController(applicationScope) }

    override fun onCreate() {
        super.onCreate()
        // Initialize the library once. The provider is explicitly scripted on both platforms.
        OnDeviceAi.initialize(ScriptedDemoProvider(), maxOutputTokens = 128)
    }
}
