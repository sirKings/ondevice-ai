@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ondevice.ai.sessions

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceAttempt
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SessionModelStoreTest {
    @Test
    fun identifiersAndVersionsRejectInvalidUnicodeNulAndBounds() {
        for (invalid in listOf("", " ", "\u0000", "\uD800", "\uDC00", "x".repeat(129))) {
            assertFailsWith<IllegalArgumentException> { SessionId(invalid) }
            assertFailsWith<IllegalArgumentException> { ChatTurnId(invalid) }
            assertFailsWith<IllegalArgumentException> { SessionVersion(invalid, 0) }
        }
        assertFailsWith<IllegalArgumentException> { SessionVersion("generation", -1) }
        assertEquals("🙂", SessionId("🙂").value)
        assertEquals(128, SessionId("x".repeat(128)).value.length)
        assertEquals(Long.MAX_VALUE, SessionVersion("generation", Long.MAX_VALUE).revision)
    }

    @Test
    fun turnTextSequenceAndUsageBoundsAreValidated() {
        for (sequence in listOf(0L, 10_001L)) assertFailsWith<IllegalArgumentException> { turn(sequence = sequence) }
        for (user in listOf("", " \t", "\u0000", "\uD800", "x".repeat(65_537))) {
            assertFailsWith<IllegalArgumentException> { turn(user = user) }
        }
        for (assistant in listOf("\u0000", "\uDC00", "x".repeat(262_145))) {
            assertFailsWith<IllegalArgumentException> { turn(assistant = assistant) }
        }
        assertFailsWith<IllegalArgumentException> { turn(inputTokens = -1) }
        assertFailsWith<IllegalArgumentException> { turn(outputTokens = -1) }
        val boundary = turn(user = "x".repeat(65_536), assistant = "x".repeat(262_144), inputTokens = 0, outputTokens = Int.MAX_VALUE)
        assertEquals(65_536, boundary.userText.length)
        assertEquals(262_144, boundary.assistantText.length)
        assertEquals("", turn(assistant = "").assistantText)
        assertEquals("🙂", turn(user = "🙂").userText)
    }

    @Test
    fun persistedProviderAndRequestIdentitiesAreBounded() {
        for (identity in listOf("x".repeat(257), "\u0000", "\uD800")) {
            assertFailsWith<IllegalArgumentException> { turn(attempt = InferenceAttempt(identity, 1, local)) }
            assertFailsWith<IllegalArgumentException> {
                turn(attempt = InferenceAttempt("request", 1, ProviderDescriptor(ProviderId(identity), ExecutionLocation.ON_DEVICE)))
            }
        }
    }

    @Test
    fun snapshotsCopyTurnListsAndRequireConsecutiveUniqueSourceTurns() {
        val turns = mutableListOf(turn())
        val snapshot = snapshot(turns)
        turns.clear()
        assertEquals(1, snapshot.turns.size)
        assertFailsWith<IllegalArgumentException> { snapshot(listOf(turn(sequence = 2))) }
        assertFailsWith<IllegalArgumentException> { snapshot(listOf(turn(), turn(sequence = 2, id = "turn-1"))) }
        assertFailsWith<IllegalArgumentException> { SessionSnapshot(id, SessionVersion("generation", 0), "", listOf(turn())) }
        assertFailsWith<IllegalArgumentException> { snapshot(List(10_001) { turn() }) }
    }

    @Test
    fun instructionAndCanonicalCharacterLimitsAreExact() {
        assertEquals(32_768, snapshot(instructions = "x".repeat(32_768)).instructions.length)
        for (instructions in listOf("\u0000", "\uD800", "x".repeat(32_769))) {
            assertFailsWith<IllegalArgumentException> { snapshot(instructions = instructions) }
        }
        val assistant = "x".repeat(262_143)
        val turns = List(32) { turn(sequence = it + 1L, assistant = assistant) }
        val exact = snapshot(turns)
        assertEquals(8_388_608L, exact.turns.sumOf { it.userText.length.toLong() + it.assistantText.length })
        assertFailsWith<IllegalArgumentException> { snapshot(turns, instructions = "x") }
    }

    @Test
    fun appendAndSummaryMutationsProduceNewVersionsWithoutChangingSources() {
        val original = snapshot(listOf(turn()))
        val appended = original.appending(turn(sequence = 2))
        assertEquals(1, original.turns.size)
        assertEquals(2, appended.turns.size)
        assertEquals(original.version.revision + 1, appended.version.revision)
        val replacement = summary(appended)
        val summarized = appended.withSummary(replacement)
        assertSame(replacement, summarized.summary)
        assertEquals(appended.version.revision + 1, summarized.version.revision)
        assertEquals(appended.turns, summarized.turns)
        assertNull(appended.summary)
        val cleared = summarized.withSummary(null)
        assertNull(cleared.summary)
        assertEquals(summarized.version.revision + 1, cleared.version.revision)
        assertEquals(summarized.turns, cleared.turns)
    }

    @Test
    fun revisionOverflowCannotMutateSnapshots() {
        val snapshot = snapshot(version = SessionVersion("generation", Long.MAX_VALUE))
        assertFailsWith<IllegalArgumentException> { snapshot.appending(turn()) }
        assertFailsWith<IllegalArgumentException> { snapshot.withSummary(null) }
    }

    @Test
    fun summaryDomainRejectsInvalidTextCoverageDigestProviderAndLineage() {
        val source = snapshot(listOf(turn()))
        for (text in listOf("", " ", "\u0000", "\uD800", "x".repeat(32_769))) {
            assertFailsWith<IllegalArgumentException> { summary(source, text = text) }
        }
        for (coverage in listOf(0L, 10_001L)) {
            assertFailsWith<IllegalArgumentException> { summary(source, coverage = coverage, digest = "0".repeat(64)) }
        }
        for (digest in listOf("", "0".repeat(63), "A".repeat(64), "z".repeat(64))) {
            assertFailsWith<IllegalArgumentException> { summary(source, digest = digest) }
        }
        assertFailsWith<IllegalArgumentException> {
            summary(
                source,
                provider = ProviderDescriptor(ProviderId("remote"), ExecutionLocation.REMOTE),
            )
        }
        assertFailsWith<IllegalArgumentException> { summary(source, summarizer = "") }
        for (previous in listOf(
            source.version,
            source.version.copy(revision = source.version.revision + 1),
            SessionVersion("other-generation", 0),
        )) {
            assertFailsWith<IllegalArgumentException> { summary(source, previous = previous) }
        }
        assertEquals(32_768, summary(source, text = "x".repeat(32_768), previous = source.version.copy(revision = 0)).text.length)
    }

    @Test
    fun snapshotRejectsMissingMismatchedOrTamperedSummarySources() {
        val source = snapshot(listOf(turn()))
        val valid = summary(source)
        assertFailsWith<IllegalArgumentException> { SessionSnapshot(id, source.version, "", source.turns, valid) }
        assertFailsWith<IllegalArgumentException> { SessionSnapshot(id, SessionVersion("other", 2), "", source.turns, valid) }
        assertFailsWith<IllegalArgumentException> { SessionSnapshot(id, source.version.copy(revision = 2), "", emptyList(), valid) }
        assertFailsWith<IllegalArgumentException> { source.withSummary(summary(source, digest = "0".repeat(64))) }
        assertFailsWith<IllegalArgumentException> {
            SessionSnapshot(id, source.version.copy(revision = 2), "", listOf(turn(assistant = "tampered")), valid)
        }
    }

    @Test
    fun summaryReplacementRequiresExactSourceVersionAndMonotoneCoverage() {
        val source = snapshot(listOf(turn(), turn(sequence = 2)))
        val first = source.withSummary(summary(source, coverage = 2))
        assertFailsWith<IllegalArgumentException> { first.withSummary(summary(source, coverage = 2)) }
        assertFailsWith<IllegalArgumentException> { first.withSummary(summary(first, coverage = 1)) }
        val next = first.withSummary(summary(first, coverage = 2, previous = source.version))
        assertEquals(first.version, next.summary?.sourceVersion)
        assertEquals(source.version, next.summary?.previousSummarySourceVersion)
    }

    @Test
    fun prefixDigestIsStableAcrossAppendsSummaryWritesAndClears() {
        val source = snapshot(listOf(turn(), turn(sequence = 2)))
        val digest = sessionSourceDigest(id, source.version.generation, source.turns, 1)
        val summarized = source.withSummary(summary(source, coverage = 1))
        val appended = summarized.appending(turn(sequence = 3))
        val cleared = appended.withSummary(null)
        for (candidate in listOf(summarized, appended, cleared)) {
            assertEquals(digest, sessionSourceDigest(id, candidate.version.generation, candidate.turns, 1))
        }
        assertEquals(digest, summarized.summary?.sourceDigest)
    }

    @Test
    fun digestLengthPrefixesPreventAmbiguousConcatenationAndBindIdentity() {
        val a = listOf(turn(user = "ab", assistant = "c"))
        val b = listOf(turn(user = "a", assistant = "bc"))
        val first = sessionSourceDigest(id, "generation", a, 1)
        assertNotEquals(first, sessionSourceDigest(id, "generation", b, 1))
        assertNotEquals(first, sessionSourceDigest(SessionId("other"), "generation", a, 1))
        assertNotEquals(first, sessionSourceDigest(id, "other-generation", a, 1))
        assertNotEquals(first, sessionSourceDigest(id, "generation", listOf(turn(id = "different-turn", user = "ab", assistant = "c")), 1))
        assertNotEquals(sessionSourceDigest(SessionId("a"), "bc", a, 1), sessionSourceDigest(SessionId("ab"), "c", a, 1))
        assertTrue(first.length == 64 && first.all { it in '0'..'9' || it in 'a'..'f' })
        assertFailsWith<IllegalArgumentException> { sessionSourceDigest(id, "generation", a, 0) }
        assertFailsWith<IllegalArgumentException> { sessionSourceDigest(id, "generation", a, 2) }
    }

    @Test
    fun memoryStoreCreatesLoadsAndReportsConflicts() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            assertNull(store.load(id))
            val initial = snapshot()
            assertSame(initial, assertIs<SessionWriteResult.Applied>(store.create(initial)).snapshot)
            assertSame(initial, store.load(id))
            assertEquals(
                initial.version,
                assertIs<SessionWriteResult.Conflict>(store.create(snapshot(version = SessionVersion("fresh", 0)))).currentVersion,
            )
            assertFailsWith<IllegalArgumentException> { store.create(snapshot(listOf(turn()))) }
        }

    @Test
    fun memoryStoreAppendIsAtomicAndStaleCasLeavesTheWinnerIntact() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            val initial = snapshot()
            store.create(initial)
            val written = assertIs<SessionWriteResult.Applied>(store.append(id, initial.version, turn())).snapshot
            assertEquals(1L, written.version.revision)
            val conflict = assertIs<SessionWriteResult.Conflict>(store.append(id, initial.version, turn(id = "loser")))
            assertEquals(written.version, conflict.currentVersion)
            assertSame(written, store.load(id))
            assertFailsWith<IllegalArgumentException> { store.append(id, written.version, turn(sequence = 3)) }
            assertSame(written, store.load(id))
        }

    @Test
    fun twoCallersSharingOneStoreCannotBothCommitTheSameVersion() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            val firstCaller: SessionStore = store
            val secondCaller: SessionStore = store
            val initial = snapshot()
            store.create(initial)
            val a = async { firstCaller.append(id, initial.version, turn(id = "a")) }
            val b = async { secondCaller.append(id, initial.version, turn(id = "b")) }
            val results = listOf(a.await(), b.await())
            assertEquals(1, results.count { it is SessionWriteResult.Applied })
            assertEquals(1, results.count { it is SessionWriteResult.Conflict })
            assertEquals(1, store.load(id)?.turns?.size)
            assertEquals(1L, store.load(id)?.version?.revision)
        }

    @Test
    fun separatelyConstructedMemoryStoresAreIsolated() =
        runTest {
            val a = MemorySessionStore(StandardTestDispatcher(testScheduler))
            val b = MemorySessionStore(StandardTestDispatcher(testScheduler))
            a.create(snapshot())
            assertNull(b.load(id))
            b.create(snapshot(version = SessionVersion("second", 0)))
            assertNotEquals(a.load(id)?.version, b.load(id)?.version)
        }

    @Test
    fun summaryCasAndClearIncrementExactlyOnceAndKeepCanonicalTurns() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            val initial = snapshot()
            store.create(initial)
            val source = assertIs<SessionWriteResult.Applied>(store.append(id, initial.version, turn())).snapshot
            val replacement = summary(source)
            val installed = assertIs<SessionWriteResult.Applied>(store.replaceSummary(id, source.version, replacement)).snapshot
            assertSame(replacement, installed.summary)
            assertEquals(source.version.revision + 1, installed.version.revision)
            assertIs<SessionWriteResult.Conflict>(store.replaceSummary(id, source.version, null))
            val cleared = assertIs<SessionWriteResult.Applied>(store.replaceSummary(id, installed.version, null)).snapshot
            assertNull(cleared.summary)
            assertEquals(installed.version.revision + 1, cleared.version.revision)
            assertEquals(source.turns, cleared.turns)
        }

    @Test
    fun deletionAndRecreationUseGenerationToPreventVersionAba() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            val old = snapshot()
            store.create(old)
            assertEquals(SessionDeleteResult.Conflict(old.version), store.delete(id, SessionVersion("wrong", 0)))
            assertSame(SessionDeleteResult.Deleted, store.delete(id, old.version))
            assertNull(store.load(id))
            val fresh = snapshot(version = SessionVersion("fresh-generation", 0))
            store.create(fresh)
            assertEquals(fresh.version, assertIs<SessionWriteResult.Conflict>(store.append(id, old.version, turn())).currentVersion)
            assertEquals(fresh.version, assertIs<SessionWriteResult.Conflict>(store.replaceSummary(id, old.version, null)).currentVersion)
            assertEquals(fresh.version, assertIs<SessionDeleteResult.Conflict>(store.delete(id, old.version)).currentVersion)
            assertSame(fresh, store.load(id))
        }

    @Test
    fun missingRecordsProduceNullVersionConflicts() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            val version = SessionVersion("generation", 0)
            assertNull(assertIs<SessionWriteResult.Conflict>(store.append(id, version, turn())).currentVersion)
            assertNull(assertIs<SessionWriteResult.Conflict>(store.replaceSummary(id, version, null)).currentVersion)
            assertNull(assertIs<SessionDeleteResult.Conflict>(store.delete(id, version)).currentVersion)
        }

    @Test
    fun cancellationBeforeEveryMutationLeavesPreviouslyCommittedStateIntact() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            val initial = snapshot()
            store.create(initial)
            val mutations: List<suspend () -> Unit> =
                listOf(
                    {
                        store.create(SessionSnapshot(SessionId("new"), SessionVersion("new-generation", 0), ""))
                    },
                    {
                        store.append(id, initial.version, turn())
                    },
                    {
                        store.replaceSummary(id, initial.version, null)
                    },
                    {
                        store.delete(id, initial.version)
                    },
                )
            for (mutation in mutations) {
                val work =
                    async {
                        currentCoroutineContext().cancel()
                        mutation()
                    }
                assertFailsWith<CancellationException> { work.await() }
                assertSame(initial, store.load(id))
                assertNull(store.load(SessionId("new")))
            }
        }

    @Test
    fun appendBeyondCanonicalCharacterLimitReportsTypedFailureWithoutCommit() =
        runTest {
            val store = MemorySessionStore(StandardTestDispatcher(testScheduler))
            var current = snapshot()
            store.create(current)
            val assistant = "x".repeat(262_143)
            repeat(32) {
                current =
                    assertIs<SessionWriteResult.Applied>(
                        store.append(id, current.version, turn(sequence = it + 1L, assistant = assistant)),
                    ).snapshot
            }
            val failure =
                assertFailsWith<SessionStorageException> { store.append(id, current.version, turn(sequence = 33, assistant = "")) }
            assertEquals(SessionStorageFailureReason.LIMIT_EXCEEDED, failure.reason)
            assertSame(current, store.load(id))
        }

    private fun snapshot(
        turns: List<ChatTurn> = emptyList(),
        instructions: String = "",
        version: SessionVersion = SessionVersion("generation", turns.size.toLong()),
    ): SessionSnapshot = SessionSnapshot(id, version, instructions, turns)

    private fun turn(
        sequence: Long = 1,
        id: String = "turn-$sequence",
        user: String = "u",
        assistant: String = "assistant",
        attempt: InferenceAttempt = InferenceAttempt("request-$sequence", 1, local),
        inputTokens: Int? = null,
        outputTokens: Int? = null,
    ): ChatTurn = ChatTurn(ChatTurnId(id), sequence, user, assistant, attempt, inputTokens, outputTokens)

    private fun summary(
        source: SessionSnapshot,
        coverage: Long = 1,
        text: String = "summary",
        digest: String = sessionSourceDigest(source.id, source.version.generation, source.turns, coverage),
        provider: ProviderDescriptor = local,
        summarizer: String = "test",
        previous: SessionVersion? = null,
    ): SessionSummary = SessionSummary(text, coverage, source.version, digest, provider, summarizer, previous)

    private companion object {
        val id = SessionId("session")
        val local = ProviderDescriptor(ProviderId("local"), ExecutionLocation.ON_DEVICE)
    }
}
