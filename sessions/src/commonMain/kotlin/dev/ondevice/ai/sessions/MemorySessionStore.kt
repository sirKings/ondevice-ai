package dev.ondevice.ai.sessions

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** In-memory reference implementation for tests and ephemeral threads. It does not persist across process restarts. */
public class MemorySessionStore(
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SessionStore {
    private val mutex = Mutex()
    private val records = mutableMapOf<SessionId, SessionSnapshot>()

    public override suspend fun create(initial: SessionSnapshot): SessionWriteResult =
        withContext(processingDispatcher) {
            require(
                initial.version.revision == 0L && initial.turns.isEmpty() && initial.summary == null,
            ) { "New sessions must start empty" }
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val existing = records[initial.id]
                if (existing != null) {
                    SessionWriteResult.Conflict(existing.version)
                } else {
                    records[initial.id] = initial
                    SessionWriteResult.Applied(initial)
                }
            }
        }

    public override suspend fun load(id: SessionId): SessionSnapshot? =
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            records[id]
        }

    public override suspend fun append(
        id: SessionId,
        expected: SessionVersion,
        turn: ChatTurn,
    ): SessionWriteResult =
        update(id, expected) { current ->
            if (current.turns.size == 10_000 ||
                current.version.revision == Long.MAX_VALUE
            ) {
                throw SessionStorageException(SessionStorageFailureReason.LIMIT_EXCEEDED)
            }
            val size =
                current.instructions.length.toLong() + current.turns.sumOf { it.userText.length.toLong() + it.assistantText.length } +
                    turn.userText.length.toLong() + turn.assistantText.length
            if (size > 8_388_608) throw SessionStorageException(SessionStorageFailureReason.LIMIT_EXCEEDED)
            current.appending(turn)
        }

    public override suspend fun replaceSummary(
        id: SessionId,
        expected: SessionVersion,
        summary: SessionSummary?,
    ): SessionWriteResult =
        update(id, expected) {
            if (it.version.revision == Long.MAX_VALUE) throw SessionStorageException(SessionStorageFailureReason.LIMIT_EXCEEDED)
            it.withSummary(summary)
        }

    public override suspend fun delete(
        id: SessionId,
        expected: SessionVersion,
    ): SessionDeleteResult =
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            val current = records[id]
            if (current?.version != expected) {
                SessionDeleteResult.Conflict(current?.version)
            } else {
                records.remove(id)
                SessionDeleteResult.Deleted
            }
        }

    private suspend fun update(
        id: SessionId,
        expected: SessionVersion,
        transform: (SessionSnapshot) -> SessionSnapshot,
    ): SessionWriteResult =
        withContext(processingDispatcher) {
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                val current = records[id]
                if (current?.version != expected) {
                    SessionWriteResult.Conflict(current?.version)
                } else {
                    val updated = transform(current)
                    currentCoroutineContext().ensureActive()
                    records[id] = updated
                    SessionWriteResult.Applied(updated)
                }
            }
        }
}
