package dev.ondevice.ai.experiment.vision

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Retains native ownership across screen recreation and drains work before disposal. */
class VisionViewModel(
    application: Application,
) : AndroidViewModel(application) {
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val chat: VisionConversation = VisionConversation(owner)
    private val mutablePreparing = MutableStateFlow(false)
    val preparing = mutablePreparing.asStateFlow()
    private val mutableNotice = MutableStateFlow<String?>(null)
    val notice = mutableNotice.asStateFlow()
    private val images = File(application.cacheDir, "vision-images/${UUID.randomUUID()}")
    private var preparation: Job? = null
    private var foreground = false
    private var selectedImages = 0
    private var pendingImage: Uri? = null

    fun load() {
        if (preparation != null || chat.state.value.busy || !foreground) return
        mutablePreparing.value = true
        mutableNotice.value = "Verifying installed model bytes…"
        preparation =
            owner.launch {
                try {
                    val application = getApplication<Application>()
                    val verified = withContext(Dispatchers.IO) { verifyVisionModel(File(application.filesDir, "vision-experiment")) }
                    val cache = File(application.cacheDir, "vision-engine").apply { mkdirs() }
                    mutableNotice.value = null
                    if (foreground) chat.load(verified.path, cache.path)?.join()
                } catch (_: CancellationException) {
                    mutableNotice.value = "Model verification stopped."
                } catch (_: Exception) {
                    mutableNotice.value = "Model files could not be verified. Run the vision installer with the trusted model checksum."
                } finally {
                    mutablePreparing.value = false
                    preparation = null
                }
            }
    }

    fun selectImage(uri: Uri) {
        // Picker results can arrive during onStart, before this screen is foreground again.
        if (!foreground) {
            pendingImage = uri
            return
        }
        if (preparation != null || chat.state.value.busy) return
        if (selectedImages >= 10) {
            mutableNotice.value = "This experiment retains at most ten selected photos. Close and reopen it to begin again."
            return
        }
        mutablePreparing.value = true
        mutableNotice.value = "Preparing photo locally…"
        preparation =
            owner.launch {
                try {
                    val photo =
                        withContext(Dispatchers.IO) { importVisionImage(getApplication<Application>().contentResolver, uri, images) }
                    selectedImages += 1
                    mutableNotice.value = null
                    // Keep every imported file until native cleanup, including when selection is cancelled.
                    if (foreground) chat.selectImage(photo.path)?.join()
                } catch (_: CancellationException) {
                    mutableNotice.value = "Photo selection stopped."
                } catch (_: Exception) {
                    mutableNotice.value =
                        "Could not prepare this photo. Choose a local JPEG, PNG or WebP smaller than 20 MiB."
                } finally {
                    mutablePreparing.value = false
                    preparation = null
                }
            }
    }

    fun send(prompt: String): Boolean {
        if (!foreground || mutablePreparing.value) return false
        mutableNotice.value = null
        return chat.send(prompt) != null
    }

    fun reset() {
        if (mutablePreparing.value) return
        mutableNotice.value = null
        chat.reset()
    }

    fun stop() {
        preparation?.cancel()
        chat.stop()
    }

    fun onForeground() {
        foreground = true
        pendingImage?.let { uri ->
            pendingImage = null
            selectImage(uri)
        }
    }

    fun onBackground() {
        foreground = false
        stop()
    }

    override fun onCleared() {
        onBackground()
        val preparationJob = preparation
        owner.launch {
            preparationJob?.join()
            chat.close().join()
            // Failed native cleanup quarantines its image inputs for the process lifetime.
            if (chat.state.value.phase == VisionPhase.CLOSED) withContext(Dispatchers.IO) { images.deleteRecursively() }
            owner.cancel()
        }
    }
}
