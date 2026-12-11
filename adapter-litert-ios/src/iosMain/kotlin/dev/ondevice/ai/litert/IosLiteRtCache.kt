@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.litert

import dev.ondevice.ai.core.FailureReason
import okio.ByteString.Companion.encodeUtf8
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask

/** Native weights caches are discardable app data, independent of the installed model's parent directory. */
internal fun iosLiteRtCacheDirectory(modelPath: String): String {
    if (iosLiteRtUtf8(modelPath, FailureReason.INVALID_REQUEST).isEmpty() || '\u0000' in modelPath) {
        iosLiteRtFail(FailureReason.INVALID_REQUEST)
    }
    val fullModelPath =
        NSURL.fileURLWithPath(modelPath).URLByStandardizingPath?.path
            ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
    val base =
        NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).firstOrNull() as? String
            ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
    val directory = "$base/OnDeviceAI/LiteRT/${fullModelPath.encodeUtf8().sha256().hex()}"
    val files = NSFileManager.defaultManager
    if (!files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null) ||
        !files.isWritableFileAtPath(directory)
    ) {
        iosLiteRtFail(FailureReason.UNAVAILABLE)
    }
    return directory
}
