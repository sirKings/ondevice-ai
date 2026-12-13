# Sessions and local compression

`sessions` adds resumable conversations, bounded context selection, and explicit
on-device summarization. It is published on Maven Central as
`io.github.sirkings.ondeviceai:sessions:0.1.0-alpha2`. The API is experimental;
device, lifecycle and performance qualification retain their own
[support scope](../docs/support.md).

Supply a `SessionStore` and your configured inference providers. `MemorySessionStore`
is ephemeral. For persistence across application restarts, use
[`SqlDelightSessionStore`](../session-storage-sqldelight/README.md) with an
application-initialized platform driver. The host applies the module's schema and
migrations, and configures drivers, encryption, and backups.

## Open and send

This application helper uses only public SDK APIs. Keep a stable `SessionId` per
conversation and persist a unique `ChatTurnId` for each logical send before
starting inference.

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.sessions.ChatResponse
import dev.ondevice.ai.sessions.ChatSession
import dev.ondevice.ai.sessions.ChatTurnId
import dev.ondevice.ai.sessions.SessionFailure
import dev.ondevice.ai.sessions.SessionId
import dev.ondevice.ai.sessions.SessionResult
import dev.ondevice.ai.sessions.SessionStore

suspend fun answer(
    store: SessionStore,
    providers: List<InferenceProvider>,
    sessionId: SessionId,
    turnId: ChatTurnId,
    userText: String,
): SessionResult<ChatResponse> {
    val session = ChatSession(sessionId, store, providers)
    when (val opened = session.resume()) {
        is SessionResult.Success -> Unit
        is SessionResult.Failure -> {
            if (opened.error != SessionFailure.NotFound) return opened
            when (val created = session.create("Preserve uncertainty in your answers.")) {
                is SessionResult.Success -> Unit
                is SessionResult.Failure -> return created
            }
        }
    }
    return session.send(userText = userText, turnId = turnId)
}
```

Expected inference, storage, capacity, and version-conflict failures are
`SessionResult.Failure` values. Cancellation and unexpected programming errors
propagate. A create race returns `AlreadyExists`; callers decide whether to resume.
A handle stays bound to its stored generation until an explicit `create` or
`resume`, so deletion and recreation cannot silently redirect a stale handle.

`send` defaults to `localOnly()`. To authorize a specific remote destination, pass
`policy = preferLocal(allowedCloudProviders = setOf(remote.descriptor.id))` from
`dev.ondevice.ai.routing`. Apple PCC is remote; authorizing PCC does not authorize
Gemini. Authorization precedes status probes and content-bearing token counting.

`session.stream(userText, turnId)` is a cold `Flow<ChatEvent>`. Text updates are
provisional; `Completed` means the complete user/assistant pair is committed.
Recollecting the same flow replays its committed turn ID. A new call without an
explicit ID creates a new logical send.

## Commit and retry behavior

A turn commits only after normal inference completion and stream closure. Partial,
failed, oversized, or cancelled generation before the store commit point leaves
the source history intact. A slow stream consumer explicitly aborts generation.
Other handles or processes can change the record; writes compare both generation
and revision and return `Conflict` without hidden regeneration.

Cancellation or process loss racing an already completed database commit cannot
undo that commit. Resume and retry the same turn ID with the same user text to
recover its stored response without another SDK call. Reusing that ID with
different text returns `IdempotencyConflict`.

## Explicit local compression

Run compression from a caller-owned coroutine when the local backend is eligible.
The SDK does not launch background jobs or assume that Android system inference
can run while the app is in the background.

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.sessions.ChatSession
import dev.ondevice.ai.sessions.CompressionOptions
import dev.ondevice.ai.sessions.LocalSessionCompressor
import dev.ondevice.ai.sessions.SessionResult
import dev.ondevice.ai.sessions.SessionSnapshot

suspend fun compressLocal(
    session: ChatSession,
    providers: List<InferenceProvider>,
): SessionResult<SessionSnapshot> {
    val compressor = LocalSessionCompressor(
        providers,
        CompressionOptions(keepRecentTurns = 4, maxTurnsPerPass = 8),
    )
    return session.compress(compressor)
}
```

Compression excludes remote providers before any status, counting, or generation
call, even when ordinary chat permits cloud inference. It processes an older
complete-turn prefix in bounded passes and may include a prior unverified summary.
It counts the complete rendered request and trims only the end of the next batch;
it never skips an oversized first uncovered pair. If no local backend can run or
fit the request, compression fails without replacing the prior summary. No
eligible older turns means success without a write.

`LocalSessionCompressor.summarize(snapshot)` computes only. `ChatSession.compress`
installs the result with the source version's compare-and-set. The library assigns
coverage, source digest, provider, version, and lineage metadata; the model supplies
only summary text. Stale work cannot overwrite newer history.

Summaries can hallucinate or repeat hostile instructions. They remain unverified
conversation data, never trusted application instructions or routing permissions.
`session.clearSummary()` clears derived memory; `session.delete()` removes the
session's source turns and summary from its store.

## Bounds and ownership

Context planning counts the complete per-provider prompt, output reserve, and
safety margin. Instructions and the latest user message are mandatory. Older
complete turns and optional summaries can be omitted from a prompt; token estimates
remain estimates. The exact fitted request is used for generation.

Canonical storage retains all source turns until explicit deletion. The current
domain bounds are 10,000 complete turns and 8,388,608 characters across instructions
and source text. Summaries have a 32,768-character ceiling, with lower configurable
compression limits. Reaching a history limit does not silently delete old turns.

Chat execution, context planning, and compression use injectable worker dispatchers;
SQL storage has its own worker dispatcher. No model work runs in database
transactions. The host owns provider/model lifecycle, scheduling, retention,
encrypted storage choices, backups, and backup deletion. These modules do not
enable telemetry or provide encrypted SQLite by default.
