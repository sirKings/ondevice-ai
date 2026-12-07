@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.models

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.SYSTEM
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class ModelStoreDefaultFileSystemTest {
    @Test
    fun defaultFilesystemInstallsVerifiesAndRemovesScopedRealFilesWithoutNetwork() =
        runTest {
            val bytes = byteArrayOf(3, 1, 4, 1)
            val filesystem = FileSystem.SYSTEM
            val temporary = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "ondevice-model-store-${Random.nextLong().toULong().toString(16)}"
            filesystem.createDirectory(temporary, mustCreate = true)
            val directory = filesystem.canonicalize(temporary)
            var requests = 0
            val client =
                HttpClient(
                    MockEngine {
                        requests++
                        respond(
                            ByteReadChannel(bytes),
                            headers =
                                HeadersBuilder()
                                    .apply {
                                        append(HttpHeaders.ContentLength, bytes.size.toString())
                                        append(HttpHeaders.ETag, "\"fixture-v1\"")
                                    }.build(),
                        )
                    },
                )
            // Intentionally omit fileSystem: exercise the public default on each platform.
            val store = ModelStore(directory, client, ioDispatcher = StandardTestDispatcher(testScheduler))
            val manifest =
                ModelManifest(
                    id = "default-filesystem-fixture",
                    revision = "v1",
                    sourceUrl = "https://example.invalid/fixture.model",
                    sizeBytes = bytes.size.toLong(),
                    sha256 = bytes.toByteString().sha256().hex(),
                    license = "Apache-2.0",
                )
            try {
                val installed = assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().last()).model
                assertContentEquals(bytes, filesystem.read(installed.path) { readByteArray() })
                assertEquals(listOf(installed.path), filesystem.list(directory))
                val found = assertIs<ModelResult.Success<VerifiedModel?>>(store.find(manifest)).value
                assertEquals(installed.path, assertNotNull(found).path)
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().single())
                assertEquals(1, requests, "Verified installed files must avoid another HTTP request.")

                filesystem.write(installed.path) { write(byteArrayOf(2, 7, 1, 8)) }
                assertEquals(ModelFailureReason.INTEGRITY, assertIs<ModelResult.Failure>(store.find(manifest)).error.reason)
                assertIs<ModelResult.Success<Unit>>(store.remove(manifest))
                assertFalse(filesystem.exists(installed.path))
                assertEquals(emptyList(), filesystem.list(directory))
            } finally {
                store.close()
                client.close()
                filesystem.deleteRecursively(directory, mustExist = false)
            }
        }
}
