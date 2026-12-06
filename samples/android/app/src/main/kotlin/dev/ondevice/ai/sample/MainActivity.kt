package dev.ondevice.ai.sample

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Start here: Application initializes the SDK once; this screen streams through its global API. */
class MainActivity : ComponentActivity() {
    private val chat: BasicChatController get() = (application as SampleApplication).basicChat

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.TEST_HOST) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContent {
            SampleTheme {
                val state = chat.state.collectAsStateWithLifecycle()
                BasicChatScreen(
                    state = state.value,
                    onSend = chat::send,
                    onStop = chat::stop,
                    onAdvanced = { startActivity(Intent(this, AdvancedExamplesActivity::class.java)) },
                    isScripted = chat.isScripted,
                    isConfigured = chat.isConfigured,
                )
            }
        }
    }

    override fun onPause() {
        chat.stop()
        super.onPause()
    }
}
