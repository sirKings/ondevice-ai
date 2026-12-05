package dev.ondevice.ai.retrieval

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.ProviderFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.random.Random

/**
 * Local-only document indexing and semantic retrieval. Chunking/model work runs outside storage
 * transactions on [processingDispatcher]. Each successful document replacement is atomic; failures
 * retain the prior searchable document. Reindexing identical source avoids embedding work. Scheduling,
 * provider lifecycle, source documents, and explicit retries after version conflicts remain host-owned.
 */
public class OfflineRetriever(
    public val id: IndexId,
    private val store: VectorStore,
    private val embedding: EmbeddingProvider,
    chunking: ChunkingProfile = ChunkingProfile(),
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val generationIdGenerator: () -> String = ::newIndexGeneration,
) {
    private val descriptor = embedding.descriptor
    private val embeddingProfile = embedding.profile
    public val profile: IndexProfile = IndexProfile(embeddingProfile, chunking)
    private val chunker = CharacterTextChunker(chunking)
    private val mutations = Mutex()
    private val generation = MutableStateFlow<String?>(null)

    init {
        requireRetrievalIdentity(descriptor.id.value)
    }

    /** The generator must return a fresh identity after deleting/recreating this index ID. */
    public suspend fun create(): RetrievalResult<IndexSnapshot> =
        withContext(processingDispatcher) {
            mutations.withLock {
                safely {
                    val initial = IndexSnapshot(id, IndexVersion(generationIdGenerator(), 0), profile)
                    when (val result = store.create(initial)) {
                        is IndexWriteResult.Applied -> {
                            generation.value = initial.version.generation
                            RetrievalResult.Success(result.snapshot)
                        }
                        is IndexWriteResult.Conflict -> RetrievalResult.Failure(RetrievalFailure.AlreadyExists)
                    }
                }
            }
        }

    /** Explicit rebinding; incompatible model/preprocessing/chunking identity is never silently rebuilt. */
    public suspend fun resume(): RetrievalResult<IndexSnapshot> =
        withContext(processingDispatcher) {
            mutations.withLock {
                safely {
                    val snapshot = store.load(id) ?: return@safely RetrievalResult.Failure(RetrievalFailure.NotFound)
                    currentCoroutineContext().ensureActive()
                    if (snapshot.profile != profile) return@safely RetrievalResult.Failure(RetrievalFailure.IncompatibleProfile)
                    generation.value = snapshot.version.generation
                    RetrievalResult.Success(snapshot)
                }
            }
        }

    public suspend fun snapshot(): RetrievalResult<IndexSnapshot> = withContext(processingDispatcher) { safely { loadBound() } }

    public suspend fun index(document: SourceDocument): RetrievalResult<IndexingReport> =
        withContext(processingDispatcher) {
            mutations.withLock {
                safely {
                    if (descriptor.location !=
                        ExecutionLocation.ON_DEVICE
                    ) {
                        return@safely RetrievalResult.Failure(RetrievalFailure.LocalEmbeddingRequired)
                    }
                    checkProvider()
                    val loaded = loadBound()
                    if (loaded is RetrievalResult.Failure) return@safely loaded
                    val snapshot = (loaded as RetrievalResult.Success).value
                    val existing =
                        when (val read = store.loadDocument(id, snapshot.version, document.id)) {
                            is DocumentReadResult.Conflict -> return@safely RetrievalResult.Failure(
                                RetrievalFailure.Conflict(read.currentVersion),
                            )
                            is DocumentReadResult.Found -> read.document
                        }
                    currentCoroutineContext().ensureActive()
                    if (existing?.sourceDigest == document.digest && existing.revision == document.revision) {
                        return@safely RetrievalResult.Success(IndexingReport(snapshot, document.id, existing.chunks.size, 0, true))
                    }
                    var embeddedCount = 0
                    val replacement =
                        if (existing?.sourceDigest == document.digest) {
                            IndexedDocument(document.id, document.revision, document.digest, document.text.length, existing.chunks)
                        } else {
                            val chunks = chunker.chunk(document)
                            currentCoroutineContext().ensureActive()
                            val status = probe()
                            val unavailable = status.availability as? ProviderAvailability.Unavailable
                            if (unavailable != null) return@safely RetrievalResult.Failure(RetrievalFailure.Unavailable(unavailable.reason))
                            if (chunks.any {
                                    codePointCount(
                                        it.text,
                                    ) > status.maxInputCodePoints
                                }
                            ) {
                                return@safely RetrievalResult.Failure(RetrievalFailure.InputLimit)
                            }
                            val vectors = ArrayList<EmbeddedChunk>(chunks.size)
                            for (batch in chunks.chunked(status.maxBatchSize)) {
                                val output = embed(EmbeddingRequest(EmbeddingPurpose.DOCUMENT, batch.map { it.text }))
                                batch.zip(output).forEach { (chunk, vector) -> vectors += EmbeddedChunk(chunk, vector) }
                            }
                            embeddedCount = vectors.size
                            IndexedDocument(document.id, document.revision, document.digest, document.text.length, vectors)
                        }
                    currentCoroutineContext().ensureActive()
                    when (val result = store.replace(id, snapshot.version, replacement)) {
                        is IndexWriteResult.Applied ->
                            RetrievalResult.Success(
                                IndexingReport(result.snapshot, document.id, replacement.chunks.size, embeddedCount, false),
                            )
                        is IndexWriteResult.Conflict -> RetrievalResult.Failure(RetrievalFailure.Conflict(result.currentVersion))
                    }
                }
            }
        }

    /** Query formatting is distinct from document formatting. No remote embedding probes or calls occur. */
    public suspend fun retrieve(
        query: String,
        limit: Int = 8,
        minimumScore: Double = -1.0,
    ): RetrievalResult<RetrievalMatches> =
        withContext(processingDispatcher) {
            requireRetrievalText(query, 16_384, allowEmpty = false)
            require(query.isNotBlank()) { "Query must not be blank" }
            require(limit in 1..50 && minimumScore.isFinite() && minimumScore in -1.0..1.0) { "Search bounds are invalid" }
            safely {
                if (descriptor.location !=
                    ExecutionLocation.ON_DEVICE
                ) {
                    return@safely RetrievalResult.Failure(RetrievalFailure.LocalEmbeddingRequired)
                }
                checkProvider()
                val loaded = loadBound()
                if (loaded is RetrievalResult.Failure) return@safely loaded
                val snapshot = (loaded as RetrievalResult.Success).value
                if (snapshot.chunkCount == 0) return@safely RetrievalResult.Success(RetrievalMatches(id, snapshot.version, emptyList()))
                val status = probe()
                val unavailable = status.availability as? ProviderAvailability.Unavailable
                if (unavailable != null) return@safely RetrievalResult.Failure(RetrievalFailure.Unavailable(unavailable.reason))
                if (codePointCount(query) > status.maxInputCodePoints) return@safely RetrievalResult.Failure(RetrievalFailure.InputLimit)
                val vector = embed(EmbeddingRequest(EmbeddingPurpose.QUERY, listOf(query))).single()
                when (val result = store.search(id, snapshot.version, vector, limit, minimumScore)) {
                    is VectorSearchResult.Found -> RetrievalResult.Success(result.result)
                    is VectorSearchResult.Conflict -> RetrievalResult.Failure(RetrievalFailure.Conflict(result.currentVersion))
                }
            }
        }

    public suspend fun remove(document: DocumentId): RetrievalResult<IndexSnapshot> =
        withContext(processingDispatcher) {
            mutations.withLock {
                safely {
                    when (val loaded = loadBound()) {
                        is RetrievalResult.Failure -> loaded
                        is RetrievalResult.Success ->
                            when (val result = store.removeDocument(id, loaded.value.version, document)) {
                                is IndexWriteResult.Applied -> RetrievalResult.Success(result.snapshot)
                                is IndexWriteResult.Conflict -> RetrievalResult.Failure(RetrievalFailure.Conflict(result.currentVersion))
                            }
                    }
                }
            }
        }

    public suspend fun delete(): RetrievalResult<Unit> =
        withContext(processingDispatcher) {
            mutations.withLock {
                safely {
                    when (val loaded = loadBound()) {
                        is RetrievalResult.Failure -> loaded
                        is RetrievalResult.Success ->
                            when (val result = store.delete(id, loaded.value.version)) {
                                IndexDeleteResult.Deleted -> RetrievalResult.Success(Unit)
                                is IndexDeleteResult.Conflict -> RetrievalResult.Failure(RetrievalFailure.Conflict(result.currentVersion))
                            }
                    }
                }
            }
        }

    private suspend fun loadBound(): RetrievalResult<IndexSnapshot> {
        currentCoroutineContext().ensureActive()
        val snapshot = store.load(id) ?: return RetrievalResult.Failure(RetrievalFailure.NotFound)
        currentCoroutineContext().ensureActive()
        generation.compareAndSet(null, snapshot.version.generation)
        if (generation.value != snapshot.version.generation) return RetrievalResult.Failure(RetrievalFailure.Conflict(snapshot.version))
        if (snapshot.profile != profile) return RetrievalResult.Failure(RetrievalFailure.IncompatibleProfile)
        return RetrievalResult.Success(snapshot)
    }

    private suspend fun probe(): EmbeddingStatus {
        checkProvider()
        val status = embedding.status()
        currentCoroutineContext().ensureActive()
        checkProvider()
        return status
    }

    private suspend fun embed(request: EmbeddingRequest): List<EmbeddingVector> {
        checkProvider()
        val returned = embedding.embed(request)
        currentCoroutineContext().ensureActive()
        checkProvider()
        if (returned.size != request.texts.size) protocolFailure()
        val vectors = returned.toList()
        if (vectors.size != request.texts.size || vectors.any { it.size != embeddingProfile.dimensions }) protocolFailure()
        return vectors
    }

    private fun checkProvider() {
        if (embedding.descriptor != descriptor || embedding.profile != embeddingProfile) protocolFailure()
    }

    private fun protocolFailure(): Nothing = throw ProviderException(ProviderFailure(descriptor.id, FailureReason.PROTOCOL_VIOLATION))

    private suspend fun <T> safely(block: suspend () -> RetrievalResult<T>): RetrievalResult<T> =
        try {
            val result = block()
            currentCoroutineContext().ensureActive()
            result
        } catch (failure: VectorStorageException) {
            currentCoroutineContext().ensureActive()
            RetrievalResult.Failure(RetrievalFailure.Storage(failure.reason))
        } catch (_: ChunkingLimitException) {
            currentCoroutineContext().ensureActive()
            RetrievalResult.Failure(RetrievalFailure.InputLimit)
        } catch (failure: ProviderException) {
            currentCoroutineContext().ensureActive()
            val checked =
                if (failure.failure.providerId != descriptor.id ||
                    embedding.descriptor != descriptor ||
                    embedding.profile != embeddingProfile
                ) {
                    ProviderFailure(descriptor.id, FailureReason.PROTOCOL_VIOLATION)
                } else {
                    failure.failure
                }
            RetrievalResult.Failure(RetrievalFailure.Embedding(checked))
        }
}

private fun newIndexGeneration(): String = Random.nextBytes(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
