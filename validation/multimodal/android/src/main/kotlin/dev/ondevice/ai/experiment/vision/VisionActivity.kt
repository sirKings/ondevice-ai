package dev.ondevice.ai.experiment.vision

import android.os.Bundle
import android.text.InputFilter
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

/** Manual, offline first-image plus two-follow-up experiment; no model weights are bundled. */
class VisionActivity : ComponentActivity() {
    private lateinit var model: VisionViewModel
    private lateinit var status: TextView
    private lateinit var conversation: TextView
    private lateinit var preview: TextView
    private lateinit var prompt: EditText
    private lateinit var image: ImageView
    private lateinit var load: Button
    private lateinit var choose: Button
    private lateinit var send: Button
    private lateinit var stop: Button
    private lateinit var reset: Button
    private var displayedImage: String? = null
    private val picker =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) model.selectImage(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        model = ViewModelProvider(this)[VisionViewModel::class.java]
        val padding = (20 * resources.displayMetrics.density).toInt()
        val column =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padding, padding, padding, padding)
            }
        val scroll = ScrollView(this).apply { addView(column) }
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)

        fun text(
            value: String,
            size: Float = 16f,
        ): TextView =
            TextView(this).apply {
                text = value
                textSize = size
                setPadding(0, padding / 2, 0, padding / 2)
                column.addView(this)
            }

        fun button(
            label: String,
            action: () -> Unit,
        ): Button =
            Button(this).apply {
                text = label
                setOnClickListener { action() }
                column.addView(this)
            }
        text("Image conversation", 26f)
        text("Offline LiteRT experiment · one photo and three turns")
        text("Load the installed vision model, choose a local photo, then ask a question and two follow-ups about that photo.")
        status = text("")
        load = button("Load model") { model.load() }
        choose =
            button("Choose photo") {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        image =
            ImageView(this).apply {
                adjustViewBounds = true
                maxHeight = (240 * resources.displayMetrics.density).toInt()
                contentDescription = "Selected photo used throughout this conversation"
                column.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        prompt =
            EditText(this).apply {
                hint = "Ask about the photo"
                minLines = 2
                maxLines = 4
                filters = arrayOf(InputFilter.LengthFilter(VisionConversation.MAX_QUESTION_CHARACTERS))
                column.addView(this)
            }
        send =
            button("Send question") {
                if (model.send(prompt.text.toString())) prompt.text.clear()
            }
        stop = button("Stop") { model.stop() }
        reset = button("New conversation with this photo") { model.reset() }
        button("Close experiment") { finishAndRemoveTask() }
        conversation = text("")
        preview = text("")
        text(
            "Stopping or a failed request clears the conversation. " +
                "Photos and chat stay in this app; session history is not saved after closing.",
            14f,
        )
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { model.chat.state.collect { render() } }
                launch { model.preparing.collect { render() } }
                launch { model.notice.collect { render() } }
            }
        }
        render()
    }

    private fun render() {
        val state = model.chat.state.value
        val busy = state.busy || model.preparing.value
        status.text = model.notice.value ?: state.notice
        load.isEnabled = !busy && !state.cleanupRequired
        choose.isEnabled = !busy && !state.cleanupRequired
        send.isEnabled = state.canSend && !busy
        stop.isEnabled = busy
        reset.isEnabled = state.modelLoaded && !busy
        prompt.isEnabled = !busy && state.modelLoaded
        send.text = if (state.turns.isEmpty()) "Send question" else "Send follow-up (${state.turns.size}/2)"
        conversation.text =
            state.turns.mapIndexed { index, turn -> "${index + 1}. You: ${turn.question}\n\n${turn.answer}" }.joinToString("\n\n")
        preview.text = state.preview
        if (displayedImage != state.imagePath) {
            displayedImage = state.imagePath
            image.setImageURI(state.imagePath?.let { android.net.Uri.fromFile(java.io.File(it)) })
        }
    }

    override fun onStart() {
        super.onStart()
        model.onForeground()
    }

    override fun onStop() {
        model.onBackground()
        super.onStop()
    }
}
