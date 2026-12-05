package dev.ondevice.ai.sessions.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.native.NativeSqliteDriver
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
import dev.ondevice.ai.sessions.SessionSummary
import dev.ondevice.ai.sessions.SessionVersion
import dev.ondevice.ai.sessions.SessionWriteResult
import dev.ondevice.ai.sessions.sessionSourceDigest
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalForeignApi::class)
class NativeSessionStoreTest {
    @Test
    fun nativeFileReopensWithUnicodeSourceAndVerifiedSummary() =
        runTest {
            withFile { directory, stores ->
                val first = open(directory).also { stores += it }
                val initial = SessionSnapshot(SessionId("native"), SessionVersion("generation-😀", 0), "instructions café")
                first.create(initial)
                val turn = turn()
                val appended = assertIs<SessionWriteResult.Applied>(first.append(initial.id, initial.version, turn)).snapshot
                val summary =
                    SessionSummary(
                        "derived memory 😀",
                        1,
                        appended.version,
                        sessionSourceDigest(initial.id, initial.version.generation, appended.turns, 1),
                        local,
                        "native-summarizer-v1",
                    )
                val committed = assertIs<SessionWriteResult.Applied>(first.replaceSummary(initial.id, appended.version, summary)).snapshot
                first.close()
                assertTrue(NSFileManager.defaultManager.fileExistsAtPath("$directory/sessions.db"))
                val reopened = open(directory).also { stores += it }
                val loaded = reopened.load(initial.id)!!
                assertEquals(committed.version, loaded.version)
                assertEquals(initial.instructions, loaded.instructions)
                assertEquals(turn.id, loaded.turns.single().id)
                assertEquals(turn.userText, loaded.turns.single().userText)
                assertEquals(turn.assistantText, loaded.turns.single().assistantText)
                assertEquals(turn.attempt, loaded.turns.single().attempt)
                assertEquals(summary.sourceDigest, loaded.summary!!.sourceDigest)
                assertEquals(summary.sourceVersion, loaded.summary!!.sourceVersion)
                assertEquals(summary.text, loaded.summary!!.text)
            }
        }

    @Test
    fun nativeStoresEnforceRevisionAndGenerationAcrossDeletion() =
        runTest {
            withFile { directory, stores ->
                val one = open(directory).also { stores += it }
                val two = open(directory).also { stores += it }
                val initial = SessionSnapshot(SessionId("native"), SessionVersion("first", 0), "")
                one.create(initial)
                val appended = assertIs<SessionWriteResult.Applied>(one.append(initial.id, initial.version, turn())).snapshot
                assertEquals(SessionWriteResult.Conflict(appended.version), two.append(initial.id, initial.version, turn()))
                assertIs<SessionDeleteResult.Deleted>(two.delete(initial.id, appended.version))
                assertNull(one.load(initial.id))
                val recreated = SessionSnapshot(initial.id, SessionVersion("second", 0), "fresh")
                one.create(recreated)
                assertEquals(SessionWriteResult.Conflict(recreated.version), two.append(initial.id, initial.version, turn()))
                assertEquals(SessionDeleteResult.Conflict(recreated.version), two.delete(initial.id, appended.version))
            }
        }

    @Test
    fun nativeReadsRejectMalformedUtf8BeforeStringConversion() =
        runTest {
            for (sql in listOf(
                "UPDATE chat_session SET instructions = CAST(X'FF' AS TEXT)",
                "UPDATE chat_session SET generation = CAST(X'FF' AS TEXT)",
                "UPDATE chat_turn SET user_text = CAST(X'EDA080' AS TEXT)",
                "UPDATE chat_turn SET assistant_text = CAST(X'C080' AS TEXT)",
                "UPDATE chat_turn SET request_id = CAST(X'FF' AS TEXT)",
                "UPDATE chat_summary SET text = CAST(X'FF' AS TEXT)",
                "UPDATE chat_summary SET summarizer_version = CAST(X'FF' AS TEXT)",
            )) {
                withFile { directory, stores ->
                    val driver = driver(directory)
                    val store = SqlDelightSessionStore(driver, ownsDriver = true).also { stores += it }
                    val initial = initial()
                    store.create(initial)
                    val appended = assertIs<SessionWriteResult.Applied>(store.append(initial.id, initial.version, turn())).snapshot
                    if (sql.startsWith("UPDATE chat_summary")) store.replaceSummary(initial.id, appended.version, summary(appended))
                    driver.execute(null, sql, 0)
                    val failure = assertFailsWith<SessionStorageException> { store.load(initial.id) }
                    assertEquals(SessionStorageFailureReason.CORRUPT, failure.reason)
                    assertNull(failure.cause)
                }
            }
        }

