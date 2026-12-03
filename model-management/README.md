# App-managed model files

`ModelStore` downloads model assets into an application-owned private directory.
The application supplies a trusted `ModelManifest`: model identity and revision,
an HTTPS source, exact byte size, lowercase SHA-256 digest, and license metadata.
The server cannot select the installed filename. A digest verifies correspondence
with the trusted manifest; it does not establish a model's safety or license rights.

```kotlin
val store = ModelStore(
    directory = appPrivateModelsDirectory,
    httpClient = applicationHttpClient,
)

store.download(manifest).collect { event ->
    // Progress, a verified Completed result, or a safe typed Failed result.
}

val cached = store.find(manifest)
store.remove(manifest)
store.close()
```

The supplied Ktor client and filesystem remain application-owned. The store derives
an HTTP client with redirects disabled and closes only that derived client. A signed
source URL is allowed, but URLs, response bodies, and raw network/file errors are
excluded from domain failures and string representations. The injected client is
trusted code; the library does not sandbox custom client plugins or engines.

Each download flow is cold and represents an explicit network operation. It is
independent of inference's local-only routing policy. The store accepts model files
only after exact size and SHA-256 verification, then publishes them using an atomic
move within the directory. Existing cached files are verified again before being
returned. Tampered cached files fail; applications can remove them explicitly.

Incomplete transfers can resume when a valid strong ETag is available. Resume
metadata binds the validator to the source URL hash and expected digest. Resumed
requests send Range and If-Range and require an exact Content-Range and matching
validator. A server returning 200 restarts safely; mismatched 206 responses fail and
discard the partial state. Truncation, excess bytes, and integrity failures are never
published. Cancellation preserves eligible partial state and closes file handles.
Filesystem errors remain storage failures, including during network transfers.

Use one store instance per app-private directory. Its operations are serialized;
cross-process locking is not provided. File IO and hashing run on the configured IO
dispatcher. An optional `availableBytes` callback can supply a platform free-space
estimate and reject insufficient space before the request. The default is unknown;
storage writes remain the authoritative check. OS-managed models are not managed
or deleted by this store.

This module manages files, not inference runtime sessions. The application must
keep the private directory under its control and arrange retention, backups,
encryption/key management, and safe coordination with loaded native models. A
`VerifiedModel` establishes the file's state when checked; it is not a permanent
filesystem lock. Actual device download, disk pressure, process death, and runtime
load/unload tests remain necessary before production support.

Common tests use Ktor MockEngine and Okio FakeFileSystem for integrity, atomic
publication, resume negotiation, cancellation, file-handle cleanup, error categories,
path/URL validation, provider ownership, and concurrent operation serialization.
