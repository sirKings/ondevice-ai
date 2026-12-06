package dev.ondevice.ai.sample.cmp

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

class MainActivity : ComponentActivity() {
    private val chat: CmpChatController get() = (application as CmpApplication).chat

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { CmpApp(chat) }
    }

    override fun onStop() {
        chat.stop()
        super.onStop()
    }
}
