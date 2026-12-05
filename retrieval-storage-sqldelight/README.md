# Durable offline vector storage

`SqlDelightVectorStore` implements the portable `VectorStore` contract using
SQLDelight 2.4.1 and SQLite. Open an application-owned synchronous platform driver
with `SqlDelightVectorStore.schema`, then inject it into the store. Driver
initialization/migration belongs on a worker dispatcher. The store defaults to
`Dispatchers.IO`; `close()` waits for active work and closes the driver only when
`ownsDriver = true`.

Use a dedicated RAG database file. Session and retrieval schemas have independent
migrations; sharing one file requires an application-owned composite schema.
Give each store exclusive use of its injected driver. Separate drivers may share
the same file and coordinate through SQLite transactions and global index CAS.
Configure a busy timeout and, where appropriate, WAL using the platform driver.

Index metadata stores the complete embedding and chunking profiles. Its computed
fingerprint binds the model/artifact revision, dimensions, document/query
preprocessing, cosine metric, Float32 encoding, and chunking algorithm. Stored
metadata is reconstructed and its fingerprint verified before use. Recreating an
index requires a fresh generation. Changing embedding space requires a new index;
it cannot silently mix incompatible vectors.

Replacement compares the global index generation and revision, then replaces one
document and all its chunks in a single write-first transaction. All mutations,
including removal of an absent document, increment the index revision once.
Embedding and model work happen outside storage transactions. Cancellation
observed before commit rolls back; cancellation racing an already completed commit
cannot undo it. Reload the version before retrying an uncertain commit.

Search checks the caller's exact version and holds one coherent read transaction.
Chunks are read in keyset batches of at most 128 rows. One bounded document is
fully checked for canonical text, digest, overlap, stable chunk IDs, and embedding
dimensions before any of its chunks are scored. It is released before loading
the next document; the store never retains the whole corpus. The shared exact
cosine ranker retains bounded top-k matches with deterministic chunk-ID ties.
Cancellation is checked between pages, documents, and scored chunks. Long searches
can delay writers on some driver/journal configurations; device measurements set
the supported application corpus envelope.

Transient per-document data is bounded by 2,048 chunks, 4,194,304 duplicated UTF-16
text characters, and up to 32 MiB of Float32 vectors at 4,096 dimensions, plus
batch/decoding overhead. These are storage limits, not measured memory or energy
guarantees. Corpus limits are 1,024 documents, 10,000 chunks, 16,777,216 duplicated
UTF-16 text characters, and 64 MiB of vector bytes.

Before materializing rows, separate limited-count probes reject excessive corpora.
SQL then checks byte budgets, cell sizes, SQLite numeric/storage types, orphaned
rows, and ordinal continuity. Text/metadata are projected as BLOBs and decoded as
strict UTF-8. Vectors are little-endian raw Float32 BLOBs, with exact dimension
length, finite components, and nonzero norm checks. There is no JSON-number
conversion. Invalid stored values report `CORRUPT`; bounds report `LIMIT_EXCEEDED`;
expected driver exceptions report content-free `IO` without SQL, paths, values,
or causes. Application misuse remains an argument error. Applications own driver
logging, encryption, file access, and backup policy.

The committed `schema/1.db` is the initial DDL snapshot. There is no invented
version-one migration. Future schema changes add numbered `.sqm` files and keep
SQLDelight migration verification enabled. Generated declarations in the reserved
`.internal` package are implementation details excluded from the supported ABI and
lint profile. The stable facade exposes the `SqlSchema` runtime interface only.

JVM/iOS storage tests use real SQLite files and synthetic vectors. They do not
establish model quality, Android CursorWindow acceptance, corpus performance, or
battery characteristics on production devices.
