package dev.ondevice.ai.sample

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.sqldelight.SqlDelightVectorStore
import dev.ondevice.ai.sessions.ChatEvent
import dev.ondevice.ai.sessions.sqldelight.SqlDelightSessionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Two real-runtime invocations with an owned-host force-stop between them. The activity rule only
 * supplies a visible test window; its UI/controller stores are separate from these persistent stores.
 * UI lifecycle acceptance is deliberately a separate case.
 */
@RunWith(AndroidJUnit4::class)
class SampleProcessRecoveryAcceptanceTest {
    @get:Rule
    val foregroundActivity = ActivityScenarioRule(AdvancedExamplesActivity::class.java)

    @Test(timeout = 360_000)
    fun seedRealConversationAndIndexBeforeProcessStop() =
        phase("recovery-seed") { harness, report ->
            val directory = reportDirectory(harness.app)
            // A failed fresh seed must never leave a receipt from an earlier successful pair.
            for (name in listOf(ORACLE_NAME, "recovery-resume.json")) {
                AtomicFile(File(directory, name)).delete()
            }
            val attempt = UUID.randomUUID().toString()
            report.bind(attempt, Process.myPid(), PROCESS_NONCE_SHA256)
            harness.prepareModels()
            harness.action { selectBackend(TextBackend.DOWNLOADED) }
            harness.action { clearHistory() }
            harness.action { addExampleNotes() }
            if (harness.snapshot().notes.none { it.title == AUTHORED_NOTE_TITLE && it.text == AUTHORED_NOTE_TEXT }) {
                harness.action { saveNote(AUTHORED_NOTE_TITLE, AUTHORED_NOTE_TEXT) }
            }
            val notes = harness.snapshot().notes
            assertTrue(notes.any { it.title == AUTHORED_NOTE_TITLE && it.text == AUTHORED_NOTE_TEXT })
            assertTrue(notes.map { it.id }.containsAll(EXAMPLE_IDS))
            assertTrue(notes.size in 5..32)

            report.put("loadTextMillis", harness.action { loadTextModel() })
            report.put("loadSearchMillis", harness.action { loadSearchModel() })
            val loaded = harness.snapshot().models
            assertTrue(loaded.textLoaded && loaded.searchLoaded)
            report.put("generationMillis", harness.action(GENERATION_TIMEOUT) { completeChat(SEED_PROMPT) })
            val completed = harness.snapshot()
            assertCompletePair(completed.messages, SEED_PROMPT)
            assertFalse(completed.summaryPresent)
            val savedSession = sessionProof(harness.app)
            assertEquals(1, savedSession.turnCount)

            // Cancel this collector synchronously on its first real preview, then join native cleanup.
            // A completed turn winning the race fails the unchanged-canonical-state assertion below.
            val previewCharacters = cancelOnRealPreview(harness.runtime)
            assertEquals(historySha256(completed.messages), historySha256(harness.snapshot().messages))
            assertEquals(savedSession, sessionProof(harness.app))
            report.put("partialPreviewCharacters", previewCharacters)
            report.put("partialTurnDiscarded", true)

            report.put("indexMillis", harness.action { indexNotes() })
            assertBicycleFirst(harness.runtime.search(SEARCH_QUERY))
            val savedIndex = indexProof(harness.app)
            assertEquals(notes.size, savedIndex.documentCount)
            assertTrue(savedIndex.chunkCount >= notes.size)
            assertEquals(384, savedIndex.dimensions)
            val snapshot = harness.snapshot()
            val oracle =
                RecoveryOracle(
                    attempt = attempt,
                    seedProcessId = Process.myPid(),
                    seedProcessNonceSha256 = PROCESS_NONCE_SHA256,
                    catalogSha256 = catalogSha256(harness.app),
                    historySha256 = historySha256(snapshot.messages),
                    notesSha256 = notesSha256(snapshot.notes),
                    notesFileSha256 = noteFileSha256(harness.app),
                    messageCount = snapshot.messages.size,
                    noteCount = snapshot.notes.size,
                    session = savedSession,
                    index = savedIndex,
                )
            writeAtomic(File(directory, ORACLE_NAME), Json.encodeToString(oracle))
            assertEquals(oracle, readOracle(harness.app))
            report.put("completeHistoryPersisted", true)
            report.put("notesPersisted", true)
            report.put("indexPersisted", true)
            report.proof(oracle)
        }

