package dev.ondevice.ai.sample

import android.app.Application
import android.content.Context
import android.os.Build
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.google.firebase.FirebaseApp
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.gemini.firebase.FirebaseGeminiProvider
import dev.ondevice.ai.resources.LocalInferenceResources
import dev.ondevice.ai.retrieval.RagEvent
import dev.ondevice.ai.retrieval.sqldelight.SqlDelightVectorStore
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.routing.preferLocal
import dev.ondevice.ai.runtime.OnDeviceAi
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
import java.io.File
import java.io.InputStream

/** A process-owned scope; Activity lifecycle signals cancel inference before releasing models. */
class SampleApplication : Application() {
    val foreground = ForegroundTracker(Build.VERSION.SDK_INT >= 29)
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var basicConfigured = BuildConfig.TEST_HOST
    val basicChat: BasicChatController by lazy {
        BasicChatController(applicationScope, isScripted = BuildConfig.TEST_HOST, isConfigured = basicConfigured)
    }
    val runtime: SampleRuntime by lazy { LazyAndroidSampleRuntime(applicationContext, foreground) }
    val controller: SampleController by lazy { SampleController(runtime, applicationScope) }

    override fun onCreate() {
        super.onCreate()
        // Automation is explicitly scripted and has no network permission. The user app uses Gemini.
        val gemini: InferenceProvider =
            if (BuildConfig.TEST_HOST) {
                DemoInferenceProvider(150)
            } else {
                val app = FirebaseApp.initializeApp(this)
                basicConfigured = app != null
                app?.let(::installFirebaseAppCheck)
                FirebaseGeminiProvider(firebaseApp = app, modelName = BuildConfig.GEMINI_MODEL)
            }
        OnDeviceAi.initialize(
            provider = gemini,
            maxOutputTokens = if (BuildConfig.TEST_HOST) 128 else 1024,
            policy = if (BuildConfig.TEST_HOST) localOnly() else preferLocal(allowedCloudProviders = setOf(gemini.descriptor.id)),
        )
    }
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
                    FileSampleNoteStore(AtomicSampleNoteFile(File(context.filesDir, "sample-notes.json"))),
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
