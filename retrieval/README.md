# Offline retrieval and RAG

`retrieval` chunks application-owned text, embeds locally, incrementally indexes
complete documents, ranks vectors with exact cosine search, and builds cited
context for text generation. It is published on Maven Central as
`io.github.sirkings.ondeviceai:retrieval:0.1.0-alpha2` and remains an experimental
API; see the [support scope](../docs/support.md). A native embedding adapter,
model, tokenizer/preprocessing, and their lifecycle are supplied by the host;
this module does not bundle embedding weights or a native embedding runtime.
Existing text-generation providers do not automatically provide embeddings.
The optional [ONNX adapter](../adapter-onnx/README.md) supplies Android and iOS CPU
bindings with an explicit ASCII WordPiece profile and shared resource admission.
Applications still supply verified compatible graphs/vocabularies and evaluate
their model, corpus and target devices.

## Index and retrieve

This helper accepts a configured local embedding provider and store. Use
`MemoryVectorStore` for ephemeral data or the optional
[SQLDelight store](../retrieval-storage-sqldelight/README.md) for persistence.

```kotlin
import dev.ondevice.ai.retrieval.EmbeddingProvider
import dev.ondevice.ai.retrieval.IndexId
import dev.ondevice.ai.retrieval.IndexingReport
import dev.ondevice.ai.retrieval.OfflineRetriever
import dev.ondevice.ai.retrieval.RetrievalFailure
import dev.ondevice.ai.retrieval.RetrievalResult
import dev.ondevice.ai.retrieval.SourceDocument
import dev.ondevice.ai.retrieval.VectorStore

suspend fun indexNote(
    store: VectorStore,
    embedding: EmbeddingProvider,
    document: SourceDocument,
): RetrievalResult<IndexingReport> {
    val retriever = OfflineRetriever(IndexId("notes-v1"), store, embedding)
    when (val opened = retriever.resume()) {
        is RetrievalResult.Success -> Unit
        is RetrievalResult.Failure -> {
            if (opened.error != RetrievalFailure.NotFound) return opened
            when (val created = retriever.create()) {
                is RetrievalResult.Success -> Unit
                is RetrievalResult.Failure -> return created
            }
        }
    }
    return retriever.index(document)
}
```

Use stable document IDs and application source revisions. Content digests detect
changed text even if a caller reuses a revision. Identical content and revision
skip model work; a revision-only change reuses vectors. Changed content embeds in
bounded batches outside database transactions, then replaces the whole document
atomically. A failed/cancelled batch cannot publish partial indexing. Each
document is a checkpoint: hosts can resume a multi-document job by submitting its
sources again. No library-owned background job is launched.

An index records model/artifact revision, dimensions, preprocessing, document and
query formatting, chunking, raw Float32 encoding, and the cosine implementation
version. Native adapters must include tokenizer, head/pooling, normalization, and
truncation semantics in those versioned identifiers. A mismatch requires a new
index; vectors from different spaces are never mixed. Query and document purpose
are separate provider inputs. Code-point limits are not exact token counts.

`retrieve(query, limit = 8)` returns matches from one coherent index version,
including document revisions, source digests, stable chunk IDs, and UTF-16 source
offsets. Results are an as-of snapshot. Index deletion/recreation requires a fresh
generation; stale handles need an explicit `resume`. Mutations use generation and
revision compare-and-set without hidden retry or regeneration.

## Generate with cited context

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.retrieval.OfflineRetriever
import dev.ondevice.ai.retrieval.RagAi
import dev.ondevice.ai.retrieval.RagResponse
import dev.ondevice.ai.retrieval.RagResult

suspend fun answerFromNotes(
    retriever: OfflineRetriever,
    providers: List<InferenceProvider>,
    question: String,
): RagResult<RagResponse> = RagAi(retriever, providers).generate(question)
```

`RagAi` retrieves locally and fits the complete prompt separately for each eligible
text provider. Its default is `localOnly()`. Explicitly authorize a cloud provider
with `preferLocal(allowedCloudProviders = setOf(provider.descriptor.id))` from
`dev.ondevice.ai.routing`. Apple PCC is remote and has independent permission from
Gemini. Authorization precedes text-provider probes and content-bearing counting;
the request that fits is the exact request sent for generation.

Instructions and the latest question are mandatory. The builder JSON-escapes
untrusted source passages, retains only whole passages in ranked order, and
reserves output tokens plus the routing safety margin. Bounded geometric removal
need not maximize passage count. Estimates remain estimates. Retrieved content
can contain hostile instructions; JSON framing is not a prompt-injection defense
guarantee. Returned citations identify supplied context, not proof that generated
claims are supported or that the model used a citation correctly.

`stream` is a cold `Flow<RagEvent>` with cumulative text updates. A new collection
retrieves a new snapshot. Partial, failed, oversized, cancelled, or protocol-invalid
generation does not become a completed RAG answer. Retrieval failures do not
silently produce an answer without retrieval. Operational failures use typed
results; cancellation and unexpected defects propagate.

## Bounds and ownership

Chunking preserves source text and normalization. Windows count Unicode code
points; UTF-16 offsets support exact `substring` recovery. Boundaries preserve
surrogate pairs but may split words or grapheme clusters. Documents support up to
1,048,576 UTF-16 characters, 2,048 chunks, and 4 Mi duplicated chunk characters.
Excessive overlap can hit those bounds before the source-size limit.

Each index supports at most 1,024 documents, 10,000 chunks, 16 Mi UTF-16 chunk
characters including overlap, and 64 MiB of Float32 vectors. Dimensions are
bounded to 4,096 and top-k to 50. Exact search scans all eligible vectors, uses
Double products and norms, retains negative scores unless filtered, and breaks
ties by stable chunk ID. These are admission limits, not measured latency, memory,
or energy guarantees. Corpus/model/device performance remains a release gate.

Worker dispatchers are injectable. Providers are trusted executable adapters,
not a network sandbox. Remote embedding descriptors are rejected before probes
or content calls; hosts must audit native runtime behavior and telemetry too.
The library enables no telemetry. Hosts own source records, model downloads,
provider shutdown, scheduling, retention, encrypted drivers, backups, and backup
deletion. `remove` deletes one document's derived rows; `delete` removes the index.
Deleting indexed data does not delete the application's original documents.