    @Test(timeout = 360_000)
    fun resumeRealConversationAndIndexInNewProcess() =
        phase("recovery-resume") { harness, report ->
            val oracle = readOracle(harness.app)
            report.bind(oracle.attempt, oracle.seedProcessId, oracle.seedProcessNonceSha256)
            assertTrue(oracle.seedProcessId != Process.myPid(), "Recovery requires a different host process ID.")
            assertTrue(oracle.seedProcessNonceSha256 != PROCESS_NONCE_SHA256, "Recovery requires a newly initialized process nonce.")
            assertEquals(catalogSha256(harness.app), oracle.catalogSha256)
            report.put("newProcessObserved", true)
            val initialModels = harness.snapshot().models
            assertFalse(initialModels.textLoaded)
            assertFalse(initialModels.searchLoaded)
            assertEquals(0L, initialModels.reservedBytes)
            report.put("modelsInitiallyUnloaded", true)
            // Backend selection is intentionally application state; the selected session itself persists.
            harness.action { selectBackend(TextBackend.DOWNLOADED) }
            val resumed = harness.snapshot()
            assertEquals(oracle.messageCount, resumed.messages.size)
            assertEquals(oracle.historySha256, historySha256(resumed.messages))
            assertEquals(oracle.session, sessionProof(harness.app))
            assertCompletePair(resumed.messages, SEED_PROMPT)
            assertFalse(resumed.summaryPresent)
            report.put("historyUnchanged", true)
            assertEquals(oracle.noteCount, resumed.notes.size)
            assertEquals(oracle.notesSha256, notesSha256(resumed.notes))
            assertEquals(oracle.notesFileSha256, noteFileSha256(harness.app))
            report.put("notesUnchanged", true)
            assertEquals(oracle.index, indexProof(harness.app))
            report.put("indexUnchangedBeforeSearch", true)

            report.put("loadSearchMillis", harness.action { loadSearchModel() })
            assertTrue(harness.snapshot().models.searchLoaded)
            // No indexNotes call: a newly constructed retriever must use the persisted vectors.
            var matches = emptyList<SearchMatch>()
            report.put("searchMillis", harness.action { matches = search(SEARCH_QUERY) })
            assertBicycleFirst(matches)
            assertEquals(oracle.index, indexProof(harness.app))
            report.put("noReindexPerformed", true)
            report.put("searchCompleted", true)

            report.put("loadTextMillis", harness.action { loadTextModel() })
            assertTrue(harness.snapshot().models.textLoaded)
            report.put("generationMillis", harness.action(GENERATION_TIMEOUT) { completeChat(RESUME_PROMPT) })
            val after = harness.snapshot()
            assertEquals(oracle.messageCount + 2, after.messages.size)
            assertEquals(oracle.historySha256, historySha256(after.messages.take(oracle.messageCount)))
            assertCompletePair(after.messages.takeLast(2), RESUME_PROMPT)
            val appended = sessionProof(harness.app)
            assertEquals(oracle.session.generationSha256, appended.generationSha256)
            assertEquals(oracle.session.revision + 1, appended.revision)
            assertEquals(oracle.session.turnCount + 1, appended.turnCount)
            assertEquals(oracle.index, indexProof(harness.app))
            assertEquals(oracle.notesSha256, notesSha256(after.notes))
            assertEquals(oracle.notesFileSha256, noteFileSha256(harness.app))
            report.put("subsequentRealGenerationCompleted", true)
            report.put("resumedMessageCount", after.messages.size)
            report.proof(oracle)
        }

    private fun phase(
        name: String,
        block: suspend (Harness, RecoveryReport) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(BuildConfig.TEST_HOST && instrumentation.targetContext.packageName == TEST_PACKAGE) {
            "Process recovery acceptance requires the isolated automation flavor."
        }
        val app = instrumentation.targetContext.applicationContext as SampleApplication
        val report = RecoveryReport()
        // Remove the selected old receipt even if setup fails before the test body is entered.
        val destination = File(reportDirectory(app), "$name.json")
        AtomicFile(destination).delete()
        try {
            val catalogBytes = app.assets.open("model-catalog.json").use { it.readBytes() }
            val catalog = DemoModelCatalog.fromJson(catalogBytes.decodeToString())
            report.put("catalogSha256", sha256(catalogBytes))
            report.put("modelAssetsSha256", buildJsonObject { catalog.assets.forEach { put(it.entry, it.sha256) } })
            report.put("persistenceScope", "host_process_restart")
            report.put("deviceRebootAssessed", false)
            runBlocking(Dispatchers.IO) {
                val harness = createHarness(app, catalog)
                var primaryFailure: Throwable? = null
                try {
                    block(harness, report)
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    try {
                        harness.runtime.close()
                        report.put("cleanupReservedBytes", harness.resources.reservedBytes.value)
                        check(harness.resources.reservedBytes.value == 0L)
                    } catch (cleanup: Throwable) {
                        report.put("cleanupFailureClass", cleanup.javaClass.simpleName)
                        if (primaryFailure == null) throw cleanup
                        primaryFailure.addSuppressed(cleanup)
                    }
                }
            }
        } catch (failure: Throwable) {
            report.status = "failed"
            report.failureClass = failure.javaClass.simpleName
            throw failure
        } finally {
            writeAtomic(destination, report.json().toString())
        }
    }

