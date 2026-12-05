package dev.ondevice.ai.sessions.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.sessions.ChatTurn
import dev.ondevice.ai.sessions.ChatTurnId
import dev.ondevice.ai.sessions.SessionDeleteResult
import dev.ondevice.ai.sessions.SessionId
import dev.ondevice.ai.sessions.SessionSnapshot
import dev.ondevice.ai.sessions.SessionStorageException
import dev.ondevice.ai.sessions.SessionStorageFailureReason
import dev.ondevice.ai.sessions.SessionStore
import dev.ondevice.ai.sessions.SessionSummary
import dev.ondevice.ai.sessions.SessionVersion
import dev.ondevice.ai.sessions.SessionWriteResult
import dev.ondevice.ai.sessions.sqldelight.internal.SessionDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Durable normalized SQLite sessions with generation-and-revision compare-and-set writes.
 *
 * The caller opens and initializes [driver] with [schema]. Give each store its own
 * driver; independent stores can safely address the same file. All statements,
 * snapshot validation, and teardown run on [processingDispatcher], which must be
 * a worker dispatcher. The synchronous transaction bodies never suspend.
 *
 * [ownsDriver] defaults to false. [close] waits for this store's current operation;
 * the caller must coordinate any other users of an injected driver. Recreating a
 * session requires a fresh generation identifier to prevent stale-writer ABA.
 */
public class SqlDelightSessionStore(
    private val driver: SqlDriver,
    private val ownsDriver: Boolean = false,
    private val processingDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SessionStore {
    private val database: SessionDatabase = SessionDatabase(driver)
    private val mutex: Mutex = Mutex()
    private var closed: Boolean = false
    private var driverClosed: Boolean = !ownsDriver

    public override suspend fun create(initial: SessionSnapshot): SessionWriteResult {
        require(initial.version.revision == 0L && initial.turns.isEmpty() && initial.summary == null) {
            "An initial session must have revision zero and no source turns or summary"
        }
        return operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                database.sessionQueries.insertSession(initial.id.value, initial.version.generation, 0L, initial.instructions)
                if (changedRows() != 1L) {
                    SessionWriteResult.Conflict(currentVersion(initial.id))
                } else {
                    if (ensureReadBounds(initial.id) != 0L ||
                        database.sessionQueries.selectSummary(initial.id.value).executeAsOneOrNull() != null
                    ) {
                        corrupt()
                    }
                    context.ensureActive()
                    SessionWriteResult.Applied(initial)
                }
            }
        }
    }

    public override suspend fun load(id: SessionId): SessionSnapshot? =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                readSnapshot(id).also { context.ensureActive() }
            }
        }

    public override suspend fun append(
        id: SessionId,
        expected: SessionVersion,
        turn: ChatTurn,
    ): SessionWriteResult =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                if (!claim(id, expected)) return@transactionWithResult SessionWriteResult.Conflict(currentVersion(id))
                val current = readSnapshot(id) ?: corrupt()
                ensureRevisionCapacity(current)
                if (current.turns.size >= 10_000 ||
                    sourceCharacters(current) + turn.userText.length.toLong() + turn.assistantText.length > 8_388_608
                ) {
                    storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
                }
                val updated = current.appending(turn)
                context.ensureActive()
                database.sessionQueries.updateRevision(updated.version.revision, id.value)
                if (changedRows() != 1L) corrupt()
                database.sessionQueries.insertTurn(
                    id.value,
                    turn.id.value,
                    turn.sequence,
                    turn.userText,
                    turn.assistantText,
                    turn.attempt.requestId,
                    turn.attempt.provider.id.value,
                    turn.attempt.provider.location.name,
                    turn.attempt.number.toLong(),
                    turn.inputTokens?.toLong(),
                    turn.outputTokens?.toLong(),
                )
                context.ensureActive()
                SessionWriteResult.Applied(updated)
            }
        }

    public override suspend fun replaceSummary(
        id: SessionId,
        expected: SessionVersion,
        summary: SessionSummary?,
    ): SessionWriteResult =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                if (!claim(id, expected)) return@transactionWithResult SessionWriteResult.Conflict(currentVersion(id))
                val current = readSnapshot(id) ?: corrupt()
                ensureRevisionCapacity(current)
                val updated = current.withSummary(summary)
                context.ensureActive()
                database.sessionQueries.updateRevision(updated.version.revision, id.value)
                if (changedRows() != 1L) corrupt()
                database.sessionQueries.deleteSummary(id.value)
                if (summary != null) {
                    database.sessionQueries.insertSummary(
                        id.value,
                        summary.text,
                        summary.coveredThrough,
                        summary.sourceVersion.generation,
                        summary.sourceVersion.revision,
                        summary.sourceDigest,
                        summary.provider.id.value,
                        summary.provider.location.name,
                        summary.summarizerVersion,
                        summary.previousSummarySourceVersion?.generation,
                        summary.previousSummarySourceVersion?.revision,
                    )
                }
                context.ensureActive()
                SessionWriteResult.Applied(updated)
            }
        }

    public override suspend fun delete(
        id: SessionId,
        expected: SessionVersion,
    ): SessionDeleteResult =
        operation { context ->
            database.transactionWithResult {
                context.ensureActive()
                database.sessionQueries.deleteSession(id.value, expected.generation, expected.revision)
                if (changedRows() != 1L) {
                    SessionDeleteResult.Conflict(currentVersion(id))
                } else {
                    // Explicit deletion also works when an injected driver disables foreign keys.
                    database.sessionQueries.deleteTurns(id.value)
                    database.sessionQueries.deleteSummary(id.value)
                    context.ensureActive()
                    SessionDeleteResult.Deleted
                }
            }
        }

    /** Marks the store closed and optionally closes its owned driver, after in-flight work. */
    public suspend fun close(): Unit =
        withContext(processingDispatcher) {
            mutex.withLock {
                closed = true
                if (!driverClosed) {
                    translateDatabaseFailure { driver.close() }
                    driverClosed = true
                }
            }
        }

    private suspend fun <T> operation(block: (CoroutineContext) -> T): T =
        withContext(processingDispatcher) {
            mutex.withLock {
                if (closed) storageFailure(SessionStorageFailureReason.CLOSED)
                val context = currentCoroutineContext()
                context.ensureActive()
                translateDatabaseFailure { block(context) }
            }
        }

    private fun claim(
        id: SessionId,
        expected: SessionVersion,
    ): Boolean {
        // The first access is a write, avoiding a deferred read-to-write upgrade race.
        database.sessionQueries.claimVersion(id.value, expected.generation, expected.revision)
        return changedRows() == 1L
    }

    private fun changedRows(): Long = database.sessionQueries.changedRows().executeAsOne()

    private fun currentVersion(id: SessionId): SessionVersion? {
        ensureReadBounds(id)
        val row = database.sessionQueries.selectVersion(id.value).executeAsOneOrNull() ?: return null
        return stored { SessionVersion(storedText(row.generation), row.revision) }
    }

    private fun readSnapshot(id: SessionId): SessionSnapshot? {
        ensureReadBounds(id)
        val row = database.sessionQueries.selectSession(id.value).executeAsOneOrNull() ?: return null
        val rows = database.sessionQueries.selectTurns(id.value).executeAsList()
        val summary = database.sessionQueries.selectSummary(id.value).executeAsOneOrNull()
        return stored {
            val instructions = storedText(row.instructions)
            if (instructions.length > 32_768) storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
            var sourceCharacters = instructions.length.toLong()
            val turns =
                rows.map { turn ->
                    val user = storedText(turn.user_text)
                    val assistant = storedText(turn.assistant_text)
                    if (user.length > 65_536 || assistant.length > 262_144) storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
                    sourceCharacters += user.length.toLong() + assistant.length
                    if (sourceCharacters > 8_388_608) storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
                    ChatTurn(
                        ChatTurnId(storedText(turn.turn_id)),
                        turn.sequence,
                        user,
                        assistant,
                        InferenceAttempt(
                            storedText(turn.request_id),
                            checkedInt(turn.attempt_number),
                            ProviderDescriptor(
                                ProviderId(storedText(turn.provider_id)),
                                ExecutionLocation.valueOf(storedText(turn.provider_location)),
                            ),
                        ),
                        turn.input_tokens?.let(::checkedInt),
                        turn.output_tokens?.let(::checkedInt),
                    )
                }
            val memory =
                summary?.let {
                    if ((it.previous_generation == null) != (it.previous_revision == null)) corrupt()
                    val text = storedText(it.text)
                    if (text.length > 32_768) storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
                    SessionSummary(
                        text,
                        it.covered_through,
                        SessionVersion(storedText(it.source_generation), it.source_revision),
                        storedText(it.source_digest),
                        ProviderDescriptor(
                            ProviderId(storedText(it.provider_id)),
                            ExecutionLocation.valueOf(storedText(it.provider_location)),
                        ),
                        storedText(it.summarizer_version),
                        it.previous_generation?.let { generation -> SessionVersion(storedText(generation), it.previous_revision!!) },
                    )
                }
            SessionSnapshot(id, SessionVersion(storedText(row.generation), row.revision), instructions, turns, memory)
        }
    }

    private fun ensureReadBounds(id: SessionId): Long {
        val turnCount = database.sessionQueries.boundedTurnCount(id.value).executeAsOne()
        if (turnCount > 10_000) storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
        val footprint = database.sessionQueries.storageFootprint(id.value).executeAsOne()
        if (footprint.text_bytes > 33_554_432 || footprint.oversized_rows > 0) {
            storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
        }
        if (footprint.malformed_rows > 0) corrupt()
        return turnCount
    }

    /** Exposes schema initialization without making generated implementation types part of the supported API. */
    public companion object {
        public val schema: SqlSchema<QueryResult.Value<Unit>> get() = SessionDatabase.Schema
    }
}

