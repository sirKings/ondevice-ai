package dev.ondevice.ai.sessions

/** Expected storage failures expose no SQL, paths, message content, or underlying diagnostics. */
public enum class SessionStorageFailureReason { IO, CORRUPT, LIMIT_EXCEEDED, CLOSED }

public class SessionStorageException(
    public val reason: SessionStorageFailureReason,
) : Exception("Session storage: $reason")

public sealed interface SessionWriteResult {
    public data class Applied(
        public val snapshot: SessionSnapshot,
    ) : SessionWriteResult

    public data class Conflict(
        public val currentVersion: SessionVersion?,
    ) : SessionWriteResult
}

public sealed interface SessionDeleteResult {
    public data object Deleted : SessionDeleteResult

    public data class Conflict(
        public val currentVersion: SessionVersion?,
    ) : SessionDeleteResult
}

/**
 * Atomic store boundary. Mutations compare both generation and revision and increment revision once.
 * Snapshot reads are coherent. Failed/cancelled work before the commit point leaves prior state intact;
 * cancellation racing a completed database commit cannot undo it. No model work runs in transactions.
 */
public interface SessionStore {
    public suspend fun create(initial: SessionSnapshot): SessionWriteResult

    public suspend fun load(id: SessionId): SessionSnapshot?

    public suspend fun append(
        id: SessionId,
        expected: SessionVersion,
        turn: ChatTurn,
    ): SessionWriteResult

    public suspend fun replaceSummary(
        id: SessionId,
        expected: SessionVersion,
        summary: SessionSummary?,
    ): SessionWriteResult

    public suspend fun delete(
        id: SessionId,
        expected: SessionVersion,
    ): SessionDeleteResult
}
