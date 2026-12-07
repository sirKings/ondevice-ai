package dev.ondevice.ai.sample

import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.MemoryVectorStore
import dev.ondevice.ai.sessions.ChatEvent
import dev.ondevice.ai.sessions.MemorySessionStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Real pinned assets and LiteRT generation after rejected imports. Write failures are injected in
 * this test's private staging files; this never attempts to exhaust the device's actual storage.
 * Ephemeral stores isolate this import test from the example's ordinary conversations and notes.
 */
@RunWith(AndroidJUnit4::class)
class SampleModelIntegrityAcceptanceTest {
    @get:Rule
    val foregroundActivity = ActivityScenarioRule(AdvancedExamplesActivity::class.java)

    @Test(timeout = 600_000)
    fun failedImportsPreservePinnedAssetsAndRealGeneration() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(BuildConfig.TEST_HOST && instrumentation.targetContext.packageName == TEST_PACKAGE) {
            "Real-model acceptance requires the isolated automation flavor."
        }
        val app = instrumentation.targetContext.applicationContext as SampleApplication
        val report = IntegrityReport()
        val reports = File(app.filesDir, "sample-validation")
        check(reports.mkdirs() || reports.isDirectory)
        var workspace: File? = null
        var primaryFailure: Throwable? = null
        try {
            val catalogBytes = app.assets.open("model-catalog.json").use { it.readBytes() }
            val catalog = DemoModelCatalog.fromJson(catalogBytes.decodeToString())
            report.put("catalogSha256", sha256(catalogBytes))
            report.put("modelAssetsSha256", buildJsonObject { catalog.assets.forEach { put(it.entry, it.sha256) } })
            runBlocking(Dispatchers.IO) {
                val working = Files.createTempDirectory(reports.toPath(), "integrity-work-").toFile()
                workspace = working
                val sourcePack = File(working, "source.zip")
                instrumentation.context.assets.open("demo-models-v1.zip").use { source ->
                    sourcePack.outputStream().use { target -> source.copyTo(target, BUFFER_BYTES) }
                }
                val modelRoot = File(working, "models")
                val writes = InjectedWrites()
                val installer = ModelPackInstaller(modelRoot, catalog, writes::open)
                val resources = LocalInferenceResources(768L * 1024 * 1024)
                val runtime: SampleRuntime =
                    DefaultSampleRuntime(
                        AndroidSamplePlatform(app.foreground, catalog, installer, resources),
                        MemorySessionStore(),
                        MemoryVectorStore(),
                        FileSampleNoteStore(AtomicSampleNoteFile(File(working, "notes.json"))),
                    )
                try {
                    runtime.importModels { sourcePack.inputStream() }
                    verifyAllInstalled(installer, catalog)
                    val completed = mutableListOf<JsonElement>()
                    var generations = 0
                    var successfulImportRetries = 0
                    var minimumPrivateModelFilesAfterRetry = Int.MAX_VALUE
                    CASE_IDS.forEach { caseId ->
                        writes.caseId = caseId
                        val fixture = File(working, "variant.zip")
                        var inputClosed = false
                        try {
                            val pack =
                                if (caseId in ZIP_VARIANTS) {
                                    writeZipVariant(sourcePack, fixture, caseId)
                                    fixture
                                } else {
                                    sourcePack
                                }
                            val operation = if (caseId == "cancelled_archive_copy") Job() else null
                            val open = {
                                alteredInput(pack, caseId, operation) { inputClosed = true }
                            }
                            if (operation != null) {
                                assertFailsWith<CancellationException> {
                                    withContext(operation) { runtime.importModels(open) }
                                }
                                assertTrue(operation.isCancelled)
                                report.put("cancellationObserved", true)
                            } else {
                                assertFailsWith<SampleFailure> { runtime.importModels(open) }
                            }
                            assertTrue(inputClosed, "Rejected imports must close their source.")
                            if (caseId in WRITE_FAILURES) {
                                assertEquals(1, writes.failureCount)
                                assertTrue(writes.bytesWritten > 0 && writes.outputClosed)
                            }
                            writes.caseId = null
                            verifyAllInstalled(installer, catalog)
                            assertNoStaging(modelRoot)
                            if (caseId in WRITE_FAILURES) {
                                // Retry the valid pack through the same runtime, installer and root.
                                // Loading the old model alone would not establish import recovery.
                                runtime.importModels { sourcePack.inputStream() }
                                verifyAllInstalled(installer, catalog)
                                assertNoStaging(modelRoot)
                                val privateFiles = modelRoot.walkTopDown().count { it.isFile }
                                // Native inference may leave auxiliary files beside the five pinned assets.
                                // Measure the whole private inventory; only catalog assets are loadable.
                                assertTrue(privateFiles >= catalog.assets.size)
                                minimumPrivateModelFilesAfterRetry = minOf(minimumPrivateModelFilesAfterRetry, privateFiles)
                                successfulImportRetries++
                            }
                            assertFalse(File(modelRoot, "escaped").exists())
                            assertFalse(File(working, "escaped").exists())
                            generateRealTurn(runtime)
                            generations++
                            runtime.releaseModels()
                            val models = runtime.snapshot().models
                            assertEquals(0L, models.reservedBytes)
                            assertFalse(models.textLoaded || models.searchLoaded)
                            // Check again after native use, rather than trusting existence/length alone.
                            verifyAllInstalled(installer, catalog)
                            assertNoStaging(modelRoot)
                            completed +=
                                buildJsonObject {
                                    put("caseId", caseId)
                                    put("rejected", true)
                                    put("installedHashesUnchanged", true)
                                    put("stagingRemoved", true)
                                    put("realGenerationPassed", true)
                                    put("cleanupReservedBytes", models.reservedBytes)
                                }
                            report.put("cases", JsonArray(completed.toList()))
                        } finally {
                            writes.caseId = null
                            check(!fixture.exists() || fixture.delete())
                        }
                    }
                    report.put("caseCount", completed.size)
                    report.put("preservedAssetCount", catalog.assets.size)
                    report.put("allInstalledHashesUnchanged", true)
                    report.put("allStagingRemoved", true)
                    report.put("realGenerationCount", generations)
                    report.put("injectedWriteFailureCount", WRITE_FAILURES.size)
                    report.put("actualDiskFullTested", false)
                    assertEquals(WRITE_FAILURES.size, successfulImportRetries)
                    val remainingStagingEntries = modelRoot.listFiles()!!.count { it.name.startsWith(".import-") }
                    assertEquals(0, remainingStagingEntries)
                    report.put("successfulImportRetryCount", successfulImportRetries)
                    report.put("remainingStagingEntries", remainingStagingEntries)
                    report.put("minimumPrivateModelFileCountAfterRetry", minimumPrivateModelFilesAfterRetry)
                } finally {
                    try {
                        runtime.close()
                    } finally {
                        report.put("cleanupReservedBytes", resources.reservedBytes.value)
                        assertEquals(0L, resources.reservedBytes.value)
                    }
                }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            report.fail(failure)
            throw failure
        } finally {
            val removed =
                workspace?.let {
                    if (it.exists()) it.deleteRecursively()
                    !it.exists()
                } ?: true
            report.put("workspaceRemoved", removed)
            if (!removed) report.fail(IOException())
            File(reports, "integrity.json").writeText(report.json().toString())
            if (primaryFailure == null) check(removed) { "The private integrity fixtures could not be removed." }
        }
    }

