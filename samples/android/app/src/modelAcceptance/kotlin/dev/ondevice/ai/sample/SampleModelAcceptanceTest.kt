package dev.ondevice.ai.sample

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in acceptance of the example's real native providers; no scripted fallback is permitted. */
@RunWith(AndroidJUnit4::class)
class SampleModelAcceptanceTest {
    @Test(timeout = 240_000)
    fun localTextStreamsPersistsReusesAndReleases() =
        phase("local-text") { harness, report ->
            harness.prepareModels(report)
            harness.action { selectBackend(TextBackend.DOWNLOADED) }
            harness.action { clearConversation() }
            report.put("loadMillis", harness.action { loadText() })
            val loaded = harness.snapshot().models
            assertTrue(loaded.textLoaded, "The imported text model must be loaded.")
            assertTrue(loaded.reservedBytes > 0)
            harness.action { loadText() }
            assertEquals(loaded.reservedBytes, harness.snapshot().models.reservedBytes)
            report.put("secondLoadReservationUnchanged", true)
            report.put("loadedReservedBytes", loaded.reservedBytes)
            report.put("promptSha256", sha256(MOON_PROMPT.encodeToByteArray()))

            report.put("generationMillis", harness.action(GENERATION_TIMEOUT) { send(MOON_PROMPT) })
            val completed = harness.snapshot().messages
            assertCompletedTurn(completed, MOON_PROMPT)
            report.put("persistedAssistantCharacters", completed.last().text.length)
            report.put("completeTurnPersisted", true)

            // A second stream exercises the already loaded provider. A completed turn can win Stop.
            harness.start { send(STOP_PROMPT) }
            await("A second stream did not produce a preview or finish.", GENERATION_TIMEOUT) {
                val state = harness.app.controller.state.value
                state.preview.isNotBlank() || !state.busy
            }
            var stopRequested = false
            var previewCharacters = 0
            harness.scenario.onActivity {
                val state = harness.app.controller.state.value
                previewCharacters = state.preview.length
                if (state.busy && state.preview.isNotBlank()) {
                    harness.app.controller.stop()
                    stopRequested = true
                }
            }
            harness.awaitIdle(GENERATION_TIMEOUT)
            val afterStop = harness.snapshot().messages
            assertTrue(afterStop.size == completed.size || afterStop.size == completed.size + 2)
            assertTrue(afterStop.take(completed.size) == completed, "Stop must preserve earlier complete turns.")
            if (!stopRequested) {
                assertEquals(completed.size + 2, afterStop.size, "Without an accepted Stop, the second stream must complete a turn.")
            }
            if (afterStop.size > completed.size) assertCompletedTurn(afterStop.takeLast(2), STOP_PROMPT)
            assertTrue(
                harness.app.controller.state.value.preview
                    .isEmpty(),
            )
            assertTrue(
                harness.app.controller.state.value.pendingPrompt
                    .isEmpty(),
            )
            report.put("secondStreamStarted", true)
            report.put("stopRequestedDuringPreview", stopRequested)
            report.put("previewCharactersAtStop", previewCharacters)
            report.put(
                "cancellationOutcome",
                when {
                    !stopRequested -> "completed_before_stop"
                    afterStop.size == completed.size -> "no_additional_canonical_turn"
                    else -> "complete_turn_won_race"
                },
            )
            report.put("nativeKernelEntryAssessed", false)

            harness.action { releaseModels() }
            val unloaded = harness.snapshot().models
            assertFalse(unloaded.textLoaded)
            assertFalse(unloaded.searchLoaded)
            assertEquals(0L, unloaded.reservedBytes)
            report.put("reservedBytesAfterUnload", unloaded.reservedBytes)
        }

