package dev.ondevice.ai.experiment.vision

import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VisionModelFilesTest {
    private val directory = Files.createTempDirectory("vision-model-test-").toFile()
    private val bytes = "authored test fixture, no trained weights".encodeToByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun verifiesExactInstalledBytes() =
        runTest {
            install()
            val model = verifyVisionModel(directory)
            assertEquals(File(directory, "model.litertlm").path, model.path)
            assertEquals(bytes.size.toLong(), model.sizeBytes)
            assertEquals(hash, model.sha256)
        }

    @Test
    fun refusesModifiedWeightsAndIncompleteInstallation() =
        runTest {
            install()
            File(directory, "model.litertlm").writeBytes(ByteArray(bytes.size))
            assertFailsWith<IllegalArgumentException> { verifyVisionModel(directory) }
            File(directory, "model.json").delete()
            assertFailsWith<IllegalArgumentException> { verifyVisionModel(directory) }
        }

    @Test
    fun refusesAnotherRuntimeAndOversizedProfile() =
        runTest {
            install(runtime = "0.21.0")
            assertFailsWith<IllegalArgumentException> { verifyVisionModel(directory) }
            File(directory, "model.json").writeText(" ".repeat(4_097))
            assertFailsWith<IllegalArgumentException> { verifyVisionModel(directory) }
        }

    @Test
    fun refusesSymlinkedModel() =
        runTest {
            install()
            val target = File(directory, "original.litertlm")
            File(directory, "model.litertlm").renameTo(target)
            Files.createSymbolicLink(File(directory, "model.litertlm").toPath(), target.toPath())
            assertFailsWith<IllegalArgumentException> { verifyVisionModel(directory) }
        }

    private fun install(runtime: String = "0.20.0") {
        File(directory, "model.litertlm").writeBytes(bytes)
        File(directory, "model.json").writeText(
            """{"schemaVersion":1,"modelSha256":"$hash","modelSizeBytes":${bytes.size},"runtimeVersion":"$runtime"}""",
        )
    }
}
