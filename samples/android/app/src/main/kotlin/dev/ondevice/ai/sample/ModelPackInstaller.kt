package dev.ondevice.ai.sample

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * Imports only the application's pinned, uncompressed model pack. No model is downloaded here.
 *
 * The caller serializes imports and unloads native models first. A bounded copy of the archive lets
 * ZipFile validate its central directory before extraction. All files are verified in a private
 * staging directory before any installed file changes. Loaders verify the files again before use.
 */
class ModelPackInstaller internal constructor(
    private val root: File,
    private val catalog: DemoModelCatalog,
    private val openOutput: (File) -> OutputStream,
) {
    constructor(root: File, catalog: DemoModelCatalog) : this(root, catalog, { it.outputStream() })

    val inboxFile: File = File(root, "inbox/demo-models.zip")

    fun isInstalled(entry: String): Boolean {
        val asset = catalog.assets.singleOrNull { it.entry == entry } ?: return false
        val file = installed(asset)
        return !Files.isSymbolicLink(file.toPath()) && file.isFile && file.length() == asset.sizeBytes
    }

    suspend fun verifyInstalled(entry: String): File =
        withContext(Dispatchers.IO) {
            safeImport {
                val asset = catalog.asset(entry)
                val file = installed(asset)
                requireRegular(file)
                file.inputStream().use { verify(it, asset) }
                file
            }
        }

    suspend fun importInbox() {
        importPack {
            requireRegular(inboxFile)
            inboxFile.inputStream()
        }
        withContext(Dispatchers.IO + NonCancellable) {
            if (!inboxFile.delete()) throw SampleFailure("Models imported; the inbox archive could not be removed.")
        }
    }

    suspend fun importPack(open: () -> InputStream) =
        withContext(Dispatchers.IO) {
            safeImport {
                if (!root.mkdirs() && !root.isDirectory) throw IOException()
                if (Files.isSymbolicLink(root.toPath())) throw IOException()
                val staging = Files.createTempDirectory(root.toPath(), ".import-").toFile()
                try {
                    val archive = File(staging, "pack.zip")
                    open().use { source ->
                        openOutput(archive).use { target ->
                            val maximum = catalog.assets.sumOf { it.sizeBytes } + 65_536L
                            var count = 0L
                            val buffer = ByteArray(BUFFER_BYTES)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = source.read(buffer, 0, minOf(buffer.size.toLong(), maximum - count + 1).toInt())
                                if (read < 0) break
                                if (read == 0) throw IOException()
                                count += read
                                if (count > maximum) throw SampleFailure("Model archive exceeds its supported size.")
                                target.write(buffer, 0, read)
                            }
                        }
                    }
                    validateArchiveDirectory(archive)
                    ZipFile(archive).use { zip ->
                        val entries = mutableListOf<ZipEntry>()
                        val enumeration = zip.entries()
                        while (enumeration.hasMoreElements()) {
                            if (entries.size >= catalog.assets.size) throw SampleFailure("Model archive has too many entries.")
                            entries += enumeration.nextElement()
                        }
                        if (entries.size != catalog.assets.size || entries.map { it.name }.toSet().size != entries.size) {
                            throw SampleFailure("Model archive has missing or duplicate entries.")
                        }
                        entries.forEach { entry ->
                            currentCoroutineContext().ensureActive()
                            val asset = catalog.asset(entry.name)
                            if (entry.isDirectory ||
                                entry.method != ZipEntry.STORED ||
                                entry.size != asset.sizeBytes ||
                                entry.compressedSize != asset.sizeBytes
                            ) {
                                throw SampleFailure("Unsupported model archive entry.")
                            }
                            val file = File(staging, "verified/${asset.entry}")
                            if (!file.parentFile!!.mkdirs() && !file.parentFile!!.isDirectory) throw IOException()
                            zip.getInputStream(entry).use { source ->
                                openOutput(file).use { target ->
                                    verify(source, asset) { buffer, count -> target.write(buffer, 0, count) }
                                }
                            }
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    // Publishing is short and cannot be interrupted between verified, immutable files.
                    withContext(NonCancellable) {
                        catalog.assets.forEach { asset ->
                            val target = installed(asset)
                            requireParents(target)
                            if (!target.parentFile!!.mkdirs() && !target.parentFile!!.isDirectory) throw IOException()
                            requireParents(target)
                            Files.move(
                                File(staging, "verified/${asset.entry}").toPath(),
                                target.toPath(),
                                StandardCopyOption.ATOMIC_MOVE,
                                StandardCopyOption.REPLACE_EXISTING,
                            )
                        }
                    }
                } finally {
                    staging.deleteRecursively()
                }
            }
        }

    private fun installed(asset: DemoAsset): File = File(root, "installed/${asset.entry}")

    private fun validateArchiveDirectory(file: File) {
        // The pack is deliberately a small-entry, non-ZIP64, comment-free format. Check the footer
        // before ZipFile allocates a central-directory index for an untrusted archive.
        RandomAccessFile(file, "r").use { source ->
            if (source.length() < 22) throw SampleFailure("Incomplete model archive.")
            source.seek(source.length() - 22)
            val bytes = ByteArray(22)
            source.readFully(bytes)
            val footer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (footer.int != 0x06054b50 ||
                footer.short.toInt() != 0 ||
                footer.short.toInt() != 0 ||
                footer.short.toInt() != catalog.assets.size ||
                footer.short.toInt() != catalog.assets.size
            ) {
                throw SampleFailure("Unsupported model archive directory.")
            }
            val size = footer.int.toLong() and 0xffffffffL
            val offset = footer.int.toLong() and 0xffffffffL
            if (footer.short.toInt() != 0 || size !in 1L..65_536L || offset + size != source.length() - 22) {
                throw SampleFailure("Unsupported model archive directory.")
            }
        }
    }

    private fun requireParents(file: File) {
        var candidate: File? = file
        while (candidate != null) {
            if (Files.isSymbolicLink(candidate.toPath())) throw IOException()
            if (candidate == root) return
            candidate = candidate.parentFile
        }
        throw IOException()
    }

    private fun requireRegular(file: File) {
        requireParents(file)
        if (!file.isFile) throw SampleFailure("Import the verified model pack first.")
    }

    private suspend fun verify(
        stream: InputStream,
        asset: DemoAsset,
        write: ((ByteArray, Int) -> Unit)? = null,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_BYTES)
        var remaining = asset.sizeBytes
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt())
            if (read < 0) break
            if (read == 0) throw IOException()
            if (read > remaining) throw SampleFailure("Model asset exceeds its pinned size.")
            digest.update(buffer, 0, read)
            write?.invoke(buffer, read)
            remaining -= read
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (remaining != 0L || sha256 != asset.sha256) throw SampleFailure("Model asset integrity check failed.")
    }

    private suspend fun <T> safeImport(block: suspend () -> T): T =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SampleFailure) {
            throw failure
        } catch (_: IOException) {
            throw SampleFailure("Could not import or verify the model pack.")
        } catch (_: SecurityException) {
            throw SampleFailure("Could not access the model pack.")
        } catch (_: IllegalArgumentException) {
            throw SampleFailure("Unsupported model pack.")
        }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}
