package dev.ondevice.ai.experiment.vision

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Runs the real Android decoding/orientation path on authored shapes, without a model or personal photo. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class VisionImageImportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun importsAndBoundsAnOddSizedPhoto() =
        runBlocking {
            withSource(1_537, 769) { source, output ->
                val result = importPhoto(source, output)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(result.path, bounds)
                assertTrue(bounds.outWidth in 1..1_024)
                assertTrue(bounds.outHeight in 1..1_024)
                assertEquals("image/jpeg", bounds.outMimeType)
                assertEquals(listOf(result.name), output.listFiles()!!.map { it.name })
            }
        }

    @Test
    fun appliesExifRotationAndStripsTheOriginalMetadata() =
        runBlocking {
            withSource(64, 32) { source, output ->
                ExifInterface(source).apply {
                    setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                    setAttribute(ExifInterface.TAG_ARTIST, "authored fixture metadata")
                    saveAttributes()
                }
                val result = importPhoto(source, output)
                val bitmap = BitmapFactory.decodeFile(result.path)
                try {
                    assertEquals(32, bitmap.width)
                    assertEquals(64, bitmap.height)
                    val top = bitmap.getPixel(16, 8)
                    val bottom = bitmap.getPixel(16, 56)
                    assertTrue(Color.red(top) > Color.blue(top) + 100)
                    assertTrue(Color.blue(bottom) > Color.red(bottom) + 100)
                    assertEquals(null, ExifInterface(result).getAttribute(ExifInterface.TAG_ARTIST))
                } finally {
                    bitmap.recycle()
                }
            }
        }

    @Test
    fun rejectsMalformedImagesWithoutLeavingSourceOrOutputFiles() =
        runBlocking {
            withSource(64, 32) { source, output ->
                source.writeText("authored invalid image, not personal media")
                assertFailsWith<IllegalArgumentException> { importPhoto(source, output) }
                assertTrue(output.listFiles().orEmpty().isEmpty())
            }
        }

    private suspend fun withSource(
        width: Int,
        height: Int,
        block: suspend (File, File) -> Unit,
    ) {
        val directory = File(context.cacheDir, "vision-import-test-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val source = File(directory, "authored.jpg")
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                val paint = Paint()
                paint.color = Color.RED
                canvas.drawRect(0f, 0f, width / 2f, height.toFloat(), paint)
                paint.color = Color.BLUE
                canvas.drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), paint)
                source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            } finally {
                bitmap.recycle()
            }
            block(source, File(directory, "output"))
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun importPhoto(
        source: File,
        output: File,
    ): File {
        val resolver = context.contentResolver
        // Pending app-owned media is hidden from the user's gallery and removed in finally.
        val uri =
            checkNotNull(
                resolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "vision-fixture-${UUID.randomUUID()}.jpg")
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/OnDeviceVisionValidation")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    },
                ),
            )
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { destination -> source.inputStream().use { it.copyTo(destination) } }
            return importVisionImage(resolver, uri, output)
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
