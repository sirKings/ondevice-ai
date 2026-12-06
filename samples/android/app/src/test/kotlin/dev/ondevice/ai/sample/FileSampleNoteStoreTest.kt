package dev.ondevice.ai.sample

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileSampleNoteStoreTest {
    @Test
    fun escapedControlCharactersCannotCommitAnUnreadableOversizedDocument() =
        runTest {
            val file = MemoryNoteFile()
            val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))
            repeat(21) { index -> store.save(note(index, "\u0000".repeat(4_096))) }
            val before = file.committed!!.copyOf()
            val commits = file.commits

            val failure = assertFailsWith<SampleFailure> { store.save(note(21, "\u0000".repeat(4_096))) }
            assertEquals("Saved notes exceed the sample's storage bound.", failure.message)
            assertEquals(commits, file.commits)
            assertContentEquals(before, file.committed)
            assertEquals(21, store.load().size)
        }

    @Test
    fun all32MaximumLengthUnicodeNotesRemainReadableAndUpdatesReplaceById() =
        runTest {
            val file = MemoryNoteFile()
            val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))
            repeat(32) { index -> store.save(note(index, "漢".repeat(4_096))) }
            assertTrue(file.committed!!.size <= FileSampleNoteStore.MAXIMUM_BYTES)
            val loaded = store.load()
            assertEquals(32, loaded.size)
            assertTrue(loaded.all { it.text == "漢".repeat(4_096) })

            store.save(note(0, "Updated local note"))
            assertEquals(32, store.load().size)
            assertEquals("Updated local note", store.load().single { it.id == "note-0" }.text)
            val before = file.committed!!.copyOf()
            assertFailsWith<SampleFailure> { store.save(note(32)) }
            assertContentEquals(before, file.committed)
        }

    @Test
    fun backupOnlyStateIsRecoveredBeforeReadingInsteadOfReturningAnEmptyNotebook() =
        runTest {
            val original = listOf(note(0))
            val file = MemoryNoteFile(backup = encoded(original))
            val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))

            assertEquals(original, store.load())
            assertEquals(1, file.recoveries)
            assertTrue(file.backup == null)
            assertContentEquals(encoded(original), file.committed)
        }

    @Test
    fun oversizedRecoveredDataIsRejectedAfterAtMostOneBytePastTheLimit() =
        runTest {
            val file = MemoryNoteFile(committed = encoded(emptyList()), backup = ByteArray(FileSampleNoteStore.MAXIMUM_BYTES + 20_000))
            val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))

            assertFailsWith<SampleFailure> { store.load() }
            assertEquals(1, file.recoveries)
            assertEquals(FileSampleNoteStore.MAXIMUM_BYTES + 1, file.bytesRead)
            assertTrue(file.lastReadClosed)
        }

    @Test
    fun failedAtomicReplacementRetainsPreviousNotesAndHidesPrivateIoDiagnostics() =
        runTest {
            val original = listOf(note(0))
            val file = MemoryNoteFile(committed = encoded(original))
            val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))
            file.failReplacement = true

            val failure = assertFailsWith<SampleFailure> { store.save(note(1)) }
            assertFalse(failure.message.orEmpty().contains("private"))
            assertEquals(original, store.load())
            assertEquals(0, file.commits)
        }

    @Test
    fun invalidUtf8AndMalformedJsonFailWithoutOverwritingTheirSource() =
        runTest {
            for (bytes in listOf(byteArrayOf(0xc3.toByte(), 0x28), "[broken JSON".encodeToByteArray())) {
                val file = MemoryNoteFile(committed = bytes)
                val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))
                val failure = assertFailsWith<SampleFailure> { store.save(note(1)) }
                assertEquals("Saved notes could not be opened.", failure.message)
                assertContentEquals(bytes, file.committed)
                assertEquals(0, file.commits)
                assertTrue(file.lastReadClosed)
            }
        }

    @Test
    fun invalidStoredRecordsAndInvalidNewNotesCannotReplaceTheCommittedNotebook() =
        runTest {
            val invalidDocuments =
                listOf(
                    listOf(note(0), note(0)),
                    listOf(note(0).copy(title = " ")),
                    listOf(note(0).copy(text = "x".repeat(4_097))),
                    List(33) { note(it) },
                )
            for (notes in invalidDocuments) {
                val bytes = encoded(notes)
                val file = MemoryNoteFile(committed = bytes)
                val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))
                assertFailsWith<SampleFailure> { store.load() }
                assertContentEquals(bytes, file.committed)
                assertEquals(0, file.commits)
            }
            val valid = encoded(listOf(note(0)))
            val file = MemoryNoteFile(committed = valid)
            val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))
            assertFailsWith<SampleFailure> { store.save(note(1).copy(title = "x".repeat(101))) }
            assertContentEquals(valid, file.committed)
        }

    @Test
    fun missingFileIsAnEmptyNotebookAndReadFailuresRemainErrors() =
        runTest {
            val file = MemoryNoteFile()
            val store = FileSampleNoteStore(file, StandardTestDispatcher(testScheduler))
            assertTrue(store.load().isEmpty())
            file.failRead = true
            val failure = assertFailsWith<SampleFailure> { store.load() }
            assertEquals("Saved notes could not be opened.", failure.message)
        }

    private class MemoryNoteFile(
        var committed: ByteArray? = null,
        var backup: ByteArray? = null,
    ) : SampleNoteFile {
        var commits = 0
        var recoveries = 0
        var bytesRead = 0
        var lastReadClosed = false
        var failReplacement = false
        var failRead = false

        override fun openRead(): InputStream? {
            if (failRead) throw IOException("private read diagnostics")
            backup?.let {
                committed = it
                backup = null
                recoveries++
            }
            val bytes = committed ?: return null
            lastReadClosed = false
            return object : ByteArrayInputStream(bytes) {
                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = super.read(buffer, offset, length).also { if (it > 0) bytesRead += it }

                override fun close() {
                    lastReadClosed = true
                    super.close()
                }
            }
        }

        override fun replace(bytes: ByteArray) {
            if (failReplacement) throw IOException("private write diagnostics")
            committed = bytes.copyOf()
            commits++
        }
    }

    private companion object {
        fun note(
            index: Int,
            text: String = "A saved local note.",
        ) = SampleNote("note-$index", "Note $index", text)

        fun encoded(notes: List<SampleNote>): ByteArray =
            Json.encodeToString(ListSerializer(SampleNote.serializer()), notes).encodeToByteArray()
    }
}
