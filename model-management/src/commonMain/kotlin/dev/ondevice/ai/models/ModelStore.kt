package dev.ondevice.ai.models

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.HashingSource
import okio.IOException
import okio.Path
import okio.SYSTEM
import okio.Sink
import okio.Source
import okio.Timeout
import okio.buffer
import okio.use

/**
 * Integrity-checked, resumable storage for app-managed models.
 *
 * The application supplies trusted manifests and owns [httpClient]. This store derives
 * a client with redirects disabled, never follows server-selected installation paths,
 * and closes response resources when a download completes, fails, or is cancelled.
 * Call [close] when the store is no longer needed; the supplied client stays open.
 *
 * Use one store owner per app-private directory. Operations are serialized within this
 * instance; cross-process locking is not provided. File work executes on [ioDispatcher].
 * [availableBytes] can supply a platform free-space estimate for the private directory;
 * null means unknown. Write failures are still reported as storage failures.
 * OS-managed models are outside this store. Downloading assets is an explicit network
 * operation, independent of inference routing permissions.
 */
public class ModelStore(
    private val directory: Path,
    httpClient: HttpClient,
    fileSystem: FileSystem = FileSystem.SYSTEM,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val availableBytes: (Path) -> Long? = { null },
) {
    private val fileSystem: FileSystem = StorageFileSystem(fileSystem)
    private val client: HttpClient =
        httpClient.config {
            followRedirects = false
            expectSuccess = false
        }
    private val mutex: Mutex = Mutex()

    /** Downloads or resumes a model, verifies it, then atomically publishes the file. */
    public fun download(manifest: ModelManifest): Flow<ModelDownloadEvent> =
        channelFlow {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val paths = paths(manifest)
                if (fileSystem.metadataOrNull(paths.installed) != null) {
                    verify(manifest, paths.installed)
                    clearPartial(paths)
                    send(ModelDownloadEvent.Completed(VerifiedModel(manifest, paths.installed)))
                    return@withLock
                }
                transfer(manifest, paths)
            }
        }.buffer(0).flowOn(ioDispatcher).catch { failure ->
            currentCoroutineContext().ensureActive()
            when (failure) {
                is CancellationException -> throw failure
                is TransferException -> emit(ModelDownloadEvent.Failed(failure.error))
                is IOException -> emit(ModelDownloadEvent.Failed(ModelFailure(ModelFailureReason.STORAGE)))
                else -> throw failure
            }
        }

    /** Finds an installed model and rechecks its digest before returning a usable path. */
    public suspend fun find(manifest: ModelManifest): ModelResult<VerifiedModel?> =
        operation {
            val paths = paths(manifest)
            if (fileSystem.metadataOrNull(paths.installed) == null) {
                null
            } else {
                verify(manifest, paths.installed)
                VerifiedModel(manifest, paths.installed)
            }
        }

    /** Removes the installed file and every partial/resume artifact for this manifest. */
    public suspend fun remove(manifest: ModelManifest): ModelResult<Unit> =
        operation {
            val paths = paths(manifest)
            listOf(paths.installed, paths.partial, paths.resume, paths.resumeTemp).forEach { fileSystem.delete(it, false) }
        }

    /** Closes the derived HTTP client; it never closes the caller's client. */
    public fun close() {
        client.close()
    }

    private suspend fun <T> operation(block: suspend () -> T): ModelResult<T> =
        withContext(ioDispatcher) {
            mutex.withLock {
                try {
                    currentCoroutineContext().ensureActive()
                    val result = block()
                    currentCoroutineContext().ensureActive()
                    ModelResult.Success(result)
                } catch (failure: TransferException) {
                    currentCoroutineContext().ensureActive()
                    ModelResult.Failure(failure.error)
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    ModelResult.Failure(ModelFailure(ModelFailureReason.STORAGE))
                }
            }
        }

    private fun paths(manifest: ModelManifest): Paths {
        fileSystem.createDirectories(directory)
        val root = fileSystem.canonicalize(directory)
        val installed = root / manifest.fileName
        return Paths(
            installed,
            root / "${manifest.fileName}.part",
            root / "${manifest.fileName}.resume",
            root / "${manifest.fileName}.resume.tmp",
        )
    }

    private suspend fun ProducerScope<ModelDownloadEvent>.transfer(
        manifest: ModelManifest,
        paths: Paths,
    ) {
        checkRegularOrAbsent(paths.partial)
        checkRegularOrAbsent(paths.resume)
        checkRegularOrAbsent(paths.resumeTemp)
        val resume = readResume(manifest, paths)
        var offset = if (resume == null) 0L else fileSystem.metadata(paths.partial).size ?: 0L
        if (offset == manifest.sizeBytes) {
            val installed = install(manifest, paths)
            send(ModelDownloadEvent.Completed(installed))
            return
        }
        if (offset <= 0 || offset > manifest.sizeBytes) {
            offset = 0
        }
        if (offset == 0L) clearPartial(paths)
        val space = availableBytes(paths.installed.parent ?: directory)
        if (space != null && space < manifest.sizeBytes - offset) fail(ModelFailureReason.STORAGE)

        try {
            client
                .prepareGet(manifest.url) {
                    header(HttpHeaders.AcceptEncoding, "identity")
                    if (offset > 0 && resume != null) {
                        header(HttpHeaders.Range, "bytes=$offset-")
                        header(HttpHeaders.IfRange, resume)
                    }
                }.execute { response ->
                    withContext(ioDispatcher) {
                        currentCoroutineContext().ensureActive()
                        val code = response.status.value
                        if (code != 200 && code != 206) {
                            if (code == 416) clearPartial(paths)
                            fail(
                                when (code) {
                                    401, 403 -> ModelFailureReason.AUTHENTICATION
                                    429 -> ModelFailureReason.RATE_LIMITED
                                    else -> ModelFailureReason.HTTP
                                },
                                code,
                            )
                        }
                        if (response.headers[HttpHeaders.ContentEncoding]?.let { it != "identity" } == true) {
                            fail(ModelFailureReason.INVALID_RESPONSE)
                        }
                        var start = offset
                        if (code == 200) {
                            start = 0
                            clearPartial(paths)
                        } else {
                            val match = CONTENT_RANGE.matchEntire(response.headers[HttpHeaders.ContentRange].orEmpty())
                            val values = match?.groupValues?.drop(1)?.map { it.toLongOrNull() }
                            if (offset == 0L || values != listOf(offset, manifest.sizeBytes - 1, manifest.sizeBytes)) {
                                clearPartial(paths)
                                fail(ModelFailureReason.INVALID_RESPONSE)
                            }
                            if (response.headers[HttpHeaders.ETag] != resume) {
                                clearPartial(paths)
                                fail(ModelFailureReason.INVALID_RESPONSE)
                            }
                        }
                        val length = response.headers[HttpHeaders.ContentLength]
                        if (length != null && length.toLongOrNull() != manifest.sizeBytes - start) {
                            clearPartial(paths)
                            fail(ModelFailureReason.SIZE_MISMATCH)
                        }
                        val etag = response.headers[HttpHeaders.ETag]?.takeIf(::isStrongEtag)
                        if (etag != null) writeResume(manifest, paths, etag)
                        val channel = response.bodyAsChannel()
                        var downloaded = start
                        var lastProgress = start
                        send(ModelDownloadEvent.Progress(downloaded, manifest.sizeBytes))
                        val sink =
                            if (start >
                                0
                            ) {
                                fileSystem.appendingSink(paths.partial).buffer()
                            } else {
                                fileSystem.sink(paths.partial).buffer()
                            }
                        sink.use {
                            val buffer = ByteArray(8_192)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = channel.readAvailable(buffer, 0, buffer.size)
                                if (read == -1) break
                                if (read == 0) continue
                                if (read.toLong() > manifest.sizeBytes - downloaded) {
                                    fail(ModelFailureReason.SIZE_MISMATCH)
                                }
                                it.write(buffer, 0, read)
                                downloaded += read
                                if (downloaded - lastProgress >= PROGRESS_INTERVAL) {
                                    it.flush()
                                    send(ModelDownloadEvent.Progress(downloaded, manifest.sizeBytes))
                                    lastProgress = downloaded
                                }
                            }
                        }
                        if (downloaded != manifest.sizeBytes) fail(ModelFailureReason.SIZE_MISMATCH)
                        val installed = install(manifest, paths)
                        send(ModelDownloadEvent.Progress(downloaded, manifest.sizeBytes))
                        send(ModelDownloadEvent.Completed(installed))
                    }
                }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TransferException) {
            if (failure.error.reason in
                setOf(ModelFailureReason.INTEGRITY, ModelFailureReason.SIZE_MISMATCH, ModelFailureReason.INVALID_RESPONSE)
            ) {
                clearPartial(paths)
            }
            throw failure
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            fail(ModelFailureReason.NETWORK)
        }
    }

    private suspend fun install(
        manifest: ModelManifest,
        paths: Paths,
    ): VerifiedModel {
        try {
            verify(manifest, paths.partial)
        } catch (failure: TransferException) {
            if (failure.error.reason in
                setOf(ModelFailureReason.INTEGRITY, ModelFailureReason.SIZE_MISMATCH, ModelFailureReason.INVALID_RESPONSE)
            ) {
                clearPartial(paths)
            }
            throw failure
        }
        currentCoroutineContext().ensureActive()
        fileSystem.atomicMove(paths.partial, paths.installed)
        fileSystem.delete(paths.resume, false)
        fileSystem.delete(paths.resumeTemp, false)
        return VerifiedModel(manifest, paths.installed)
    }

    private suspend fun verify(
        manifest: ModelManifest,
        path: Path,
    ) {
        checkRegularOrAbsent(path)
        if (fileSystem.metadata(path).size != manifest.sizeBytes) fail(ModelFailureReason.SIZE_MISMATCH)
        val digest = HashingSource.sha256(fileSystem.source(path))
        digest.buffer().use { source ->
            val buffer = Buffer()
            while (source.read(buffer, 8_192) != -1L) {
                currentCoroutineContext().ensureActive()
                buffer.clear()
            }
        }
        if (digest.hash.hex() != manifest.sha256) fail(ModelFailureReason.INTEGRITY)
    }

    private fun checkRegularOrAbsent(path: Path) {
        fileSystem.metadataOrNull(path)?.let {
            if (!it.isRegularFile || it.symlinkTarget != null) fail(ModelFailureReason.INVALID_RESPONSE)
        }
    }

    private fun readResume(
        manifest: ModelManifest,
        paths: Paths,
    ): String? {
        if (fileSystem.metadataOrNull(paths.partial) == null || fileSystem.metadataOrNull(paths.resume) == null) return null
        val size = fileSystem.metadata(paths.resume).size ?: return null
        if (size !in 1L..4_096L) return null
        return try {
            val metadata =
                fileSystem.read(paths.resume) {
                    val content = readUtf8(size)
                    if (exhausted()) content else null
                } ?: return null
            val json = Json.parseToJsonElement(metadata).jsonObject
            val etag = json["etag"]?.jsonPrimitive?.content
            val source =
                manifest.sourceUrl
                    .encodeUtf8()
                    .sha256()
                    .hex()
            etag?.takeIf { isStrongEtag(it) && json["source"] == JsonPrimitive(source) && json["sha256"] == JsonPrimitive(manifest.sha256) }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun writeResume(
        manifest: ModelManifest,
        paths: Paths,
        etag: String,
    ) {
        fileSystem.write(paths.resumeTemp) {
            writeUtf8(
                buildJsonObject {
                    put(
                        "source",
                        manifest.sourceUrl
                            .encodeUtf8()
                            .sha256()
                            .hex(),
                    )
                    put("sha256", manifest.sha256)
                    put("etag", etag)
                }.toString(),
            )
        }
        fileSystem.atomicMove(paths.resumeTemp, paths.resume)
    }

    private fun clearPartial(paths: Paths) {
        listOf(paths.partial, paths.resume, paths.resumeTemp).forEach { fileSystem.delete(it, false) }
    }
}

private data class Paths(
    val installed: Path,
    val partial: Path,
    val resume: Path,
    val resumeTemp: Path,
)

private class TransferException(
    val error: ModelFailure,
) : Exception(error.reason.name)

private fun fail(
    reason: ModelFailureReason,
    status: Int? = null,
): Nothing = throw TransferException(ModelFailure(reason, status))

private fun isStrongEtag(value: String): Boolean =
    value.length in 2..1_024 &&
        value.first() == '"' &&
        value.last() == '"' &&
        value.substring(1, value.lastIndex).all { it.code == 0x21 || it.code in 0x23..0x7e || it.code in 0x80..0xff }

private val CONTENT_RANGE = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
private const val PROGRESS_INTERVAL: Long = 262_144

/** Tag file-system failures before the encompassing HTTP exchange can classify them. */
private class StorageFileSystem(
    delegate: FileSystem,
) : ForwardingFileSystem(delegate) {
    override fun metadataOrNull(path: Path) = storage { super.metadataOrNull(path) }

    override fun canonicalize(path: Path): Path = storage { super.canonicalize(path) }

    override fun createDirectory(
        dir: Path,
        mustCreate: Boolean,
    ) = storage { super.createDirectory(dir, mustCreate) }

    override fun atomicMove(
        source: Path,
        target: Path,
    ) = storage { super.atomicMove(source, target) }

    override fun delete(
        path: Path,
        mustExist: Boolean,
    ) = storage { super.delete(path, mustExist) }

    override fun source(file: Path): Source = StorageSource(storage { super.source(file) })

    override fun sink(
        file: Path,
        mustCreate: Boolean,
    ): Sink = StorageSink(storage { super.sink(file, mustCreate) })

    override fun appendingSink(
        file: Path,
        mustExist: Boolean,
    ): Sink = StorageSink(storage { super.appendingSink(file, mustExist) })
}

private class StorageSource(
    private val source: Source,
) : Source {
    override fun read(
        sink: Buffer,
        byteCount: Long,
    ): Long = storage { source.read(sink, byteCount) }

    override fun close() = storage { source.close() }

    override fun timeout(): Timeout = source.timeout()
}

private class StorageSink(
    private val sink: Sink,
) : Sink {
    override fun write(
        source: Buffer,
        byteCount: Long,
    ) = storage { sink.write(source, byteCount) }

    override fun flush() = storage { sink.flush() }

    override fun close() = storage { sink.close() }

    override fun timeout(): Timeout = sink.timeout()
}

private inline fun <T> storage(block: () -> T): T =
    try {
        block()
    } catch (_: IOException) {
        fail(ModelFailureReason.STORAGE)
    }