    private suspend fun verifyAllInstalled(
        installer: ModelPackInstaller,
        catalog: DemoModelCatalog,
    ) {
        catalog.assets.forEach { asset ->
            val file = installer.verifyInstalled(asset.entry)
            assertEquals(asset.sizeBytes, file.length())
            assertEquals(asset.sha256, file.inputStream().use(::sha256))
        }
    }

    private suspend fun generateRealTurn(runtime: SampleRuntime) {
        runtime.selectBackend(TextBackend.DOWNLOADED)
        runtime.clearHistory()
        runtime.loadTextModel()
        assertTrue(runtime.snapshot().models.textLoaded)
        val events = withTimeout(90_000) { runtime.chat(PROMPT).toList() }
        assertIs<ChatEvent.Completed>(events.last())
        val snapshot = runtime.snapshot()
        assertEquals(TextBackend.DOWNLOADED, snapshot.backend)
        assertEquals(2, snapshot.messages.size)
        assertEquals(PROMPT, snapshot.messages.first().text)
        val answer = snapshot.messages.last().text
        assertTrue(answer.isNotBlank())
        assertFalse(answer.contains("scripted demo response", ignoreCase = true))
    }

    private fun assertNoStaging(root: File) {
        assertTrue(root.listFiles()!!.none { it.name.startsWith(".import-") })
    }

    private fun alteredInput(
        pack: File,
        caseId: String,
        operation: Job?,
        closed: () -> Unit,
    ): InputStream =
        object : FilterInputStream(pack.inputStream()) {
            private var position = 0L
            private val limit = pack.length() - if (caseId == "truncated_archive") 2 else 0
            private val corruptOffset = if (caseId == "corrupt_directory") pack.length() - 22 else -1

