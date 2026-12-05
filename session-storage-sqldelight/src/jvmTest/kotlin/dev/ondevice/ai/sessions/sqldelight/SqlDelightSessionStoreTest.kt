package dev.ondevice.ai.sessions.sqldelight

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDelightSessionStoreTest {
    @Test
    fun persistsSourceAndSummaryAcrossDriverAndStoreReopen() =
        runTest {
            withFile { file ->
                val first = file.open()
                val initial = initial()
                assertIs<SessionWriteResult.Applied>(first.store.create(initial))
                val appended = assertIs<SessionWriteResult.Applied>(first.store.append(initial.id, initial.version, turn(1))).snapshot
                val summary = summary(appended)
                val saved = assertIs<SessionWriteResult.Applied>(first.store.replaceSummary(initial.id, appended.version, summary)).snapshot
                first.close()
                val loaded = file.open().store.load(initial.id)!!
                assertEquals(saved.version, loaded.version)
                assertEquals(initial.instructions, loaded.instructions)
                assertEquals(1, loaded.turns.size)
                val restored = loaded.turns.single()
                assertEquals("user 😀 1", restored.userText)
                assertEquals("assistant café 1", restored.assistantText)
                assertEquals(turn(1).attempt, restored.attempt)
                assertEquals(11, restored.inputTokens)
                assertEquals(7, restored.outputTokens)
                assertEquals(summary.text, loaded.summary!!.text)
                assertEquals(summary.sourceVersion, loaded.summary!!.sourceVersion)
                assertEquals(summary.sourceDigest, loaded.summary!!.sourceDigest)
                assertEquals(summary.provider, loaded.summary!!.provider)
                assertEquals(summary.summarizerVersion, loaded.summary!!.summarizerVersion)
            }
        }

    @Test
    fun independentStoresAdmitOnlyOneWriterForTheSameVersion() =
        runTest {
            withFile { file ->
                val first = file.open().store
                val second = file.open().store
                val initial = initial()
                first.create(initial)
                val results =
                    coroutineScope {
                        val one = async(Dispatchers.Default) { first.append(initial.id, initial.version, turn(1, "one")) }
                        val two = async(Dispatchers.Default) { second.append(initial.id, initial.version, turn(1, "two")) }
                        listOf(one.await(), two.await())
                    }
                assertEquals(1, results.filterIsInstance<SessionWriteResult.Applied>().size)
                val conflict = results.filterIsInstance<SessionWriteResult.Conflict>().single()
                val current = first.load(initial.id)!!
                assertEquals(current.version, conflict.currentVersion)
                assertEquals(1L, current.version.revision)
                assertEquals(1, current.turns.size)
                assertTrue(
                    current.turns
                        .single()
                        .id.value in setOf("one", "two"),
                )
            }
        }

    @Test
    fun staleVersionsCannotDeleteOrAppendAfterRecreation() =
        runTest {
            withFile { file ->
                val store = file.open().store
                val first = initial()
                store.create(first)
                assertIs<SessionDeleteResult.Deleted>(store.delete(first.id, first.version))
                assertNull(store.load(first.id))
                val replacement = initial("new-generation")
                store.create(replacement)
                assertEquals(SessionWriteResult.Conflict(replacement.version), store.append(first.id, first.version, turn(1)))
                assertEquals(SessionDeleteResult.Conflict(replacement.version), store.delete(first.id, first.version))
                assertEquals(SessionWriteResult.Conflict(replacement.version), store.replaceSummary(first.id, first.version, null))
                assertTrue(store.load(first.id)!!.turns.isEmpty())
            }
        }

    @Test
    fun createAndMissingMutationsReturnCurrentVersionConflicts() =
        runTest {
            withFile { file ->
                val store = file.open().store
                val initial = initial()
                assertEquals(SessionWriteResult.Conflict(null), store.append(initial.id, initial.version, turn(1)))
                assertEquals(SessionWriteResult.Conflict(null), store.replaceSummary(initial.id, initial.version, null))
                assertEquals(SessionDeleteResult.Conflict(null), store.delete(initial.id, initial.version))
                store.create(initial)
                assertEquals(SessionWriteResult.Conflict(initial.version), store.create(initial("different-generation")))
            }
        }

    @Test
    fun summaryUpdatesAndClearingRetainEverySourceTurnAndLineage() =
        runTest {
            withFile { file ->
                val store = file.open().store
                val initial = initial()
                store.create(initial)
                val one = assertIs<SessionWriteResult.Applied>(store.append(initial.id, initial.version, turn(1))).snapshot
                val memory = summary(one)
                val two = assertIs<SessionWriteResult.Applied>(store.replaceSummary(initial.id, one.version, memory)).snapshot
                val three = assertIs<SessionWriteResult.Applied>(store.append(initial.id, two.version, turn(2))).snapshot
                assertEquals(memory.sourceDigest, store.load(initial.id)!!.summary!!.sourceDigest)
                val replacement = summary(three, previous = memory.sourceVersion)
                val four = assertIs<SessionWriteResult.Applied>(store.replaceSummary(initial.id, three.version, replacement)).snapshot
                val loaded = store.load(initial.id)!!
                assertEquals(memory.sourceVersion, loaded.summary!!.previousSummarySourceVersion)
                assertEquals(replacement.sourceVersion, loaded.summary!!.sourceVersion)
                val five = assertIs<SessionWriteResult.Applied>(store.replaceSummary(initial.id, four.version, null)).snapshot
                assertEquals(5L, five.version.revision)
                assertEquals(listOf("turn-1", "turn-2"), store.load(initial.id)!!.turns.map { it.id.value })
                assertNull(store.load(initial.id)!!.summary)
            }
        }

    @Test
    fun sqlFailureAfterVersionUpdateRollsBackEveryChangeAndHidesDiagnostics() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.driver.execute(
                    null,
                    "CREATE TRIGGER fail_turn BEFORE INSERT ON chat_turn BEGIN SELECT RAISE(ABORT, 'private SQL diagnostic'); END",
                    0,
                )
                val failure = assertFailsWith<SessionStorageException> { opened.store.append(initial.id, initial.version, turn(1)) }
                assertEquals(SessionStorageFailureReason.IO, failure.reason)
                assertNull(failure.cause)
                assertFalse(failure.toString().contains("private"))
                val unchanged = opened.store.load(initial.id)!!
                assertEquals(initial.version, unchanged.version)
                assertTrue(unchanged.turns.isEmpty())
                opened.driver.execute(null, "DROP TRIGGER fail_turn", 0)
                assertIs<SessionWriteResult.Applied>(opened.store.append(initial.id, initial.version, turn(1)))
            }
        }

    @Test
    fun cancellationObservedAfterInsertRollsBackBeforeCommit() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                val cancelled = Job()
                val driver =
                    object : SqlDriver by opened.driver {
                        override fun execute(
                            identifier: Int?,
                            sql: String,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<Long> {
                            val result = opened.driver.execute(identifier, sql, parameters, binders)
                            if (sql.contains("INSERT INTO chat_turn")) cancelled.cancel()
                            return result
                        }
                    }
                val store = SqlDelightSessionStore(driver)
                try {
                    assertFailsWith<CancellationException> {
                        withContext(cancelled) { store.append(initial.id, initial.version, turn(1)) }
                    }
                    assertEquals(initial.version, opened.store.load(initial.id)!!.version)
                    assertTrue(
                        opened.store
                            .load(initial.id)!!
                            .turns
                            .isEmpty(),
                    )
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun failedSummaryReplacementKeepsItsOldVersionAndMemory() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                val one = assertIs<SessionWriteResult.Applied>(opened.store.append(initial.id, initial.version, turn(1))).snapshot
                val old = summary(one)
                val two = assertIs<SessionWriteResult.Applied>(opened.store.replaceSummary(initial.id, one.version, old)).snapshot
                opened.driver.execute(
                    null,
                    "CREATE TRIGGER fail_summary BEFORE INSERT ON chat_summary BEGIN SELECT RAISE(ABORT, 'private memory'); END",
                    0,
                )
                assertEquals(
                    SessionStorageFailureReason.IO,
                    assertFailsWith<SessionStorageException> { opened.store.replaceSummary(initial.id, two.version, summary(two)) }.reason,
                )
                val loaded = opened.store.load(initial.id)!!
                assertEquals(two.version, loaded.version)
                assertEquals(old.text, loaded.summary!!.text)
                assertEquals(old.sourceVersion, loaded.summary!!.sourceVersion)
            }
        }

    @Test
    fun invalidApplicationMutationDoesNotChangeCommittedState() =
        runTest {
            withFile { file ->
                val store = file.open().store
                val initial = initial()
                store.create(initial)
                assertFailsWith<IllegalArgumentException> { store.append(initial.id, initial.version, turn(2)) }
                val withTurn = initial.appending(turn(1))
                assertFailsWith<IllegalArgumentException> { store.create(withTurn) }
                assertEquals(initial.version, store.load(initial.id)!!.version)
                assertTrue(store.load(initial.id)!!.turns.isEmpty())
            }
        }

    @Test
    fun revisionExhaustionIsAnExpectedLimitAndPreservesState() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.driver.execute(null, "UPDATE chat_session SET revision = 9223372036854775807", 0)
                val expected = initial.version.copy(revision = Long.MAX_VALUE)
                assertEquals(
                    SessionStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<SessionStorageException> { opened.store.append(initial.id, expected, turn(1)) }.reason,
                )
                assertEquals(expected, opened.store.load(initial.id)!!.version)
            }
        }

    @Test
    fun corruptRowsAndSummaryDigestsNeverBecomeValidSnapshots() =
        runTest {
            for (sql in listOf(
                "UPDATE chat_turn SET provider_location = 'not-a-location'",
                "UPDATE chat_turn SET attempt_number = 2147483648",
                "UPDATE chat_turn SET input_tokens = -1",
                "UPDATE chat_turn SET input_tokens = 'invalid-integer'",
                "UPDATE chat_turn SET user_text = CAST(X'00' AS TEXT)",
            )) {
                withFile { file ->
                    val opened = file.open()
                    val initial = initial()
                    opened.store.create(initial)
                    opened.store.append(initial.id, initial.version, turn(1))
                    opened.driver.execute(null, sql, 0)
                    val failure = assertFailsWith<SessionStorageException> { opened.store.load(initial.id) }
                    assertEquals(SessionStorageFailureReason.CORRUPT, failure.reason)
                    assertNull(failure.cause)
                }
            }
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                val one = assertIs<SessionWriteResult.Applied>(opened.store.append(initial.id, initial.version, turn(1))).snapshot
                opened.store.replaceSummary(initial.id, one.version, summary(one))
                opened.driver.execute(
                    null,
                    "UPDATE chat_summary SET source_digest = '0000000000000000000000000000000000000000000000000000000000000000'",
                    0,
                )
                assertEquals(
                    SessionStorageFailureReason.CORRUPT,
                    assertFailsWith<SessionStorageException> { opened.store.load(initial.id) }.reason,
                )
            }
        }

    @Test
    fun malformedStoredUtf8IsRejectedBeforePlatformStringReplacement() =
        runTest {
            val mutations =
                listOf(
                    "UPDATE chat_session SET instructions = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_session SET generation = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_turn SET user_text = CAST(X'EDA080' AS TEXT)",
                    "UPDATE chat_turn SET assistant_text = CAST(X'C080' AS TEXT)",
                    "UPDATE chat_turn SET turn_id = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_turn SET request_id = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_turn SET provider_id = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_turn SET provider_location = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_summary SET text = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_summary SET source_generation = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_summary SET source_digest = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_summary SET provider_id = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_summary SET provider_location = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_summary SET summarizer_version = CAST(X'FF' AS TEXT)",
                    "UPDATE chat_summary SET previous_generation = CAST(X'FF' AS TEXT), previous_revision = 0",
                )
            for (sql in mutations) {
                withFile { file ->
                    val opened = file.open()
                    val initial = initial()
                    opened.store.create(initial)
                    val one = assertIs<SessionWriteResult.Applied>(opened.store.append(initial.id, initial.version, turn(1))).snapshot
                    if (sql.startsWith("UPDATE chat_summary")) opened.store.replaceSummary(initial.id, one.version, summary(one))
                    opened.driver.execute(null, sql, 0)
                    val failure = assertFailsWith<SessionStorageException> { opened.store.load(initial.id) }
                    assertEquals(SessionStorageFailureReason.CORRUPT, failure.reason)
                    assertNull(failure.cause)
                }
            }
        }

    @Test
    fun fractionalAndOverflowingNumericMetadataCannotBeTruncatedIntoValidModels() =
        runTest {
            val mutations =
                listOf(
                    "UPDATE chat_session SET revision = 1.5",
                    "UPDATE chat_session SET revision = 9223372036854775808",
                    "UPDATE chat_turn SET sequence = 1.5",
                    "UPDATE chat_turn SET attempt_number = 1.5",
                    "UPDATE chat_turn SET attempt_number = 2147483648",
                    "UPDATE chat_turn SET input_tokens = 0.5",
                    "UPDATE chat_turn SET input_tokens = 2147483648",
                    "UPDATE chat_turn SET output_tokens = 1.5",
                    "UPDATE chat_turn SET output_tokens = 2147483648",
                    "UPDATE chat_summary SET covered_through = 1.5",
                    "UPDATE chat_summary SET source_revision = 0.5",
                    "UPDATE chat_summary SET previous_generation = 'generation-one', previous_revision = 0.5",
                )
            for (sql in mutations) {
                withFile { file ->
                    val opened = file.open()
                    val initial = initial()
                    opened.store.create(initial)
                    val one = assertIs<SessionWriteResult.Applied>(opened.store.append(initial.id, initial.version, turn(1))).snapshot
                    if (sql.startsWith("UPDATE chat_summary")) opened.store.replaceSummary(initial.id, one.version, summary(one))
                    opened.driver.execute(null, sql, 0)
                    assertEquals(
                        SessionStorageFailureReason.CORRUPT,
                        assertFailsWith<SessionStorageException> { opened.store.load(initial.id) }.reason,
                    )
                }
            }
        }

    @Test
    fun conflictVersionReadsRejectMalformedGenerationBytes() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.driver.execute(null, "UPDATE chat_session SET generation = CAST(X'FF' AS TEXT)", 0)
                assertEquals(
                    SessionStorageFailureReason.CORRUPT,
                    assertFailsWith<SessionStorageException> { opened.store.append(initial.id, initial.version, turn(1)) }.reason,
                )
            }
        }

    @Test
    fun preflightRejectsOversizedRowsBeforeHydratingTheirContent() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.store.append(initial.id, initial.version, turn(1))
                opened.driver.execute(null, "UPDATE chat_turn SET assistant_text = CAST(zeroblob(786433) AS TEXT)", 0)
                assertEquals(
                    SessionStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<SessionStorageException> { opened.store.load(initial.id) }.reason,
                )
            }
        }

    @Test
    fun preflightRejectsTotalContentBeyondThirtyTwoMebibytes() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.store.append(initial.id, initial.version, turn(1))
                opened.driver.execute(null, "UPDATE chat_turn SET assistant_text = CAST(zeroblob(33554433) AS TEXT)", 0)
                assertEquals(
                    SessionStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<SessionStorageException> { opened.store.load(initial.id) }.reason,
                )
            }
        }

    @Test
    fun exactUtf16DomainLimitsAreCheckedAfterTheBoundedBytePreflight() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial()
                opened.store.create(initial)
                opened.store.append(initial.id, initial.version, turn(1))
                opened.driver.execute(null, "UPDATE chat_turn SET assistant_text = ?", 1) {
                    bindString(0, "😀".repeat(131_073))
                }
                assertEquals(
                    SessionStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<SessionStorageException> { opened.store.load(initial.id) }.reason,
                )
            }
        }

    @Test
    fun turnLimitIsCheckedBeforeReadingOrAppendingBeyondTenThousand() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial(instructions = "")
                opened.store.create(initial)
                file.seedTurns(10_000)
                val full = opened.store.load(initial.id)!!
                assertEquals(10_000, full.turns.size)
                assertEquals(
                    SessionStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<SessionStorageException> {
                        opened.store.append(initial.id, full.version, turn(1))
                    }.reason,
                )
                // A separate invalid row demonstrates bounded preflight even if constraints were bypassed.
                DriverManager.getConnection(file.url).use { connection ->
                    connection.createStatement().use { it.execute("PRAGMA ignore_check_constraints = ON") }
                    connection.createStatement().use {
                        it.execute("INSERT INTO chat_turn VALUES ('session','overflow',10001,'u','a','r','local','ON_DEVICE',1,NULL,NULL)")
                    }
                }
                var fullScanRequested = false
                val guardedDriver =
                    object : SqlDriver by opened.driver {
                        override fun <R> executeQuery(
                            identifier: Int?,
                            sql: String,
                            mapper: (SqlCursor) -> QueryResult<R>,
                            parameters: Int,
                            binders: (SqlPreparedStatement.() -> Unit)?,
                        ): QueryResult<R> {
                            if (sql.contains("sum(length(CAST(user_text AS BLOB))")) fullScanRequested = true
                            return opened.driver.executeQuery(identifier, sql, mapper, parameters, binders)
                        }
                    }
                val guardedStore = SqlDelightSessionStore(guardedDriver)
                try {
                    assertEquals(
                        SessionStorageFailureReason.LIMIT_EXCEEDED,
                        assertFailsWith<SessionStorageException> { guardedStore.load(initial.id) }.reason,
                    )
                    assertFalse(fullScanRequested)
                } finally {
                    guardedStore.close()
                }
            }
        }

    @Test
    fun sourceCharacterLimitIsEnforcedWithoutPartiallyAppending() =
        runTest {
            withFile { file ->
                val opened = file.open()
                val initial = initial(instructions = "")
                opened.store.create(initial)
                file.seedTurns(32, "u".repeat(65_536), "a".repeat(196_608))
                val full = opened.store.load(initial.id)!!
                assertEquals(32, full.turns.size)
                assertEquals(
                    SessionStorageFailureReason.LIMIT_EXCEEDED,
                    assertFailsWith<SessionStorageException> {
                        opened.store.append(initial.id, full.version, turn(33))
                    }.reason,
                )
                assertEquals(full.version, opened.store.load(initial.id)!!.version)
            }
        }

    @Test
    fun closeRespectsInjectedDriverOwnershipAndClosedStoreFailures() =
        runTest {
            withFile { file ->
                val borrowed = file.open()
                borrowed.store.close()
                borrowed.store.close()
                assertEquals(
                    SessionStorageFailureReason.CLOSED,
                    assertFailsWith<SessionStorageException> {
                        borrowed.store.load(SessionId("session"))
                    }.reason,
                )
                borrowed.driver.execute(null, "CREATE TABLE still_open (value INTEGER)", 0)
                val owned = file.open(ownsDriver = true)
                owned.store.close()
                owned.store.close()
                assertEquals(
                    SessionStorageFailureReason.CLOSED,
                    assertFailsWith<SessionStorageException> { owned.store.create(initial()) }.reason,
                )
            }
        }

    @Test
    fun ownedDriverCloseIsCalledOnceAndBorrowedDriverIsNeverClosed() =
        runTest {
            withFile { file ->
                val opened = file.open()
                for (ownsDriver in listOf(false, true)) {
                    var closes = 0
                    val counted =
                        object : SqlDriver by opened.driver {
                            override fun close() {
                                closes++
                            }
                        }
                    val store = SqlDelightSessionStore(counted, ownsDriver)
                    store.close()
                    store.close()
                    assertEquals(if (ownsDriver) 1 else 0, closes)
                }
            }
        }

    private fun initial(
        generation: String = "generation-one",
        instructions: String = "instructions 😀",
    ): SessionSnapshot = SessionSnapshot(SessionId("session"), SessionVersion(generation, 0), instructions)

    private fun turn(
        sequence: Long,
        id: String = "turn-$sequence",
    ): ChatTurn =
        ChatTurn(
            ChatTurnId(id),
            sequence,
            "user 😀 $sequence",
            "assistant café $sequence",
            InferenceAttempt("request-$sequence", 2, local),
            11,
            7,
        )

    private fun summary(
        snapshot: SessionSnapshot,
        previous: SessionVersion? = null,
    ): SessionSummary =
        SessionSummary(
            "memory 😀 ${snapshot.version.revision}",
            snapshot.turns.size.toLong(),
            snapshot.version,
            sessionSourceDigest(snapshot.id, snapshot.version.generation, snapshot.turns, snapshot.turns.size.toLong()),
            local,
            "summarizer-v1",
            previous,
        )

    private suspend fun withFile(block: suspend (DatabaseFile) -> Unit) {
        val directory = Files.createTempDirectory("ondevice-session-store")
        val file = DatabaseFile(directory.resolve("sessions.db"))
        try {
            block(file)
        } finally {
            file.opened.forEach { it.close() }
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    private class Opened(
        val driver: SqlDriver,
        val store: SqlDelightSessionStore,
    ) {
        private var closed = false

        suspend fun close() {
            if (!closed) {
                store.close()
                driver.close()
                closed = true
            }
        }
    }

    private class DatabaseFile(
        path: Path,
    ) {
        val url = "jdbc:sqlite:$path"
        val opened = mutableListOf<Opened>()

        fun open(ownsDriver: Boolean = false): Opened {
            val properties = Properties().apply { setProperty("busy_timeout", "5000") }
            val driver = JdbcSqliteDriver(url, properties, SqlDelightSessionStore.schema)
            return Opened(driver, SqlDelightSessionStore(driver, ownsDriver)).also { opened += it }
        }

        fun seedTurns(
            count: Int,
            user: String = "u",
            assistant: String = "a",
        ) {
            DriverManager.getConnection(url).use { connection ->
                connection.autoCommit = false
                val insert = "INSERT INTO chat_turn VALUES ('session',?,?,?,?,'r','local','ON_DEVICE',1,NULL,NULL)"
                connection.prepareStatement(insert).use { statement ->
                    repeat(count) {
                        statement.setString(1, "seed-${it + 1}")
                        statement.setLong(2, it.toLong() + 1)
                        statement.setString(3, user)
                        statement.setString(4, assistant)
                        statement.addBatch()
                    }
                    statement.executeBatch()
                }
                connection.createStatement().use { it.executeUpdate("UPDATE chat_session SET revision = $count") }
                connection.commit()
            }
        }
    }

    private val local = ProviderDescriptor(ProviderId("local"), ExecutionLocation.ON_DEVICE)
}
