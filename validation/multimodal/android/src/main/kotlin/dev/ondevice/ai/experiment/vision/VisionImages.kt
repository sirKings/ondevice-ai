package dev.ondevice.ai.experiment.vision

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import kotlin.math.max

/** Copies a selected local image into bounded, app-owned visual context without EXIF metadata. */
internal suspend fun importVisionImage(
    resolver: ContentResolver,
    uri: Uri,
    directory: File,
): File {
    require(uri.scheme == "content") { "Choose a photo with the image picker." }
    directory.mkdirs()
    val source = File.createTempFile("source-", ".image", directory)
    var destination: File? = null
    try {
        resolver.openInputStream(uri)?.use { input ->
            source.outputStream().use { output ->
                val buffer = ByteArray(65_536)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    copied += count
                    require(copied <= 20L * 1_024 * 1_024) { "Choose a photo smaller than 20 MiB." }
                    output.write(buffer, 0, count)
                }
            }
        } ?: error("The photo could not be opened.")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, bounds)
        require(bounds.outMimeType in setOf("image/jpeg", "image/png", "image/webp")) { "Choose a JPEG, PNG or WebP photo." }
        require(bounds.outWidth in 1..16_384 && bounds.outHeight in 1..16_384) { "The image dimensions are unsupported." }
        val options = BitmapFactory.Options().apply { inSampleSize = visionImageSampleSize(bounds.outWidth, bounds.outHeight) }
        val decoded = BitmapFactory.decodeFile(source.path, options) ?: error("The photo could not be decoded.")
        val orientation =
            try {
                ExifInterface(source.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (_: IOException) {
                ExifInterface.ORIENTATION_NORMAL
            }
        val matrix =
            Matrix().apply {
                when (orientation) {
                    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                    ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                    ExifInterface.ORIENTATION_TRANSPOSE -> {
                        setRotate(90f)
                        postScale(-1f, 1f)
                    }
                    ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                    ExifInterface.ORIENTATION_TRANSVERSE -> {
                        setRotate(-90f)
                        postScale(-1f, 1f)
                    }
                    ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
                }
            }
        val bitmap =
            try {
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            } catch (failure: Throwable) {
                decoded.recycle()
                throw failure
            }
        // createBitmap may return the original when no transformation was needed.
        if (bitmap !== decoded) decoded.recycle()
        try {
            currentCoroutineContext().ensureActive()
            destination = File.createTempFile("photo-", ".jpg", directory)
            destination.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) { "The photo could not be prepared." }
            }
        } finally {
            bitmap.recycle()
        }
        require(destination.length() in 1..4_194_304) { "The prepared photo is too large." }
        return destination
    } catch (failure: Throwable) {
        destination?.delete()
        throw failure
    } finally {
        source.delete()
    }
}

/** Uses a power-of-two sample to keep even large source photos within the decoded pixel budget. */
internal fun visionImageSampleSize(
    width: Int,
    height: Int,
): Int {
    require(width in 1..16_384 && height in 1..16_384)
    var sample = 1
    while ((max(width, height) + sample - 1) / sample > 1_024) sample *= 2
    return sample
}