    @Test
    fun nativeReadsRejectFractionalAndOutOfRangeMetadata() =
        runTest {
            for (sql in listOf(
                "UPDATE chat_session SET revision = 1.5",
                "UPDATE chat_turn SET sequence = 1.5",
                "UPDATE chat_turn SET attempt_number = 2147483648",
                "UPDATE chat_turn SET input_tokens = 0.5",
                "UPDATE chat_summary SET source_revision = 0.5",
            )) {
                withFile { directory, stores ->
                    val driver = driver(directory)
                    val store = SqlDelightSessionStore(driver, ownsDriver = true).also { stores += it }
                    val initial = initial()
                    store.create(initial)
                    val appended = assertIs<SessionWriteResult.Applied>(store.append(initial.id, initial.version, turn())).snapshot
                    if (sql.startsWith("UPDATE chat_summary")) store.replaceSummary(initial.id, appended.version, summary(appended))
                    driver.execute(null, sql, 0)
                    assertEquals(
                        SessionStorageFailureReason.CORRUPT,
                        assertFailsWith<SessionStorageException> { store.load(initial.id) }.reason,
                    )
                }
            }
        }

    @Test
    fun nativeSqlFailureRollsBackRevisionAndSourceAndUsesSafeFailure() =
        runTest {
            withFile { directory, stores ->
                val driver = driver(directory)
                val store = SqlDelightSessionStore(driver, ownsDriver = true).also { stores += it }
                val initial = initial()
                store.create(initial)
                driver.execute(
                    null,
                    "CREATE TRIGGER fail_turn BEFORE INSERT ON chat_turn BEGIN SELECT RAISE(ABORT, 'synthetic-storage-fault'); END",
                    0,
                )
                val failure = assertFailsWith<SessionStorageException> { store.append(initial.id, initial.version, turn()) }
                assertEquals(SessionStorageFailureReason.IO, failure.reason)
                assertNull(failure.cause)
                assertFalse(failure.toString().contains("synthetic-storage-fault"))
                val unchanged = store.load(initial.id)!!
                assertEquals(initial.version, unchanged.version)
                assertTrue(unchanged.turns.isEmpty())
                driver.execute(null, "DROP TRIGGER fail_turn", 0)
                assertIs<SessionWriteResult.Applied>(store.append(initial.id, initial.version, turn()))
            }
        }

    @Test
    fun nativeCancellationAfterInsertRollsBackBeforeCommit() =
        runTest {
            withFile { directory, stores ->
                val driver = driver(directory)
                val owner = SqlDelightSessionStore(driver, ownsDriver = true).also { stores += it }
                val initial = initial()
                owner.create(initial)
                val cancelled = Job()
                val intercepted =
                    object : SqlDriver by driver {
                        override fun execute(
                            identifier: Int?,
                            sql: String,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<Long> {
                            val result = driver.execute(identifier, sql, parameters, binders)
                            if (sql.contains("INSERT INTO chat_turn")) cancelled.cancel()
                            return result
                        }
                    }
                val store = SqlDelightSessionStore(intercepted).also { stores += it }
                assertFailsWith<CancellationException> {
                    withContext(cancelled) { store.append(initial.id, initial.version, turn()) }
                }
                assertEquals(initial.version, owner.load(initial.id)!!.version)
                assertTrue(owner.load(initial.id)!!.turns.isEmpty())
            }
        }

    private fun open(directory: String): SqlDelightSessionStore = SqlDelightSessionStore(driver(directory), ownsDriver = true)

    private fun driver(directory: String): NativeSqliteDriver =
        NativeSqliteDriver(
            SqlDelightSessionStore.schema,
            "sessions.db",
            onConfiguration = { it.copy(extendedConfig = it.extendedConfig.copy(basePath = directory)) },
        )

    private suspend fun withFile(block: suspend (String, MutableList<SqlDelightSessionStore>) -> Unit) {
        val directory = NSTemporaryDirectory() + "ondevice-sessions-" + NSUUID().UUIDString
        assertTrue(NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null))
        val stores = mutableListOf<SqlDelightSessionStore>()
        try {
            block(directory, stores)
        } finally {
            stores.forEach { it.close() }
            NSFileManager.defaultManager.removeItemAtPath(directory, null)
        }
    }

    private fun turn(): ChatTurn =
        ChatTurn(ChatTurnId("turn-1"), 1, "user 😀", "assistant café", InferenceAttempt("request", 1, local), 2, 3)

    private fun initial(): SessionSnapshot = SessionSnapshot(SessionId("native"), SessionVersion("native-generation", 0), "instructions")

    private fun summary(snapshot: SessionSnapshot): SessionSummary =
        SessionSummary(
            "derived memory",
            1,
            snapshot.version,
            sessionSourceDigest(snapshot.id, snapshot.version.generation, snapshot.turns, 1),
            local,
            "native-summarizer-v1",
        )

    private val local = ProviderDescriptor(ProviderId("local"), ExecutionLocation.ON_DEVICE)
}