    @Test(timeout = 240_000)
    fun downloadedStudyCardUsesNativeConstraintsAndTypedValidation() =
        phase("structured") { harness, report ->
            harness.prepareModels(report)
            harness.action { selectBackend(TextBackend.DOWNLOADED) }
            harness.action { loadText() }
            assertTrue(harness.snapshot().models.textLoaded)
            report.put("topicSha256", sha256(CARD_TOPIC.encodeToByteArray()))
            report.put("requestedMode", "native_required")
            report.put("generationMillis", harness.action(GENERATION_TIMEOUT) { studyCard(CARD_TOPIC) })

            // A native grammar failure leaves card null and must fail this phase.
            val card = assertNotNull(harness.app.controller.state.value.card, "Native generation must return a validated StudyCard.")
            assertTrue(card.question.isNotBlank())
            assertTrue(card.answer.isNotBlank())
            assertFalse("scripted-demo" in card.tags)
            assertFalse(card == StudyCard("What is on-device AI?", "Inference that runs on your device.", listOf("scripted-demo")))
            assertEquals("Complete response validated before decoding.", harness.app.controller.state.value.notice)
            report.put("typedObjectValidated", true)
            report.put("questionCharacters", card.question.length)
            report.put("answerCharacters", card.answer.length)
            report.put("tagCount", card.tags.size)
            report.put("semanticAccuracyAssessed", false)
        }

    @Test(timeout = 240_000)
    fun knowledgeIndexSurvivesRecreationAndSuppliesRealLocalGeneration() =
        phase("knowledge") { harness, report ->
            harness.prepareModels(report)
            harness.action { selectBackend(TextBackend.DOWNLOADED) }
            harness.action { addExampleNotes() }
            val exampleIds =
                harness
                    .snapshot()
                    .notes
                    .filter { it.id in EXAMPLE_IDS }
                    .map { it.id }
                    .toSet()
            assertEquals(EXAMPLE_IDS, exampleIds)
            report.put("loadSearchMillis", harness.action { loadSearch() })
            assertTrue(harness.snapshot().models.searchLoaded)
            report.put("indexMillis", harness.action { indexNotes() })
            report.put("querySha256", sha256(SEARCH_QUERY.encodeToByteArray()))
            report.put("searchMillis", harness.action { search(SEARCH_QUERY) })
            assertBicycleFirst(harness.app.controller.state.value.matches)
            report.put("firstMatchIsBicycle", true)

            harness.scenario.recreate()
            harness.awaitForeground()
            harness.awaitIdle()
            harness.action { initialize() }
            assertEquals(
                exampleIds,
                harness
                    .snapshot()
                    .notes
                    .filter { it.id in EXAMPLE_IDS }
                    .map { it.id }
                    .toSet(),
            )
            harness.action { loadSearch() }
            // No indexing after recreation: a new retriever resumes the existing SQLite index.
            harness.action { search(SEARCH_QUERY) }
            assertBicycleFirst(harness.app.controller.state.value.matches)
            report.put("indexSurvivedActivityRecreation", true)
            report.put("reindexedAfterRecreation", false)
            report.put("persistenceScope", "activity_recreation_and_sqlite_index_resume")

            harness.action { selectBackend(TextBackend.DOWNLOADED) }
            harness.action { loadText() }
            assertTrue(harness.snapshot().models.textLoaded)
            report.put("ragGenerationMillis", harness.action(GENERATION_TIMEOUT) { answerNotes(SEARCH_QUERY) })
            val state = harness.app.controller.state.value
            assertTrue(state.noteAnswer.isNotBlank(), "The real local model must complete a RAG response.")
            assertFalse(state.noteAnswer == SCRIPTED_REPLY)
            assertEquals("Answer complete. Listed passages identify supplied context, not verified claims.", state.notice)
            assertTrue(state.matches.isNotEmpty())
            report.put("answerCharacters", state.noteAnswer.length)
            report.put("suppliedPassageCount", state.matches.size)
            report.put(
                "sourceTitles",
                JsonArray(
                    state.matches.map {
                        JsonPrimitive(if (it.title in EXAMPLE_TITLES) it.title else "other-local-note")
                    },
                ),
            )
            report.put("structuralCompletion", true)
            report.put("factualAccuracyAssessed", false)
        }

