package dev.ondevice.ai.sample

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.AtomicFile
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.RagEvent
import dev.ondevice.ai.retrieval.sqldelight.SqlDelightVectorStore
import dev.ondevice.ai.sessions.ChatEvent
import dev.ondevice.ai.sessions.sqldelight.SqlDelightSessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream

/** A process-owned scope; Activity lifecycle signals cancel inference before releasing models. */
class SampleApplication : Application() {
    val foreground = ForegroundTracker(Build.VERSION.SDK_INT >= 29)
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val runtime: SampleRuntime by lazy { LazyAndroidSampleRuntime(applicationContext, foreground) }
    val controller: SampleController by lazy { SampleController(runtime, applicationScope) }
}

private class LazyAndroidSampleRuntime(
    private val context: Context,
    private val foreground: ForegroundTracker,
) : SampleRuntime {
    private val initialization = Mutex()
    private var delegate: SampleRuntime? = null

    private suspend fun ready(): SampleRuntime =
        initialization.withLock {
            delegate ?: withContext(Dispatchers.IO) {
                val catalog =
                    DemoModelCatalog.fromJson(
                        context.assets
                            .open("model-catalog.json")
                            .bufferedReader()
                            .use { it.readText() },
                    )
                val installer = ModelPackInstaller(File(context.filesDir, "demo-models"), catalog)
                val resources = LocalInferenceResources(768L * 1024 * 1024)
                val platform = AndroidSamplePlatform(foreground, catalog, installer, resources)
                val sessions =
                    SqlDelightSessionStore(
                        AndroidSqliteDriver(SqlDelightSessionStore.schema, context, "sample-chats.db"),
                        ownsDriver = true,
                    )
                val vectors =
                    try {
                        SqlDelightVectorStore(
                            AndroidSqliteDriver(SqlDelightVectorStore.schema, context, "sample-vectors.db"),
                            ownsDriver = true,
                        )
                    } catch (failure: Throwable) {
                        sessions.close()
                        throw failure
                    }
                DefaultSampleRuntime(
                    platform,
                    sessions,
                    vectors,
                    FileSampleNoteStore(File(context.filesDir, "sample-notes.json")),
                    closeStores = {
                        try {
                            sessions.close()
                        } finally {
                            vectors.close()
                        }
                    },
                ).also { delegate = it }
            }
        }

    override suspend fun snapshot() = ready().snapshot()

    override suspend fun selectBackend(backend: TextBackend) = ready().selectBackend(backend)

    override suspend fun checkSystem() = ready().checkSystem()

    override suspend fun downloadSystem(onProgress: (String) -> Unit) = ready().downloadSystem(onProgress)

    override suspend fun importModels(open: () -> InputStream) = ready().importModels(open)

    override suspend fun importInboxModels() = ready().importInboxModels()

    override suspend fun loadTextModel() = ready().loadTextModel()

    override suspend fun loadSearchModel() = ready().loadSearchModel()

    override suspend fun releaseModels() = ready().releaseModels()

    override fun chat(prompt: String): Flow<ChatEvent> = flow { emitAll(ready().chat(prompt)) }

    override suspend fun studyCard(topic: String) = ready().studyCard(topic)

    override suspend fun compressHistory() = ready().compressHistory()

    override suspend fun clearHistory() = ready().clearHistory()

    override suspend fun saveNote(
        title: String,
        text: String,
    ) = ready().saveNote(title, text)

    override suspend fun addExampleNotes() = ready().addExampleNotes()

    override suspend fun indexNotes() = ready().indexNotes()

    override suspend fun search(query: String) = ready().search(query)

    override fun answerNotes(query: String): Flow<RagEvent> = flow { emitAll(ready().answerNotes(query)) }

    override suspend fun close() {
        delegate?.close()
    }
}

/** Notes are ordinary private application data, independent of derived vectors. */
private class FileSampleNoteStore(
    private val file: File,
) : SampleNoteStore {
    private val operations = Mutex()
    private val serializer = ListSerializer(SampleNote.serializer())

    override suspend fun load(): List<SampleNote> = withContext(Dispatchers.IO) { operations.withLock { read() } }

    override suspend fun save(note: SampleNote) =
        withContext(Dispatchers.IO) {
            operations.withLock {
                val existing = read().filterNot { it.id == note.id } + note
                if (existing.size > 32) throw SampleFailure("This sample supports up to 32 notes.")
                val atomic = AtomicFile(file)
                val output = atomic.startWrite()
                try {
                    output.write(Json.encodeToString(serializer, existing).encodeToByteArray())
                    atomic.finishWrite(output)
                } catch (failure: Throwable) {
                    atomic.failWrite(output)
                    throw failure
                }
            }
        }

    private fun read(): List<SampleNote> {
        if (!file.exists()) return emptyList()
        if (file.length() > 524_288) throw SampleFailure("Saved notes exceed the sample's storage bound.")
        return try {
            val notes =
                AtomicFile(file).openRead().use {
                    Json.decodeFromString(serializer, it.readBytes().decodeToString(throwOnInvalidSequence = true))
                }
            if (notes.size > 32) throw SampleFailure("Saved notes exceed the sample's storage bound.")
            notes
        } catch (failure: SampleFailure) {
            throw failure
        } catch (_: Exception) {
            throw SampleFailure("Saved notes could not be opened.")
        }
    }
}
