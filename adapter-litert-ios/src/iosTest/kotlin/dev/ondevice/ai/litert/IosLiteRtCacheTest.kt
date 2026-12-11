@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.litert

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.InferenceFailure
import dev.ondevice.ai.core.InferenceResult
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusInvalidArgument
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusOk
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_create
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_set_cache_dir
import dev.ondevice.ai.resources.LocalInferenceResources
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDomainMask
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class IosLiteRtCacheTest {
    @Test
    fun cacheIsWritableStableAndDistinctForSameBasenameWithoutOpeningEitherModel() {
        val unique = NSUUID().UUIDString
        val firstModel = "/ondevice-ai-cache-test-$unique/first/model.litertlm"
        val secondModel = "/ondevice-ai-cache-test-$unique/second/model.litertlm"
        val first = iosLiteRtCacheDirectory(firstModel).toPath()
        val second = iosLiteRtCacheDirectory(secondModel).toPath()
        try {
            val base = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).first() as String
            assertTrue(first.toString().startsWith("$base/OnDeviceAI/LiteRT/"))
            assertEquals(64, first.name.length)
            assertTrue(first != second)
            assertEquals(first.toString(), iosLiteRtCacheDirectory("/ondevice-ai-cache-test-$unique/first/./model.litertlm"))
            assertFalse(FileSystem.SYSTEM.exists(firstModel.toPath().parent!!))
            FileSystem.SYSTEM
                .sink(first / "owned-probe")
                .buffer()
                .use { it.writeUtf8("cache writable") }
            assertTrue(FileSystem.SYSTEM.exists(first / "owned-probe"))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(first)
            FileSystem.SYSTEM.deleteRecursively(second)
        }
    }

    @Test
    fun actualPinnedCapiAcceptsOwnedCacheDirectoryWithoutLoadingAModel() =
        memScoped {
            val modelPath = "/ondevice-ai-cache-test-${NSUUID().UUIDString}/model.litertlm"
            val directory = iosLiteRtCacheDirectory(modelPath)
            val output = alloc<COpaquePointerVar>()
            output.value = null
            assertEquals(
                kLiteRtLmStatusOk,
                litert_lm_engine_settings_create(modelPath.cstr.ptr, "cpu".cstr.ptr, null, null, output.ptr.reinterpret()),
            )
            val settings = checkNotNull(output.value)
            try {
                assertEquals(kLiteRtLmStatusOk, iosLiteRtSetCacheDirectory(settings, directory))
                assertEquals(kLiteRtLmStatusInvalidArgument, litert_lm_engine_settings_set_cache_dir(settings.reinterpret(), null))
            } finally {
                litert_lm_engine_settings_delete(settings.reinterpret())
                FileSystem.SYSTEM.deleteRecursively(directory.toPath())
            }
        }

    @Test
    fun failedNativeCacheSetterReleasesReservationAndDoesNotExposeDirectory() =
        runBlocking {
            var directory: String? = null
            val runtime =
                CapiIosLiteRtRuntime(
                    cacheDirectory = { "/private-cache/never-report-this-path" },
                    setCacheDirectory = { _, selected ->
                        directory = selected
                        kLiteRtLmStatusInvalidArgument
                    },
                )
            val resources = LocalInferenceResources(1_024)
            val provider =
                LiteRtProvider(
                    IosLiteRtBackend(runtime, Dispatchers.Default),
                    LiteRtModel("/not-loaded-model.litertlm", 128, 16, 1_024),
                    resources,
                )
            val result = withTimeout(5_000) { provider.load() }
            val failure = assertIs<InferenceResult.Failure>(result)
            assertEquals(FailureReason.INVALID_REQUEST, assertIs<InferenceFailure.Provider>(failure.error).failure.reason)
            assertEquals("/private-cache/never-report-this-path", directory)
            assertFalse(result.toString().contains("never-report-this-path"))
            assertEquals(LiteRtModelState.UNLOADED, provider.state.value)
            assertEquals(0L, resources.reservedBytes.value)
            assertIs<InferenceResult.Success<Unit>>(provider.unload())
            Unit
        }
}