private fun ensureRevisionCapacity(snapshot: SessionSnapshot) {
    if (snapshot.version.revision == Long.MAX_VALUE) storageFailure(SessionStorageFailureReason.LIMIT_EXCEEDED)
}

private fun sourceCharacters(snapshot: SessionSnapshot): Long =
    snapshot.turns.fold(snapshot.instructions.length.toLong()) { size, turn -> size + turn.userText.length + turn.assistantText.length }

private fun checkedInt(value: Long): Int {
    if (value !in 0..Int.MAX_VALUE.toLong()) corrupt()
    return value.toInt()
}

private fun storedText(bytes: ByteArray): String =
    try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        corrupt()
    }

private inline fun <T> stored(block: () -> T): T =
    try {
        block()
    } catch (_: IllegalArgumentException) {
        corrupt()
    }

private inline fun <T> translateDatabaseFailure(block: () -> T): T =
    try {
        block()
    } catch (failure: Exception) {
        when {
            failure is CancellationException || failure is SessionStorageException -> throw failure
            isSqlFailure(failure) -> storageFailure(SessionStorageFailureReason.IO)
            else -> throw failure
        }
    }

private fun corrupt(): Nothing = storageFailure(SessionStorageFailureReason.CORRUPT)

private fun storageFailure(reason: SessionStorageFailureReason): Nothing = throw SessionStorageException(reason)

internal expect fun isSqlFailure(failure: Exception): Boolean
