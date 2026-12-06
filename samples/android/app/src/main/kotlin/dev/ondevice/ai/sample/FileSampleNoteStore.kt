package dev.ondevice.ai.sample

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** Recovery belongs in [openRead]; a failed [replace] must retain the last committed bytes. */
internal interface SampleNoteFile {
    fun openRead(): InputStream?

    fun replace(bytes: ByteArray)
}

/** Bounded private application data, independent of derived vectors and Android's file APIs. */
internal class FileSampleNoteStore(
    private val file: SampleNoteFile,
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SampleNoteStore {
    private val operations = Mutex()
    private val serializer = ListSerializer(SampleNote.serializer())

    override suspend fun load(): List<SampleNote> = withContext(processingDispatcher) { operations.withLock { read() } }

    override suspend fun save(note: SampleNote): Unit =
        withContext(processingDispatcher) {
            operations.withLock {
                val notes = read().filterNot { it.id == note.id } + note
                validate(notes)
                val bytes = Json.encodeToString(serializer, notes).encodeToByteArray()
                if (bytes.size > MAXIMUM_BYTES) throw tooLarge()
                currentCoroutineContext().ensureActive()
                try {
                    file.replace(bytes)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    throw SampleFailure("The note could not be saved. Previous notes were preserved.")
                } catch (_: SecurityException) {
                    throw SampleFailure("The note could not be saved. Previous notes were preserved.")
                }
            }
        }

    private suspend fun read(): List<SampleNote> =
        try {
            // Open first: AtomicFile may restore a backup whose size differs from the base file.
            val bytes = file.openRead()?.use { source -> readBounded(source) }
            if (bytes == null) {
                emptyList()
            } else {
                Json.decodeFromString(serializer, bytes.decodeToString(throwOnInvalidSequence = true)).also(::validate)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: SampleFailure) {
            throw failure
        } catch (_: Exception) {
            throw SampleFailure("Saved notes could not be opened.")
        }

    private suspend fun readBounded(source: InputStream): ByteArray {
        val bytes = ByteArrayOutputStream(BUFFER_BYTES)
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = MAXIMUM_BYTES - bytes.size()
            val count = source.read(buffer, 0, minOf(buffer.size, remaining + 1))
            if (count < 0) return bytes.toByteArray()
            if (count == 0) throw IOException()
            if (count > remaining) throw tooLarge()
            bytes.write(buffer, 0, count)
        }
    }

    private fun validate(notes: List<SampleNote>) {
        if (notes.size > MAXIMUM_NOTES) throw SampleFailure("This sample supports up to 32 notes.")
        if (notes.map { it.id }.toSet().size != notes.size ||
            notes.any {
                it.id.isBlank() ||
                    it.id.length > 128 ||
                    it.title.isBlank() ||
                    it.title.length > 100 ||
                    it.text.isBlank() ||
                    it.text.length > 4_096
            }
        ) {
            throw SampleFailure("Saved notes do not meet the sample's storage bounds.")
        }
    }

    private fun tooLarge() = SampleFailure("Saved notes exceed the sample's storage bound.")

    companion object {
        const val MAXIMUM_BYTES = 524_288
        const val MAXIMUM_NOTES = 32
        private const val BUFFER_BYTES = 8_192
    }
}