    @Test(timeout = 240_000)
    fun systemReadinessIsObservedWithoutDownloadingOrSubstituting() =
        phase("system") { harness, report ->
            harness.action { selectBackend(TextBackend.SYSTEM) }
            report.put("availabilityMillis", harness.action { checkSystem() })
            val status = harness.snapshot().models.systemStatus
            assertTrue(harness.app.foreground.isActive)
            assertFalse(status == "Bring this app to the foreground before checking.")
            assertFalse(status == "Check availability while this app is in the foreground.")
            val ready = status == "System model ready for local generation."
            report.put("readiness", systemReadiness(status))
            report.put("downloadRequested", false)
            report.put("generationAttempted", ready)
            if (ready) {
                harness.action { clearConversation() }
                report.put("promptSha256", sha256(SYSTEM_PROMPT.encodeToByteArray()))
                report.put("generationMillis", harness.action(GENERATION_TIMEOUT) { send(SYSTEM_PROMPT) })
                val messages = harness.snapshot().messages
                assertCompletedTurn(messages, SYSTEM_PROMPT)
                report.put("persistedAssistantCharacters", messages.last().text.length)
                report.put("completeTurnPersisted", true)
            } else {
                report.status = "observed_unavailable"
                report.put("generationPassed", false)
            }
        }

    private fun phase(
        name: String,
        block: (Harness, PhaseReport) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(BuildConfig.TEST_HOST && instrumentation.targetContext.packageName == TEST_PACKAGE) {
            "Real-model acceptance requires the isolated automation flavor."
        }
        val app = instrumentation.targetContext.applicationContext as SampleApplication
        val report = PhaseReport()
        try {
            val catalogBytes = app.assets.open("model-catalog.json").use { it.readBytes() }
            val catalog = DemoModelCatalog.fromJson(catalogBytes.decodeToString())
            report.put("catalogSha256", sha256(catalogBytes))
            report.put("modelAssetsSha256", buildJsonObject { catalog.assets.forEach { put(it.entry, it.sha256) } })
            ActivityScenario.launch(AdvancedExamplesActivity::class.java).use { scenario ->
                val harness = Harness(scenario, app)
                var primaryFailure: Throwable? = null
                try {
                    harness.awaitForeground()
                    harness.awaitIdle()
                    harness.action { initialize() }
                    block(harness, report)
                } catch (failure: Throwable) {
                    primaryFailure = failure
                    throw failure
                } finally {
                    // Keep the app singleton usable by later phases; never close its database stores.
                    try {
                        scenario.onActivity { app.controller.stop() }
                        harness.awaitIdle(30_000)
                        harness.action(30_000) { releaseModels() }
                        val cleaned = harness.snapshot().models
                        report.put("cleanupReservedBytes", cleaned.reservedBytes)
                        check(app.controller.state.value.notice == "Local model resources released.")
                        check(cleaned.reservedBytes == 0L && !cleaned.textLoaded && !cleaned.searchLoaded)
                    } catch (cleanup: Throwable) {
                        report.put("cleanupFailureClass", cleanup.javaClass.simpleName)
                        if (primaryFailure == null) throw cleanup
                    }
                }
            }
        } catch (failure: Throwable) {
            report.status = "failed"
            report.failureClass = failure.javaClass.simpleName
            throw failure
        } finally {
            val directory = File(app.filesDir, "sample-validation")
            check(directory.mkdirs() || directory.isDirectory)
            File(directory, "$name.json").writeText(report.json().toString())
        }
    }

