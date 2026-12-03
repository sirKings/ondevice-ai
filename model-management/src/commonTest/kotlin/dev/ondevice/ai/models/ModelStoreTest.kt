@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.models

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import okio.Source
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ModelStoreTest {
    @Test
    fun installPublishesOnlyVerifiedFileAndRemovesResumeArtifacts() =
        runTest {
            var publications = 0
            withFixture(wrapFs = { fs ->
                object : ForwardingFileSystem(fs) {
                    override fun atomicMove(
                        source: Path,
                        target: Path,
                    ) {
                        if (source.name.endsWith(".part")) {
                            // Observe the publication boundary itself: delivery of progress is asynchronous.
                            assertFalse(fs.exists(target))
                            assertContentEquals(defaultBytes, fs.read(source) { readByteArray() })
                            publications++
                        }
                        super.atomicMove(source, target)
                    }
                }
            }) {
                val events = mutableListOf<ModelDownloadEvent>()
                store.download(manifest).collect { event ->
                    events += event
                }
                val model = assertIs<ModelDownloadEvent.Completed>(events.last()).model
                assertEquals(installed, model.path)
                assertContentEquals(bytes, fs.read(installed) { readByteArray() })
                assertFalse(fs.exists(partial))
                assertFalse(fs.exists(resume))
                assertEquals(1, requests)
                assertEquals(1, publications)
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun verifiedCacheAvoidsNetworkAndIsRecheckedOnFind() =
        runTest {
            withFixture {
                store.download(manifest).toList()
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().single())
                val found = assertIs<ModelResult.Success<VerifiedModel?>>(store.find(manifest)).value
                assertEquals(installed, assertNotNull(found).path)
                assertEquals(1, requests)
                assertFalse(found.toString().contains("https://"))
            }
        }

    @Test
    fun findOfMissingModelDoesNotDownload() =
        runTest {
            withFixture {
                assertNull(assertIs<ModelResult.Success<VerifiedModel?>>(store.find(manifest)).value)
                assertEquals(0, requests)
            }
        }

    @Test
    fun verifiedCacheHitAlsoCleansStaleResumeArtifacts() =
        runTest {
            withFixture {
                store.download(manifest).toList()
                seedPartial(bytes.copyOfRange(0, 2))
                fs.write(resumeTemp) { writeUtf8("stale temporary metadata") }
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().single())
                assertEquals(listOf(installed), fs.list(directory))
                assertEquals(1, requests)
            }
        }

    @Test
    fun hashMismatchNeverInstallsAndClearsPartials() =
        runTest {
            withFixture {
                val incorrect = modelManifest(digest = "f".repeat(64))
                val failed = assertIs<ModelDownloadEvent.Failed>(store.download(incorrect).toList().last())
                assertEquals(ModelFailureReason.INTEGRITY, failed.error.reason)
                assertTrue(fs.list(directory).isEmpty())
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun oversizedOrTruncatedBodiesNeverInstall() =
        runTest {
            for (extra in listOf(-1, 1)) {
                withFixture(handler = { respond(ByteReadChannel(ByteArray(4 + extra) { 1 })) }) {
                    val error = assertIs<ModelDownloadEvent.Failed>(store.download(manifest).toList().last()).error
                    assertEquals(ModelFailureReason.SIZE_MISMATCH, error.reason)
                    assertTrue(fs.list(directory).isEmpty())
                    fs.checkNoOpenFiles()
                }
            }
        }

    @Test
    fun malformedOrWrongContentLengthIsRejected() =
        runTest {
            for (length in listOf("invalid", "-1", "3", "5")) {
                withFixture(handler = {
                    respond(ByteReadChannel(defaultBytes), headers = headers(HttpHeaders.ContentLength to length))
                }) {
                    assertEquals(ModelFailureReason.SIZE_MISMATCH, failed().reason)
                    assertFalse(fs.exists(installed))
                }
            }
        }

    @Test
    fun compressedResponsesAreRejectedBeforeWriting() =
        runTest {
            withFixture(handler = {
                respond(ByteReadChannel(defaultBytes), headers = headers(HttpHeaders.ContentEncoding to "gzip"))
            }) {
                assertEquals(ModelFailureReason.INVALID_RESPONSE, failed().reason)
                assertTrue(fs.list(directory).isEmpty())
            }
        }

    @Test
    fun redirectResponsesAreNotFollowed() =
        runTest {
            withFixture(handler = {
                respond("private response", HttpStatusCode.Found, headers(HttpHeaders.Location to "https://other.example/secret"))
            }) {
                val failure = failed()
                assertEquals(ModelFailureReason.HTTP, failure.reason)
                assertEquals(302, failure.httpStatus)
                assertEquals(1, requests)
                assertFalse(failure.toString().contains("private response"))
                assertFalse(fs.exists(installed))
            }
        }

    @Test
    fun httpErrorsHaveSafeTypedCategories() =
        runTest {
            for ((code, reason) in mapOf(
                401 to ModelFailureReason.AUTHENTICATION,
                403 to ModelFailureReason.AUTHENTICATION,
                429 to ModelFailureReason.RATE_LIMITED,
                500 to ModelFailureReason.HTTP,
            )) {
                withFixture(handler = { respond("private server response", HttpStatusCode.fromValue(code)) }) {
                    val failure = failed()
                    assertEquals(reason, failure.reason)
                    assertEquals(code, failure.httpStatus)
                    assertFalse(failure.toString().contains("private server response"))
                }
            }
        }

    @Test
    fun transportIoErrorsAreNetworkFailures() =
        runTest {
            withFixture(handler = { throw IOException("signed-url-secret") }) {
                val failure = failed()
                assertEquals(ModelFailureReason.NETWORK, failure.reason)
                assertFalse(failure.toString().contains("signed-url-secret"))
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun unexpectedEngineDefectsPropagate() =
        runTest {
            val marker = Any()
            val defect = ApplicationDefect(marker)
            withFixture(handler = { throw defect }) {
                val thrown = assertFailsWith<ApplicationDefect> { store.download(manifest).toList() }
                assertSame(marker, thrown.marker)
            }
        }

    @Test
    fun filesystemWriteErrorsAreStorageFailuresNotNetworkFailures() =
        runTest {
            withFixture(wrapFs = { fs ->
                object : ForwardingFileSystem(fs) {
                    override fun sink(
                        file: Path,
                        mustCreate: Boolean,
                    ): Sink {
                        val delegate = super.sink(file, mustCreate)
                        if (!file.name.endsWith(".part")) return delegate
                        return object : Sink by delegate {
                            override fun write(
                                source: Buffer,
                                byteCount: Long,
                            ): Unit = throw IOException("private local path")
                        }
                    }
                }
            }) {
                assertEquals(ModelFailureReason.STORAGE, failed().reason)
                assertFalse(fs.exists(installed))
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun filesystemHashReadErrorsAreStorageFailures() =
        runTest {
            withFixture(wrapFs = { fs ->
                object : ForwardingFileSystem(fs) {
                    override fun source(file: Path): Source {
                        if (file.name.endsWith(".part")) throw IOException("private local path")
                        return super.source(file)
                    }
                }
            }) {
                assertEquals(ModelFailureReason.STORAGE, failed().reason)
                assertFalse(fs.exists(installed))
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun failedAtomicPublicationCanBeRetriedWithoutRedownloading() =
        runTest {
            var failPublication = true
            withFixture(wrapFs = { fs ->
                object : ForwardingFileSystem(fs) {
                    override fun atomicMove(
                        source: Path,
                        target: Path,
                    ) {
                        if (source.name.endsWith(".part") && failPublication) throw IOException("disk busy")
                        super.atomicMove(source, target)
                    }
                }
            }) {
                assertEquals(ModelFailureReason.STORAGE, failed().reason)
                assertFalse(fs.exists(installed))
                assertEquals(manifest.sizeBytes, fs.metadata(partial).size)
                failPublication = false
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().last())
                assertEquals(1, requests)
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun suppliedSpaceEstimateCanRejectBeforeNetwork() =
        runTest {
            withFixture(availableBytes = { 3 }) {
                assertEquals(ModelFailureReason.STORAGE, failed().reason)
                assertEquals(0, requests)
            }
        }

    @Test
    fun cancelledTransferResumesWithStrongValidatorAndExactRange() =
        runTest {
            val body = ByteArray(300_000) { (it % 127).toByte() }
            val initialBody = ByteChannel(autoFlush = true)
            val initialWriter =
                backgroundScope.launch {
                    // Leave the response open after one durable progress interval. The downloader
                    // cannot finish before the collector cancels, regardless of event scheduling.
                    initialBody.writeFully(body.copyOfRange(0, 262_144))
                }
            val ranges = mutableListOf<String?>()
            withFixture(bytes = body, handler = { request ->
                val range = request.headers[HttpHeaders.Range]
                ranges += range
                if (range == null) {
                    respond(initialBody, headers = fullHeaders(body.size.toLong()))
                } else {
                    val offset = range.removePrefix("bytes=").removeSuffix("-").toInt()
                    assertEquals("\"v1\"", request.headers[HttpHeaders.IfRange])
                    respond(
                        ByteReadChannel(body.copyOfRange(offset, body.size)),
                        HttpStatusCode.PartialContent,
                        headers(
                            HttpHeaders.ETag to "\"v1\"",
                            HttpHeaders.ContentLength to (body.size - offset).toString(),
                            HttpHeaders.ContentRange to "bytes $offset-${body.lastIndex}/${body.size}",
                        ),
                    )
                }
            }) {
                store.download(manifest).takeWhile { it !is ModelDownloadEvent.Progress || it.downloadedBytes == 0L }.toList()
                val offset = assertNotNull(fs.metadataOrNull(partial)?.size)
                assertTrue(offset > 0 && offset < manifest.sizeBytes)
                initialWriter.join()
                fs.checkNoOpenFiles()
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().last())
                assertEquals(listOf(null, "bytes=$offset-"), ranges)
                assertContentEquals(body, fs.read(installed) { readByteArray() })
            }
        }

    @Test
    fun fullPartFromInterruptedPublicationIsVerifiedBeforePromotion() =
        runTest {
            withFixture(handler = { error("No network request expected") }) {
                seedPartial(bytes)
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().single())
                assertEquals(0, requests)
                assertTrue(fs.exists(installed))
            }
        }

    @Test
    fun corruptFullPartIsRemovedInsteadOfPromoted() =
        runTest {
            withFixture(handler = { error("No network request expected") }) {
                seedPartial(ByteArray(bytes.size) { 9 })
                assertEquals(ModelFailureReason.INTEGRITY, failed().reason)
                assertFalse(fs.exists(installed))
                assertFalse(fs.exists(partial))
            }
        }

    @Test
    fun fullResponseToRangeRequestRestartsWithoutAppending() =
        runTest {
            var requestedRange: String? = null
            withFixture(handler = { request ->
                requestedRange = request.headers[HttpHeaders.Range]
                respond(ByteReadChannel(defaultBytes), headers = fullHeaders(defaultBytes.size.toLong()))
            }) {
                seedPartial(bytes.copyOfRange(0, 2))
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().last())
                assertEquals("bytes=2-", requestedRange)
                assertContentEquals(bytes, fs.read(installed) { readByteArray() })
            }
        }

    @Test
    fun changedPartialResponseValidatorIsRejectedAndCleared() =
        runTest {
            withFixture(handler = {
                respond(
                    ByteReadChannel(defaultBytes.copyOfRange(2, 4)),
                    HttpStatusCode.PartialContent,
                    headers(HttpHeaders.ETag to "\"v2\"", HttpHeaders.ContentRange to "bytes 2-3/4", HttpHeaders.ContentLength to "2"),
                )
            }) {
                seedPartial(bytes.copyOfRange(0, 2))
                assertEquals(ModelFailureReason.INVALID_RESPONSE, failed().reason)
                assertTrue(fs.list(directory).isEmpty())
            }
        }

    @Test
    fun unsolicitedOrMalformedRangesCannotBeInstalled() =
        runTest {
            for (range in listOf("bytes 0-3/4", "bytes 1-3/4", "bytes 2-2/4", "bytes 2-3/5", "invalid")) {
                withFixture(handler = {
                    respond(
                        ByteReadChannel(defaultBytes),
                        HttpStatusCode.PartialContent,
                        headers(HttpHeaders.ETag to "\"v1\"", HttpHeaders.ContentRange to range),
                    )
                }) {
                    if (range != "bytes 0-3/4") seedPartial(bytes.copyOfRange(0, 2))
                    assertEquals(ModelFailureReason.INVALID_RESPONSE, failed().reason)
                    assertFalse(fs.exists(installed))
                    assertFalse(fs.exists(partial))
                }
            }
        }

    @Test
    fun unsatisfiableRangeClearsStaleResumeState() =
        runTest {
            withFixture(handler = { respond("", HttpStatusCode.RequestedRangeNotSatisfiable) }) {
                seedPartial(bytes.copyOfRange(0, 2))
                assertEquals(416, failed().httpStatus)
                assertFalse(fs.exists(partial))
                assertFalse(fs.exists(resume))
            }
        }

    @Test
    fun weakMalformedOrUnboundResumeMetadataRestartsFromZero() =
        runTest {
            for (tag in listOf("W/\"v1\"", "\"bad tag\"", "\"bad\"quote\"", "\"bad\nquote\"")) {
                var range: String? = null
                withFixture(handler = { request ->
                    range = request.headers[HttpHeaders.Range]
                    respond(ByteReadChannel(defaultBytes), headers = fullHeaders(defaultBytes.size.toLong()))
                }) {
                    seedPartial(bytes.copyOfRange(0, 2), etag = tag)
                    assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().last())
                    assertNull(range)
                }
            }
            withFixture {
                seedPartial(bytes.copyOfRange(0, 2), sourceHash = "f".repeat(64))
                assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().last())
            }
        }

    @Test
    fun oversizedAndMalformedResumeFilesAreDiscarded() =
        runTest {
            for (metadata in listOf("{invalid", "x".repeat(4_097), "[]", "{\"etag\":{}}")) {
                withFixture {
                    seedPartial(bytes.copyOfRange(0, 2))
                    fs.write(resume) { writeUtf8(metadata) }
                    assertIs<ModelDownloadEvent.Completed>(store.download(manifest).toList().last())
                }
            }
        }

    @Test
    fun tamperedCachedFileIsNeverReturnedAsVerified() =
        runTest {
            withFixture {
                store.download(manifest).toList()
                fs.write(installed) { write(ByteArray(bytes.size) { 8 }) }
                assertEquals(ModelFailureReason.INTEGRITY, assertIs<ModelResult.Failure>(store.find(manifest)).error.reason)
                assertEquals(ModelFailureReason.INTEGRITY, failed().reason)
                assertEquals(1, requests)
            }
        }

    @Test
    fun symlinkArtifactsAreRejectedWithoutFollowingTargets() =
        runTest {
            withFixture {
                fs.allowSymlinks = true
                val outside = "/outside".toPath()
                fs.write(outside) { write(bytes) }
                fs.createDirectories(directory)
                fs.createSymlink(partial, outside)
                assertEquals(ModelFailureReason.INVALID_RESPONSE, failed().reason)
                assertContentEquals(bytes, fs.read(outside) { readByteArray() })
                assertEquals(0, requests)
            }
        }

    @Test
    fun removeDeletesOnlyTheSelectedManifestAndItsPartials() =
        runTest {
            withFixture {
                store.download(manifest).toList()
                fs.write(partial) { writeUtf8("partial") }
                fs.write(resume) { writeUtf8("resume") }
                fs.write(resumeTemp) { writeUtf8("resume temporary") }
                val unrelated = directory / "unrelated.model"
                fs.write(unrelated) { writeUtf8("keep") }
                assertIs<ModelResult.Success<Unit>>(store.remove(manifest))
                assertEquals(listOf(unrelated), fs.list(directory))
            }
        }

    @Test
    fun downstreamIoExceptionsAreNotConvertedIntoDownloadFailures() =
        runTest {
            val marker = Any()
            val consumer = ApplicationIoFailure(marker)
            withFixture {
                val thrown =
                    assertFailsWith<ApplicationIoFailure> {
                        store.download(manifest).collect { throw consumer }
                    }
                assertSame(marker, thrown.marker)
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun explicitCancellationCleansUpAndNeverEmitsSuccess() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            withFixture(handler = {
                entered.complete(Unit)
                awaitCancellation()
            }) {
                val events = mutableListOf<ModelDownloadEvent>()
                val job = launch { store.download(manifest).collect { events += it } }
                entered.await()
                job.cancel()
                job.join()
                assertTrue(job.isCancelled)
                assertTrue(events.none { it is ModelDownloadEvent.Completed || it is ModelDownloadEvent.Failed })
                fs.checkNoOpenFiles()
            }
        }

    @Test
    fun operationsSerializeAndCacheTheFirstInstallation() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            withFixture(handler = {
                entered.complete(Unit)
                release.await()
                respond(ByteReadChannel(defaultBytes), headers = fullHeaders(defaultBytes.size.toLong()))
            }) {
                val first = async { store.download(manifest).toList() }
                entered.await()
                val second = async { store.download(manifest).toList() }
                runCurrent()
                assertEquals(1, requests)
                assertFalse(second.isCompleted)
                release.complete(Unit)
                assertIs<ModelDownloadEvent.Completed>(first.await().last())
                assertIs<ModelDownloadEvent.Completed>(second.await().last())
                assertEquals(1, requests)
            }
        }

    @Test
    fun closingDerivedClientDoesNotCloseBorrowedClient() =
        runTest {
            withFixture {
                store.close()
                assertEquals(HttpStatusCode.OK, client.get("https://models.example/health").status)
            }
        }

    private suspend fun Fixture.failed(): ModelFailure = assertIs<ModelDownloadEvent.Failed>(store.download(manifest).toList().last()).error
}

private val defaultBytes = byteArrayOf(1, 2, 3, 4)
private val directory = "/models".toPath()

private class ApplicationDefect(
    val marker: Any,
) : IllegalStateException("synthetic programmer error")

private class ApplicationIoFailure(
    val marker: Any,
) : IOException("application collector failure")

private suspend fun TestScope.withFixture(
    bytes: ByteArray = defaultBytes,
    handler: MockRequestHandler? = null,
    wrapFs: (FileSystem) -> FileSystem = { it },
    availableBytes: (Path) -> Long? = { null },
    block: suspend Fixture.() -> Unit,
) {
    val fixture = Fixture(this, bytes, handler, wrapFs, availableBytes)
    try {
        fixture.block()
    } finally {
        fixture.store.close()
        fixture.client.close()
        fixture.fs.checkNoOpenFiles()
        fixture.fs.close()
    }
}

private class Fixture(
    scope: TestScope,
    val bytes: ByteArray,
    handler: MockRequestHandler?,
    wrapFs: (FileSystem) -> FileSystem,
    availableBytes: (Path) -> Long?,
) {
    val manifest = modelManifest(size = bytes.size.toLong(), digest = bytes.toByteString().sha256().hex())
    val fs = FakeFileSystem()
    var requests = 0
    val client =
        HttpClient(
            MockEngine { request ->
                requests++
                if (handler != null) handler(request) else respond(ByteReadChannel(bytes), headers = fullHeaders(bytes.size.toLong()))
            },
        )
    val store = ModelStore(directory, client, wrapFs(fs), StandardTestDispatcher(scope.testScheduler), availableBytes)
    val installed: Path = directory / manifest.fileName
    val partial: Path = directory / "${manifest.fileName}.part"
    val resume: Path = directory / "${manifest.fileName}.resume"
    val resumeTemp: Path = directory / "${manifest.fileName}.resume.tmp"

    fun seedPartial(
        content: ByteArray,
        etag: String = "\"v1\"",
        sourceHash: String =
            manifest.sourceUrl
                .encodeUtf8()
                .sha256()
                .hex(),
    ) {
        fs.createDirectories(directory)
        fs.write(partial) { write(content) }
        fs.write(resume) {
            writeUtf8(
                buildJsonObject {
                    put("etag", etag)
                    put("source", sourceHash)
                    put("sha256", manifest.sha256)
                }.toString(),
            )
        }
    }
}

private fun fullHeaders(size: Long): Headers = headers(HttpHeaders.ContentLength to size.toString(), HttpHeaders.ETag to "\"v1\"")

private fun headers(vararg pairs: Pair<String, String>): Headers =
    HeadersBuilder()
        .apply {
            pairs.forEach { (name, value) -> append(name, value) }
        }.build()
