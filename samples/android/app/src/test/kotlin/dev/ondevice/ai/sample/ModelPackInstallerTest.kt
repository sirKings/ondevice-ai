package dev.ondevice.ai.sample

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelPackInstallerTest {
    private val directory = Files.createTempDirectory("sample-model-pack-").toFile()
    private val payloads =
        linkedMapOf(
            "text/model.litertlm" to "model".toByteArray(),
            "text/MODEL_CARD.md" to "text license".toByteArray(),
            "search/model.onnx" to "graph".toByteArray(),
            "search/vocab.txt" to "vocab".toByteArray(),
            "search/MODEL_CARD.md" to "search license".toByteArray(),
        )
    private val catalog =
        DemoModelCatalog(
            payloads.map { (name, bytes) ->
                DemoAsset(name, bytes.size.toLong(), sha256(bytes), "example/model", "a".repeat(40), name)
            },
            DemoTextProfile("text/model.litertlm", 2048, 128, 536870912L, "0.20.0", "Apache-2.0"),
            DemoSearchProfile("search/model.onnx", "search/vocab.txt", 384, 30522, 256, 268435456L, "1.24.3", "Apache-2.0"),
        )
    private val installer = ModelPackInstaller(directory, catalog)

    @After
    fun cleanup() {
        directory.deleteRecursively()
    }

    @Test
    fun verifiesEveryFileBeforeMakingItAvailable() =
        runBlocking {
            var closed = false
            val input =
                object : ByteArrayInputStream(archive(payloads)) {
                    override fun close() {
                        closed = true
                        super.close()
                    }
                }
            assertFalse(installer.isInstalled(catalog.text.asset))
            installer.importPack { input }
            assertTrue(closed)
            payloads.forEach { (entry, expected) ->
                assertTrue(installer.isInstalled(entry))
                assertContentEquals(expected, installer.verifyInstalled(entry).readBytes())
            }
            assertNoStaging()
        }

    @Test
    fun invalidImportPreservesAllPreviouslyVerifiedFiles() =
        runBlocking {
            installer.importPack { archive(payloads).inputStream() }
            val corrupt = payloads.toMutableMap().apply { put("search/model.onnx", "wrong".toByteArray()) }
            assertFailsWith<SampleFailure> { installer.importPack { archive(corrupt).inputStream() } }
            payloads.forEach { (entry, expected) ->
                assertContentEquals(expected, installer.verifyInstalled(entry).readBytes())
            }
            assertNoStaging()
        }

    @Test
    fun malformedReplacementArchivesPreserveEveryPreviouslyVerifiedFile() =
        runBlocking {
            installer.importPack { archive(payloads).inputStream() }
            val good = archive(payloads)
            val corruptDirectory = good.copyOf().apply { this[size - 22] = 0 }
            val tampered = payloads.toMutableMap().apply { put("search/model.onnx", "wrong".toByteArray()) }
            val replacements =
                listOf(
                    corruptDirectory,
                    good.copyOf(good.size - 2),
                    archive(payloads + ("extra" to byteArrayOf(1))),
                    archive(payloads.filterKeys { it != "search/vocab.txt" } + ("../escaped" to byteArrayOf(1))),
                    archive(tampered),
                )
            replacements.forEach { bytes ->
                assertFailsWith<SampleFailure> { installer.importPack { bytes.inputStream() } }
                assertInstalledPayloads()
                assertNoStaging()
            }
            assertFalse(File(directory.parentFile, "escaped").exists())
        }

    @Test
    fun cancelledReplacementClosesInputAndPreservesPreviouslyVerifiedFiles() =
        runBlocking {
            installer.importPack { archive(payloads).inputStream() }
            val operation = Job()
            var closed = false
            val input =
                object : ByteArrayInputStream(archive(payloads)) {
                    override fun read(
                        buffer: ByteArray,
                        offset: Int,
                        count: Int,
                    ): Int = super.read(buffer, offset, count).also { operation.cancel() }

                    override fun close() {
                        closed = true
                        super.close()
                    }
                }
            assertFailsWith<CancellationException> { withContext(operation) { installer.importPack { input } } }
            assertTrue(closed)
            assertTrue(operation.isCancelled)
            assertInstalledPayloads()
            assertNoStaging()
        }

    @Test
    fun partialArchiveWriteFailurePreservesInstalledFilesAndClosesTheOutput() =
        runBlocking { assertWriteFailurePreservesInstalled(extractedEntry = null) }

    @Test
    fun partialExtractedAssetWriteFailurePreservesInstalledFilesAndClosesTheOutput() =
        runBlocking { assertWriteFailurePreservesInstalled(extractedEntry = "search/vocab.txt") }

    @Test
    fun interruptedSourceReadIsNotReportedAsAStorageFailureAndPreservesInstalledFiles() =
        runBlocking {
            installer.importPack { archive(payloads).inputStream() }
            var closed = false
            val input =
                object : ByteArrayInputStream(archive(payloads)) {
                    var reads = 0

                    override fun read(
                        buffer: ByteArray,
                        offset: Int,
                        count: Int,
                    ): Int {
                        if (reads++ > 0) throw IOException("Private input details must not escape.")
                        return super.read(buffer, offset, minOf(count, 16))
                    }

                    override fun close() {
                        closed = true
                        super.close()
                    }
                }
            val failure = assertFailsWith<SampleFailure> { installer.importPack { input } }
            assertEquals("Could not import or verify the model pack.", failure.message)
            assertTrue(closed)
            assertInstalledPayloads()
            assertNoStaging()
        }

    @Test
    fun rejectsMissingExtraTraversalAndDuplicateEntries() =
        runBlocking {
            val cases =
                listOf(
                    archive(payloads.filterKeys { it != "search/vocab.txt" }),
                    archive(payloads + ("extra" to byteArrayOf(1))),
                    archive(payloads.filterKeys { it != "search/vocab.txt" } + ("../escaped" to byteArrayOf(1))),
                    replaceAscii(
                        archive(
                            payloads.filterKeys { it != "text/MODEL_CARD.md" } +
                                ("text/other.litertlm" to payloads.getValue("text/model.litertlm")),
                        ),
                        "text/other.litertlm",
                        "text/model.litertlm",
                    ),
                )
            cases.forEach { bytes ->
                assertFailsWith<SampleFailure> { installer.importPack { bytes.inputStream() } }
                assertTrue(payloads.keys.none { installer.isInstalled(it) })
                assertNoStaging()
            }
            assertFalse(File(directory.parentFile, "escaped").exists())
        }

    @Test
    fun rejectsTruncatedArchiveOversizedInputAndCompressedEntries() =
        runBlocking {
            val good = archive(payloads)
            val compressed =
                ByteArrayOutputStream()
                    .also { output ->
                        ZipOutputStream(output).use { zip ->
                            payloads.forEach { (name, bytes) ->
                                zip.putNextEntry(ZipEntry(name))
                                zip.write(bytes)
                                zip.closeEntry()
                            }
                        }
                    }.toByteArray()
            val tooLarge = ByteArray(payloads.values.sumOf { it.size } + 65_537)
            listOf(good.copyOf(good.size - 2), compressed, tooLarge).forEach { bytes ->
                assertFailsWith<SampleFailure> { installer.importPack { bytes.inputStream() } }
                assertNoStaging()
            }
        }

    @Test
    fun cancellationClosesInputAndRemovesStaging() =
        runBlocking {
            val operation = Job()
            var closed = false
            val input =
                object : ByteArrayInputStream(archive(payloads)) {
                    override fun read(
                        buffer: ByteArray,
                        offset: Int,
                        count: Int,
                    ): Int {
                        val read = super.read(buffer, offset, count)
                        operation.cancel()
                        return read
                    }

                    override fun close() {
                        closed = true
                        super.close()
                    }
                }
            assertFailsWith<CancellationException> { withContext(operation) { installer.importPack { input } } }
            assertTrue(closed)
            assertTrue(payloads.keys.none { installer.isInstalled(it) })
            assertNoStaging()
        }

    @Test
    fun inboxIsRetainedOnFailureAndRemovedAfterSuccessfulImport() =
        runBlocking {
            installer.inboxFile.parentFile!!.mkdirs()
            installer.inboxFile.writeBytes(byteArrayOf(1))
            assertFailsWith<SampleFailure> { installer.importInbox() }
            assertTrue(installer.inboxFile.exists())
            installer.inboxFile.writeBytes(archive(payloads))
            installer.importInbox()
            assertFalse(installer.inboxFile.exists())
            assertTrue(installer.isInstalled(catalog.text.asset))
        }

    @Test
    fun verificationDetectsSameSizeTamperingBeforeNativeLoading() =
        runBlocking<Unit> {
            installer.importPack { archive(payloads).inputStream() }
            val file = installer.verifyInstalled(catalog.text.asset)
            file.writeBytes("wrong".toByteArray())
            assertTrue(installer.isInstalled(catalog.text.asset))
            assertFailsWith<SampleFailure> { installer.verifyInstalled(catalog.text.asset) }
            assertFalse(installer.isInstalled("../model"))
            assertFailsWith<SampleFailure> { installer.verifyInstalled("../model") }
        }

    @Test
    fun rejectsSymlinkedInstalledParentWithoutWritingOutsideRoot() =
        runBlocking {
            val outside = File(directory, "outside").apply { mkdirs() }
            File(directory, "installed").mkdirs()
            Files.createSymbolicLink(File(directory, "installed/text").toPath(), outside.toPath())
            assertFailsWith<SampleFailure> { installer.importPack { archive(payloads).inputStream() } }
            assertTrue(outside.listFiles()!!.isEmpty())
            assertNoStaging()
        }

    @Test
    fun bundledCatalogParserRejectsDuplicateKeysUnknownFieldsAndUnsupportedProfiles() {
        val source = File("src/main/assets/model-catalog.json").readText()
        val parsed = DemoModelCatalog.fromJson(source)
        assertEquals(5, parsed.assets.size)
        assertEquals(384, parsed.search.dimensions)
        assertFailsWith<SampleFailure> {
            DemoModelCatalog.fromJson(source.replace("\"formatVersion\": 1", "\"formatVersion\": 1, \"formatVersion\": 1"))
        }
        assertFailsWith<SampleFailure> {
            DemoModelCatalog.fromJson(
                source.replace("\"formatVersion\": 1", "\"unknown\": 1, \"formatVersion\": 1"),
            )
        }
        assertFailsWith<SampleFailure> { DemoModelCatalog.fromJson(source.replace("\"dimensions\": 384", "\"dimensions\": 768")) }
        assertFailsWith<SampleFailure> {
            DemoModelCatalog.fromJson(source.replace("\"sourcePath\": \"vocab.txt\"", "\"sourcePath\": \"../vocab.txt\""))
        }
    }

    private fun assertNoStaging() {
        assertTrue(directory.listFiles()!!.none { it.name.startsWith(".import-") })
    }

    private suspend fun assertInstalledPayloads() {
        payloads.forEach { (entry, expected) ->
            assertContentEquals(expected, installer.verifyInstalled(entry).readBytes())
        }
    }

    private suspend fun assertWriteFailurePreservesInstalled(extractedEntry: String?) {
        installer.importPack { archive(payloads).inputStream() }
        var outputClosed = false
        var bytesWritten = 0
        var injected = false
        var writeFailureEnabled = true
        val failing =
            ModelPackInstaller(directory, catalog) { file ->
                val matches =
                    if (extractedEntry == null) {
                        file.name == "pack.zip"
                    } else {
                        file.path.endsWith("verified/$extractedEntry")
                    }
                if (!matches || !writeFailureEnabled) {
                    file.outputStream()
                } else {
                    object : FilterOutputStream(file.outputStream()) {
                        override fun write(
                            buffer: ByteArray,
                            offset: Int,
                            count: Int,
                        ) {
                            val partial = minOf(2, count)
                            out.write(buffer, offset, partial)
                            bytesWritten += partial
                            injected = true
                            throw IOException("Injected ENOSPC-like output write failure.")
                        }

                        override fun close() {
                            outputClosed = true
                            super.close()
                        }
                    }
                }
            }
        val failure = assertFailsWith<SampleFailure> { failing.importPack { archive(payloads).inputStream() } }
        assertEquals("Could not import or verify the model pack.", failure.message)
        assertTrue(injected)
        assertTrue(bytesWritten > 0)
        assertTrue(outputClosed)
        assertInstalledPayloads()
        assertNoStaging()
        writeFailureEnabled = false
        failing.importPack { archive(payloads).inputStream() }
        payloads.forEach { (entry, expected) ->
            assertContentEquals(expected, failing.verifyInstalled(entry).readBytes())
        }
        assertEquals(payloads.size, directory.walkTopDown().count { it.isFile })
        assertNoStaging()
    }

    private fun archive(entries: Map<String, ByteArray>): ByteArray =
        ByteArrayOutputStream()
            .also { output ->
                ZipOutputStream(output).use { zip ->
                    entries.forEach { (name, bytes) ->
                        val entry =
                            ZipEntry(name).apply {
                                method = ZipEntry.STORED
                                size = bytes.size.toLong()
                                compressedSize = size
                                crc = CRC32().apply { update(bytes) }.value
                            }
                        zip.putNextEntry(entry)
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
            }.toByteArray()

    private fun replaceAscii(
        bytes: ByteArray,
        source: String,
        target: String,
    ): ByteArray {
        require(source.length == target.length)
        val from = source.toByteArray()
        val to = target.toByteArray()
        return bytes.copyOf().also { result ->
            for (index in 0..result.size - from.size) {
                if (from.indices.all { result[index + it] == from[it] }) to.copyInto(result, index)
            }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
}