    private class Harness(
        val app: SampleApplication,
        val runtime: SampleRuntime,
        val resources: LocalInferenceResources,
    ) {
        suspend fun action(
            timeout: Long = ACTION_TIMEOUT,
            action: suspend SampleRuntime.() -> Unit,
        ): Long {
            val started = SystemClock.elapsedRealtime()
            withTimeout(timeout) { runtime.action() }
            return SystemClock.elapsedRealtime() - started
        }

        suspend fun snapshot(): SampleSnapshot = runtime.snapshot()

        suspend fun prepareModels() {
            val existing = snapshot().models
            if (!existing.textImported || !existing.searchImported) {
                action {
                    importModels {
                        InstrumentationRegistry
                            .getInstrumentation()
                            .context.assets
                            .open("demo-models-v1.zip")
                    }
                }
            }
            val imported = snapshot().models
            assertTrue(imported.textImported && imported.searchImported)
        }
    }

    @Serializable
    private data class RecoveryOracle(
        val schemaVersion: Int = 1,
        val attempt: String,
        val seedProcessId: Int,
        val seedProcessNonceSha256: String,
        val catalogSha256: String,
        val historySha256: String,
        val notesSha256: String,
        val notesFileSha256: String,
        val messageCount: Int,
        val noteCount: Int,
        val session: SessionProof,
        val index: IndexProof,
    )

    @Serializable
    private data class SessionProof(
        val generationSha256: String,
        val revision: Long,
        val turnCount: Int,
        val canonicalSha256: String,
    )

    @Serializable
    private data class IndexProof(
        val generationSha256: String,
        val revision: Long,
        val documentCount: Int,
        val chunkCount: Int,
        val dimensions: Int,
        val canonicalSha256: String,
    )

    private class RecoveryReport {
        var status = "passed"
        var failureClass: String? = null
        private val metrics = linkedMapOf<String, JsonElement>()

        fun put(
            key: String,
            value: String,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: Boolean,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: Number,
        ) {
            metrics[key] = JsonPrimitive(value)
        }

        fun put(
            key: String,
            value: JsonElement,
        ) {
            metrics[key] = value
        }

        fun bind(
            attempt: String,
            seedPid: Int,
            seedNonce: String,
        ) {
            put("recoveryAttemptSha256", sha256(attempt.encodeToByteArray()))
            put("seedProcessId", seedPid)
            put("seedProcessNonceSha256", seedNonce)
            put("currentProcessId", Process.myPid())
            put("currentProcessNonceSha256", PROCESS_NONCE_SHA256)
        }

        fun proof(oracle: RecoveryOracle) {
            put("historySha256", oracle.historySha256)
            put("notesSha256", oracle.notesSha256)
            put("notesFileSha256", oracle.notesFileSha256)
            put("persistedMessageCount", oracle.messageCount)
            put("persistedNoteCount", oracle.noteCount)
            put("sessionGenerationSha256", oracle.session.generationSha256)
            put("sessionRevision", oracle.session.revision)
            put("sessionTurnCount", oracle.session.turnCount)
            put("sessionCanonicalSha256", oracle.session.canonicalSha256)
            put("indexGenerationSha256", oracle.index.generationSha256)
            put("indexRevision", oracle.index.revision)
            put("indexDocumentCount", oracle.index.documentCount)
            put("indexChunkCount", oracle.index.chunkCount)
            put("indexCanonicalSha256", oracle.index.canonicalSha256)
        }

        fun json(): JsonObject =
            buildJsonObject {
                put("schemaVersion", 1)
                put("status", status)
                put("metrics", JsonObject(metrics))
                failureClass?.let { put("failureClass", it) }
            }
    }

