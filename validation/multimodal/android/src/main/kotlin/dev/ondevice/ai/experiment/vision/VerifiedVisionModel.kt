package dev.ondevice.ai.experiment.vision

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** Model bytes verified against the explicit trusted digest supplied to the installer. */
internal data class VerifiedVisionModel(
    val path: String,
    val sha256: String,
    val sizeBytes: Long,
)

/** Checks the separately installed experiment files; it never acquires weights. Call off the UI thread. */
internal suspend fun verifyVisionModel(directory: File): VerifiedVisionModel {
    require(directory.isDirectory && !Files.isSymbolicLink(directory.toPath())) { "Install the vision model first." }
    val profile = File(directory, "model.json")
    val model = File(directory, "model.litertlm")
    require(profile.isFile && !Files.isSymbolicLink(profile.toPath()) && profile.length() in 1..4_096) {
        "Install the vision model first."
    }
    val fields = Json.parseToJsonElement(profile.readText()).jsonObject
    require(fields.keys == setOf("schemaVersion", "modelSha256", "modelSizeBytes", "runtimeVersion")) {
        "The model profile is invalid."
    }
    require(fields.getValue("schemaVersion").jsonPrimitive.int == 1) { "The model profile is unsupported." }
    require(fields.getValue("runtimeVersion").jsonPrimitive.content == "0.20.0") { "The model runtime is unsupported." }
    val size = fields.getValue("modelSizeBytes").jsonPrimitive.long
    val expected = fields.getValue("modelSha256").jsonPrimitive.content
    require(size in 1..6_442_450_944L && expected.matches(Regex("[0-9a-f]{64}"))) { "The model profile is invalid." }
    require(model.isFile && !Files.isSymbolicLink(model.toPath()) && model.length() == size) {
        "The model is incomplete. Reinstall the experiment."
    }
    val digest = MessageDigest.getInstance("SHA-256")
    var read = 0L
    model.inputStream().use { input ->
        val buffer = ByteArray(262_144)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            read += count
            require(read <= size) { "The model changed during verification." }
            digest.update(buffer, 0, count)
        }
    }
    val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    require(read == size && actual == expected) { "The model checksum differs. Reinstall the experiment." }
    return VerifiedVisionModel(model.path, actual, size)
}
