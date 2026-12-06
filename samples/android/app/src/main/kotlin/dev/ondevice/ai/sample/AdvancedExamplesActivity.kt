package dev.ondevice.ai.sample

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class AdvancedExamplesActivity : ComponentActivity() {
    private val sampleApplication: SampleApplication
        get() = application as SampleApplication

    private val openPack =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val controller = sampleApplication.controller
            val resolver = applicationContext.contentResolver
            lifecycleScope.launch {
                // The picker pauses this activity. Let foreground cleanup finish first.
                lifecycle.withResumed { }
                controller.state.first { !it.busy }
                lifecycle.withResumed {
                    controller.importModels {
                        resolver.openInputStream(uri)
                            ?: throw SampleFailure("The selected pack could not be opened.")
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.TEST_HOST) {
            // Keep only the visible test window awake; never change device timeout or lock settings.
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        val controller = sampleApplication.controller
        controller.initialize()
        setContent {
            SampleTheme {
                val state = controller.state.collectAsStateWithLifecycle()
                SampleScreen(
                    state = state.value,
                    controller = controller,
                    onImportPack = { openPack.launch(arrayOf("application/zip")) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateForeground { setResumed(true) }
    }

    override fun onPause() {
        updateForeground { setResumed(false) }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        updateForeground { setWindowFocused(hasFocus) }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            super.onTopResumedActivityChanged(isTopResumedActivity)
        }
        updateForeground { setTopResumed(isTopResumedActivity) }
    }

    private fun updateForeground(update: ForegroundTracker.() -> Unit) {
        val tracker = sampleApplication.foreground
        val wasActive = tracker.isActive
        tracker.update()
        if (wasActive && !tracker.isActive) {
            sampleApplication.controller.onForegroundLost()
        }
    }
}