    private companion object {
        const val TEST_PACKAGE = "dev.ondevice.ai.sample.testhost"
        const val ORACLE_NAME = "process-recovery-oracle.json"
        const val SESSION_DATABASE = "sample-validation-recovery-chats.db"
        const val VECTOR_DATABASE = "sample-validation-recovery-vectors.db"
        const val MODEL_DIRECTORY = "sample-validation/recovery-models"
        const val NOTES_FILE = "sample-validation/recovery-notes.json"
        const val SESSION_ID = "sample-downloaded"
        const val INDEX_ID = "sample-notes-v1"
        const val ACTION_TIMEOUT = 120_000L
        const val GENERATION_TIMEOUT = 90_000L
        const val MAX_CONTROL_BYTES = 32_768
        const val SEED_PROMPT = "In one short sentence, what is Earth's Moon?"
        const val CANCEL_PROMPT = "Describe the Moon's surface, orbit, phases, and exploration in ten short sentences."
        const val RESUME_PROMPT = "Name one planet in one short sentence."
        const val SEARCH_QUERY = "How can I repair a flat bicycle tire with a pump?"
        const val AUTHORED_NOTE_TITLE = "Process recovery fixture"
        const val AUTHORED_NOTE_TEXT = "This synthetic note is saved before an app process restart and must remain unchanged afterward."
        val EXAMPLE_IDS = setOf("example-cycling", "example-bread", "example-astronomy", "example-compost")
        val PROCESS_NONCE_SHA256 = sha256(UUID.randomUUID().toString().encodeToByteArray())

        suspend fun createHarness(
            app: SampleApplication,
            catalog: DemoModelCatalog,
        ): Harness {
            val resources = LocalInferenceResources(catalog.text.residentBytes + catalog.search.residentBytes)
            val installer = ModelPackInstaller(File(app.filesDir, MODEL_DIRECTORY), catalog)
            val sessions =
                SqlDelightSessionStore(
                    AndroidSqliteDriver(SqlDelightSessionStore.schema, app, SESSION_DATABASE),
                    ownsDriver = true,
                )
            val vectors =
                try {
                    SqlDelightVectorStore(
                        AndroidSqliteDriver(SqlDelightVectorStore.schema, app, VECTOR_DATABASE),
                        ownsDriver = true,
                    )
                } catch (failure: Throwable) {
                    sessions.close()
                    throw failure
                }
            val runtime =
                DefaultSampleRuntime(
                    AndroidSamplePlatform(app.foreground, catalog, installer, resources),
                    sessions,
                    vectors,
                    FileSampleNoteStore(AtomicSampleNoteFile(File(app.filesDir, NOTES_FILE))),
                    closeStores = {
                        try {
                            sessions.close()
                        } finally {
                            vectors.close()
                        }
                    },
                )
            return Harness(app, runtime, resources)
        }

        suspend fun SampleRuntime.completeChat(prompt: String) {
            var completed = false
            chat(prompt).collect { event ->
                when (event) {
                    is ChatEvent.TextUpdated -> {
                        assertEquals("sample-litert", event.attempt.provider.id.value)
                        assertEquals(ExecutionLocation.ON_DEVICE, event.attempt.provider.location)
                    }
                    is ChatEvent.Completed -> {
                        assertFalse(completed, "Generation must produce one completion.")
                        completed = true
                    }
                    is ChatEvent.Failed -> throw AssertionError("The real model must complete a persisted turn.")
                    else -> Unit
                }
            }
            assertTrue(completed, "Generation must end with a complete persisted turn.")
        }

        fun cancelOnRealPreview(runtime: SampleRuntime): Int =
            runBlocking(Dispatchers.Default) {
                var previewCharacters = 0
                var completed = false
                val collector =
                    launch {
                        runtime.chat(CANCEL_PROMPT).buffer(0).collect { event ->
                            when (event) {
                                is ChatEvent.TextUpdated -> {
                                    assertEquals("sample-litert", event.attempt.provider.id.value)
                                    assertEquals(ExecutionLocation.ON_DEVICE, event.attempt.provider.location)
                                    if (event.text.isNotBlank()) {
                                        previewCharacters = event.text.length
                                        currentCoroutineContext().cancel()
                                    }
                                }
                                is ChatEvent.Completed -> completed = true
                                is ChatEvent.Failed -> throw AssertionError("The real stream failed before cancellation.")
                                else -> Unit
                            }
                        }
                    }
                withTimeout(GENERATION_TIMEOUT) { collector.join() }
                assertTrue(previewCharacters > 0, "A real nonblank preview must be observed before cancellation.")
                assertTrue(collector.isCancelled)
                assertFalse(completed, "Cancellation must precede the completion event.")
                previewCharacters
            }

        fun assertCompletePair(
            messages: List<ChatMessage>,
            prompt: String,
        ) {
            assertEquals(2, messages.size)
            assertEquals("You", messages.first().author)
            assertEquals(prompt, messages.first().text)
            assertEquals(TextBackend.DOWNLOADED.title, messages.last().author)
            assertTrue(messages.last().text.isNotBlank())
            assertFalse(messages.last().text.contains("This is a scripted demo response."))
        }

        fun assertBicycleFirst(matches: List<SearchMatch>) {
            assertTrue(matches.isNotEmpty())
            assertEquals("Bicycle repair", matches.first().title)
            assertTrue(matches.first().text.contains("bicycle", ignoreCase = true))
            assertTrue(matches.first().text.contains("tire", ignoreCase = true))
        }

        fun sessionProof(app: SampleApplication): SessionProof =
            openDatabase(app, SESSION_DATABASE).use { db ->
                val version = version(db, "chat_session", SESSION_ID)
                val session = sqlDigest(db, "SELECT id, generation, revision, instructions FROM chat_session WHERE id = ?", SESSION_ID)
                val turns =
                    sqlDigest(
                        db,
                        "SELECT session_id, turn_id, sequence, user_text, assistant_text, request_id, provider_id, " +
                            "provider_location, attempt_number, input_tokens, output_tokens FROM chat_turn WHERE session_id = ? ORDER BY sequence",
                        SESSION_ID,
                    )
                val summary = sqlDigest(db, "SELECT * FROM chat_summary WHERE session_id = ?", SESSION_ID)
                db
                    .rawQuery(
                        "SELECT count(*) FROM chat_turn WHERE session_id = ? AND " +
                            "(trim(user_text) = '' OR trim(assistant_text) = '' OR provider_id != 'sample-litert' OR provider_location != 'ON_DEVICE')",
                        arrayOf(SESSION_ID),
                    ).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        assertEquals(0, cursor.getInt(0), "Every canonical turn must be a complete real local turn.")
                    }
                assertEquals(version, version(db, "chat_session", SESSION_ID))
                assertEquals(1, session.first)
                assertEquals(0, summary.first)
                SessionProof(version.first, version.second, turns.first, combinedSha256(session.second, turns.second, summary.second))
            }