            override fun read(
                buffer: ByteArray,
                offset: Int,
                count: Int,
            ): Int {
                val available = minOf(count.toLong(), limit - position).toInt()
                if (available <= 0) return -1
                val read = super.read(buffer, offset, available)
                if (read > 0) {
                    if (corruptOffset >= position && corruptOffset < position + read) {
                        buffer[offset + (corruptOffset - position).toInt()] = 0
                    }
                    position += read
                    operation?.cancel()
                }
                return read
            }

            override fun close() {
                closed()
                super.close()
            }
        }

    private fun writeZipVariant(
        source: File,
        target: File,
        caseId: String,
    ) {
        ZipFile(source).use { original ->
            ZipOutputStream(target.outputStream()).use { output ->
                val entries = original.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val alteredCard =
                        if (caseId == "asset_digest_mismatch" && entry.name == "text/MODEL_CARD.md") {
                            original.getInputStream(entry).use { it.readBytes() }.apply { this[0] = (this[0].toInt() xor 1).toByte() }
                        } else {
                            null
                        }
                    val name =
                        if (caseId == "traversal_entry" && entry.name == "search/vocab.txt") "../escaped" else entry.name
                    output.putNextEntry(
                        ZipEntry(name).apply {
                            method = ZipEntry.STORED
                            size = entry.size
                            compressedSize = size
                            crc = alteredCard?.let { CRC32().apply { update(it) }.value } ?: entry.crc
                        },
                    )
                    if (alteredCard == null) {
                        original.getInputStream(entry).use { it.copyTo(output, BUFFER_BYTES) }
                    } else {
                        output.write(alteredCard)
                    }
                    output.closeEntry()
                }
                if (caseId == "extra_entry") {
                    val bytes = byteArrayOf(1)
                    output.putNextEntry(
                        ZipEntry("unlisted.txt").apply {
                            method = ZipEntry.STORED
                            size = bytes.size.toLong()
                            compressedSize = size
                            crc = CRC32().apply { update(bytes) }.value
                        },
                    )
                    output.write(bytes)
                    output.closeEntry()
                }
            }
        }
    }

    private class InjectedWrites {
        var caseId: String? = null
            set(value) {
                field = value
                failureCount = 0
                bytesWritten = 0
                outputClosed = false
            }
        var failureCount = 0
            private set
        var bytesWritten = 0
            private set
        var outputClosed = false
            private set

        fun open(file: File): OutputStream {
            val target = file.outputStream()
            val fail =
                (caseId == "archive_write_failure" && file.name == "pack.zip") ||
                    (caseId == "asset_write_failure" && file.path.endsWith("verified/search/vocab.txt"))
            if (!fail) return target
            return object : FilterOutputStream(target) {
                override fun write(
                    buffer: ByteArray,
                    offset: Int,
                    count: Int,
                ) {
                    val partial = minOf(count, 1_024)
                    out.write(buffer, offset, partial)
                    bytesWritten += partial
                    failureCount++
                    throw IOException("Injected ENOSPC-like output write failure.")
                }

                override fun close() {
                    outputClosed = true
                    super.close()
                }
            }
        }
    }

    private class IntegrityReport {
        private var status = "passed"
        private var failureClass: String? = null
        private val metrics = linkedMapOf<String, JsonElement>()

        fun put(
            key: String,
            value: String,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: Boolean,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: Number,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: JsonElement,
        ) {
            metrics[key] = value
        }

        fun fail(failure: Throwable) {
            status = "failed"
            failureClass = failure.javaClass.simpleName
        }

        fun json(): JsonObject =
            buildJsonObject {
                put("schemaVersion", 1)
                put("status", status)
                put("metrics", JsonObject(metrics))
                failureClass?.let { put("failureClass", it) }
            }
    }

    private companion object {
        const val TEST_PACKAGE = "dev.ondevice.ai.sample.testhost"
        const val BUFFER_BYTES = 128 * 1024
        const val PROMPT = "In one short sentence, what is Earth's Moon?"
        val CASE_IDS =
            listOf(
                "corrupt_directory",
                "truncated_archive",
                "extra_entry",
                "traversal_entry",
                "asset_digest_mismatch",
                "cancelled_archive_copy",
                "archive_write_failure",
                "asset_write_failure",
            )
        val ZIP_VARIANTS = setOf("extra_entry", "traversal_entry", "asset_digest_mismatch")
        val WRITE_FAILURES = setOf("archive_write_failure", "asset_write_failure")

        fun sha256(bytes: ByteArray): String = sha256(bytes.inputStream())

        fun sha256(source: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }
}
