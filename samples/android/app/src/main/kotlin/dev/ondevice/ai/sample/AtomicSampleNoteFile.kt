package dev.ondevice.ai.sample

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/** Android's atomic replacement and legacy-backup recovery, owned by one serialized note store. */
internal class AtomicSampleNoteFile(
    private val base: File,
) : SampleNoteFile {
    private val atomic = AtomicFile(base)

    override fun openRead(): InputStream? =
        try {
            atomic.openRead()
        } catch (missing: FileNotFoundException) {
            if (!base.exists() && !File(base.path + ".bak").exists()) null else throw missing
        }

    override fun replace(bytes: ByteArray) {
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            atomic.finishWrite(output)
        } catch (failure: Throwable) {
            atomic.failWrite(output)
            throw failure
        }
    }
}