        fun indexProof(app: SampleApplication): IndexProof =
            openDatabase(app, VECTOR_DATABASE).use { db ->
                val version = version(db, "rag_index", INDEX_ID)
                val index = sqlDigest(db, "SELECT * FROM rag_index WHERE id = ?", INDEX_ID)
                val documents = sqlDigest(db, "SELECT * FROM rag_document WHERE index_id = ? ORDER BY document_id", INDEX_ID)
                val chunks = sqlDigest(db, "SELECT * FROM rag_chunk WHERE index_id = ? ORDER BY document_id, ordinal", INDEX_ID)
                val dimensions =
                    db.rawQuery("SELECT dimensions FROM rag_index WHERE id = ?", arrayOf(INDEX_ID)).use { cursor ->
                        assertTrue(cursor.moveToFirst())
                        cursor.getInt(0)
                    }
                assertEquals(version, version(db, "rag_index", INDEX_ID))
                assertEquals(1, index.first)
                IndexProof(
                    version.first,
                    version.second,
                    documents.first,
                    chunks.first,
                    dimensions,
                    combinedSha256(index.second, documents.second, chunks.second),
                )
            }

        fun openDatabase(
            app: SampleApplication,
            name: String,
        ): SQLiteDatabase {
            val file = app.getDatabasePath(name)
            check(file.isFile)
            // SQLite reads committed WAL contents; hashing the database file alone would be incorrect.
            return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        }

        fun version(
            db: SQLiteDatabase,
            table: String,
            id: String,
        ): Pair<String, Long> =
            db.rawQuery("SELECT generation, revision FROM $table WHERE id = ?", arrayOf(id)).use { cursor ->
                assertTrue(cursor.moveToFirst(), "The persisted store must already exist.")
                val result = sha256(cursor.getString(0).encodeToByteArray()) to cursor.getLong(1)
                assertFalse(cursor.moveToNext())
                result
            }

