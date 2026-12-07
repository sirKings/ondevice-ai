package dev.ondevice.ai.sample

import android.app.ActivityManager
import android.app.Application
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.litert.AndroidLiteRtBackend
import dev.ondevice.ai.litert.LiteRtModel
import dev.ondevice.ai.litert.LiteRtProvider
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.OnDeviceAi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

/** The sample initializes the global library once; model ownership stays explicit below. */
class QwenSampleApplication : Application() {
    lateinit var chat: QwenChatController
        private set

    override fun onCreate() {
        super.onCreate()
        val directory = File(filesDir, "larger-model-validation/qwen2.5-1.5b-int8")
        val resources = LocalInferenceResources(4_294_967_296L)
        val provider =
            LiteRtProvider(
                backend = AndroidLiteRtBackend(),
                // Manual reply controls use a separate 2048/512 profile. The verified asset
                // lock and the original 2048/64 acceptance profile remain unchanged.
                model = LiteRtModel(File(directory, "model.litertlm").path, 2048, 512, 4_294_967_296L),
                resources = resources,
                maximumResponseCharacters = 16_384,
            )

        OnDeviceAi.initialize(
            provider = provider,
            maxOutputTokens = 256,
            policy = localOnly(maxAttempts = 1),
        )

        chat =
            QwenChatController(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                loadModel = {
                    withContext(Dispatchers.IO) {
                        verifyQwenFiles(directory)
                        val memory = ActivityManager.MemoryInfo()
                        getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
                        if (memory.lowMemory || memory.availMem < 3_221_225_472L) {
                            throw QwenUiFailure("Qwen needs more available memory. Close some apps, then tap Load model.")
                        }
                        if (provider.load() !is InferenceResult.Success) {
                            throw QwenUiFailure("The model could not load. Tap Load model to retry.")
                        }
                    }
                },
                unloadModel = {
                    withContext(Dispatchers.IO) {
                        if (provider.unload() !is InferenceResult.Success || resources.reservedBytes.value != 0L) {
                            throw QwenUiFailure("Model cleanup could not finish. Tap Load model to retry.")
                        }
                    }
                },
                stream = { prompt, maxOutputTokens -> OnDeviceAi.stream(prompt, maxOutputTokens = maxOutputTokens) },
            )
    }

    private suspend fun verifyQwenFiles(directory: File) {
        val bytes =
            assets.open("larger-model.lock.json").use { source ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4_096)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = source.read(buffer, 0, minOf(buffer.size, 16_385 - output.size()))
                    if (count < 0) break
                    if (count <= 0 || output.size() + count > 16_384) throw invalidFiles()
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        if (digest(bytes) != "cf599114d924655a4692272b5870fdf3706cb94a48697bcdac519bfd54f0c457") throw invalidFiles()
        if (!directory.isDirectory ||
            Files.isSymbolicLink(directory.toPath()) ||
            Files.isSymbolicLink(directory.parentFile!!.toPath())
        ) {
            throw missingFiles()
        }
        val entries =
            Json
                .parseToJsonElement(bytes.decodeToString())
                .jsonObject
                .getValue("assets")
                .jsonArray
        val expectedNames = setOf("model.litertlm", "conversion-card.md", "upstream-card.md", "LICENSE")
        if (entries.size != 4 ||
            entries
                .map {
                    it.jsonObject
                        .getValue("path")
                        .jsonPrimitive.content
                }.toSet() != expectedNames
        ) {
            throw invalidFiles()
        }
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val asset = entry.jsonObject
            val file = File(directory, asset.getValue("path").jsonPrimitive.content)
            val size = asset.getValue("sizeBytes").jsonPrimitive.long
            if (!file.isFile) throw missingFiles()
            if (Files.isSymbolicLink(file.toPath()) || file.length() != size) throw invalidFiles()
            val actual = file.inputStream().use { hashFile(it, size) }
            if (actual != asset.getValue("sha256").jsonPrimitive.content) throw invalidFiles()
        }
    }

    private suspend fun hashFile(
        input: InputStream,
        size: Long,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(262_144)
        var remaining = size
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
            if (count < 0) break
            if (count <= 0 || count > remaining) throw invalidFiles()
            digest.update(buffer, 0, count)
            remaining -= count
        }
        if (remaining != 0L) throw invalidFiles()
        return hex(digest.digest())
    }

    private fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun missingFiles() = QwenUiFailure("Model files are not ready. Tap Load model after installation finishes.")

    private fun invalidFiles() = QwenUiFailure("Model files could not be verified. Run the Qwen sample installer again.")
}