    private class Harness(
        val scenario: ActivityScenario<AdvancedExamplesActivity>,
        val app: SampleApplication,
    ) {
        fun awaitForeground() = await("The example activity must be the active foreground activity.", 20_000) { app.foreground.isActive }

        fun awaitIdle(timeout: Long = ACTION_TIMEOUT) =
            await("The example action did not finish within its bound.", timeout) {
                !app.controller.state.value.busy
            }

        fun start(action: SampleController.() -> Unit) {
            awaitIdle()
            scenario.onActivity {
                check(app.foreground.isActive)
                check(!app.controller.state.value.busy)
                app.controller.action()
            }
        }

        fun action(
            timeout: Long = ACTION_TIMEOUT,
            action: SampleController.() -> Unit,
        ): Long {
            val started = SystemClock.elapsedRealtime()
            start(action)
            awaitIdle(timeout)
            return SystemClock.elapsedRealtime() - started
        }

        fun snapshot(): SampleSnapshot = runBlocking(Dispatchers.IO) { app.runtime.snapshot() }

        fun prepareModels(report: PhaseReport) {
            val existing = snapshot().models
            val needed = !existing.textImported || !existing.searchImported
            report.put("packImportRequired", needed)
            if (needed) {
                val inbox = File(app.filesDir, "demo-models/inbox/demo-models.zip")
                check(inbox.parentFile!!.mkdirs() || inbox.parentFile!!.isDirectory)
                InstrumentationRegistry.getInstrumentation().context.assets.open("demo-models-v1.zip").use { source ->
                    inbox.outputStream().use { target -> source.copyTo(target, 128 * 1024) }
                }
                report.put("packImportMillis", action { importInbox() })
            }
            val imported = snapshot().models
            assertTrue(imported.textImported && imported.searchImported, "The pinned demo pack must be imported through the app workflow.")
        }
    }

    private class PhaseReport {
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
        const val ACTION_TIMEOUT = 120_000L
        const val GENERATION_TIMEOUT = 90_000L
        const val MOON_PROMPT = "In one short sentence, what is Earth's Moon?"
        const val STOP_PROMPT = "Describe the Moon in three short sentences."
        const val CARD_TOPIC = "Astronomy: Earth's Moon"
        const val SEARCH_QUERY = "How can I repair a flat bicycle tire with a pump?"
        const val SYSTEM_PROMPT = "Name one planet in one short sentence."
        const val SCRIPTED_REPLY =
            "This is a scripted demo response. No language model was used. " +
                "Choose the Android system model or import the LiteRT demo model to generate a real local answer."
        val EXAMPLE_IDS = setOf("example-cycling", "example-bread", "example-astronomy", "example-compost")
        val EXAMPLE_TITLES = setOf("Bicycle repair", "Sourdough bread", "Night sky", "Garden compost")

        fun assertCompletedTurn(
            messages: List<ChatMessage>,
            prompt: String,
        ) {
            assertEquals(2, messages.size, "Exactly one complete user/assistant turn must be persisted.")
            assertEquals("You", messages.first().author)
            assertEquals(prompt, messages.first().text)
            assertTrue(messages.last().text.isNotBlank(), "The assistant response must be nonblank.")
            assertFalse(messages.last().text == SCRIPTED_REPLY, "Real-model acceptance cannot substitute the scripted provider.")
        }

        fun assertBicycleFirst(matches: List<SearchMatch>) {
            assertTrue(matches.isNotEmpty(), "The persisted search index must return passages.")
            assertEquals("Bicycle repair", matches.first().title)
            assertTrue(matches.first().text.contains("bicycle", ignoreCase = true))
            assertTrue(matches.first().text.contains("tire", ignoreCase = true))
        }

        fun await(
            message: String,
            timeout: Long,
            condition: () -> Boolean,
        ) {
            val deadline = SystemClock.elapsedRealtime() + timeout
            while (!condition()) {
                if (SystemClock.elapsedRealtime() >= deadline) throw AssertionError(message)
                Thread.sleep(25)
            }
        }

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                (it.toInt() and 0xff).toString(16).padStart(2, '0')
            }

        fun systemReadiness(status: String): String =
            when (status) {
                "System model ready for local generation." -> "ready"
                "System model is not ready. A download may be available." -> "model_not_ready"
                "This device does not support the system-model API." -> "unsupported_device"
                "System-model quota is currently exhausted." -> "quota_exhausted"
                "The system model is busy or resource limited." -> "resource_limited"
                "The system model could not report availability." -> "availability_error"
                else -> "unavailable"
            }
    }
}