        fun sqlDigest(
            db: SQLiteDatabase,
            sql: String,
            id: String,
        ): Pair<Int, String> {
            val digest = MessageDigest.getInstance("SHA-256")
            var rows = 0
            db.rawQuery(sql, arrayOf(id)).use { cursor ->
                cursor.columnNames.forEach { digest.field(it.encodeToByteArray()) }
                while (cursor.moveToNext()) {
                    check(++rows <= 256)
                    digest.field("row".encodeToByteArray())
                    for (column in 0 until cursor.columnCount) {
                        val type = cursor.getType(column)
                        digest.field(type.toString().encodeToByteArray())
                        val bytes =
                            when (type) {
                                Cursor.FIELD_TYPE_NULL -> byteArrayOf()
                                Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(column)
                                Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(column).toString().encodeToByteArray()
                                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(column).toString().encodeToByteArray()
                                else -> cursor.getString(column).encodeToByteArray()
                            }
                        check(bytes.size <= 524_288)
                        digest.field(bytes)
                    }
                }
            }
            digest.field(rows.toString().encodeToByteArray())
            return rows to digest.digest().hex()
        }

        fun historySha256(messages: List<ChatMessage>): String {
            check(messages.size <= 64 && messages.size % 2 == 0)
            return combinedSha256(*messages.flatMap { listOf(it.author, it.text) }.toTypedArray())
        }

        fun notesSha256(notes: List<SampleNote>): String {
            check(notes.size in 1..32)
            return combinedSha256(*notes.sortedBy { it.id }.flatMap { listOf(it.id, it.title, it.text) }.toTypedArray())
        }

        fun noteFileSha256(app: SampleApplication): String {
            val file = AtomicFile(File(app.filesDir, NOTES_FILE))
            val bytes = file.openRead().use { boundedBytes(it, 524_288) }
            return sha256(bytes)
        }

        fun readOracle(app: SampleApplication): RecoveryOracle {
            val bytes = AtomicFile(File(reportDirectory(app), ORACLE_NAME)).openRead().use { boundedBytes(it, MAX_CONTROL_BYTES) }
            check(bytes.isNotEmpty())
            val oracle = Json.decodeFromString<RecoveryOracle>(bytes.decodeToString())
            check(oracle.schemaVersion == 1 && oracle.messageCount == 2 && oracle.noteCount in 5..32)
            check(UUID.fromString(oracle.attempt).toString() == oracle.attempt)
            check(oracle.seedProcessId > 0)
            val hashes =
                listOf(
                    oracle.seedProcessNonceSha256,
                    oracle.catalogSha256,
                    oracle.historySha256,
                    oracle.notesSha256,
                    oracle.notesFileSha256,
                    oracle.session.generationSha256,
                    oracle.session.canonicalSha256,
                    oracle.index.generationSha256,
                    oracle.index.canonicalSha256,
                )
            check(hashes.all { it.matches(Regex("[a-f0-9]{64}")) })
            check(oracle.session.turnCount == 1 && oracle.session.revision >= 1)
            check(oracle.index.documentCount == oracle.noteCount && oracle.index.chunkCount in oracle.noteCount..256)
            check(oracle.index.dimensions == 384 && oracle.index.revision >= 1)
            return oracle
        }

        fun boundedBytes(
            input: InputStream,
            maximum: Int,
        ): ByteArray {
            val buffer = ByteArray(maximum + 1)
            var size = 0
            while (size < buffer.size) {
                val count = input.read(buffer, size, buffer.size - size)
                if (count == -1) break
                check(count > 0)
                size += count
            }
            check(size <= maximum)
            return buffer.copyOf(size)
        }

        fun reportDirectory(app: SampleApplication): File =
            File(app.filesDir, "sample-validation").also { check(it.mkdirs() || it.isDirectory) }

        fun writeAtomic(
            file: File,
            text: String,
        ) {
            val bytes = text.encodeToByteArray()
            check(bytes.size <= MAX_CONTROL_BYTES)
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                atomic.finishWrite(output)
            } catch (failure: Throwable) {
                atomic.failWrite(output)
                throw failure
            }
        }

        fun catalogSha256(app: SampleApplication): String = sha256(app.assets.open("model-catalog.json").use { it.readBytes() })

        fun combinedSha256(vararg fields: String): String =
            MessageDigest.getInstance("SHA-256").run {
                fields.forEach { field(it.encodeToByteArray()) }
                digest().hex()
            }

        fun MessageDigest.field(bytes: ByteArray) {
            // Length framing avoids ambiguous concatenations of fields, rows, or vector bytes.
            update(bytes.size.toString().encodeToByteArray())
            update(0.toByte())
            update(bytes)
        }

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

        fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }
}
