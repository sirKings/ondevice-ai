package dev.ondevice.ai.experiment.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in physical model execution using only a private, authored image and controlled prompts. */
@RunWith(AndroidJUnit4::class)
class VisionModelAcceptanceTest {
    @Test
    fun offlineImageAndTwoFollowUps() =
        runBlocking {
            assumeTrue(InstrumentationRegistry.getArguments().getString("visionModelAcceptance") == "true")
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val directory = File(context.filesDir, "vision-experiment")
            val model = withContext(Dispatchers.IO) { verifyVisionModel(directory) }
            assertEquals(MODEL_SHA256, model.sha256)
            assertEquals(828_669_952L, model.sizeBytes)
            val fixtureDirectory = File(context.cacheDir, "vision-model-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
            val image = File(fixtureDirectory, "authored-shapes.png")
            authorImage(image)
            val owner = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val chat = VisionConversation(owner)
            val turns = mutableListOf<JsonObject>()
            var stage = "load"
            var passed = false
            var closed = false
            var loadMs = 0L
            try {
                val loadStart = SystemClock.elapsedRealtime()
                withTimeout(240_000) {
                    withContext(Dispatchers.Main.immediate) {
                        assertNotNull(chat.load(model.path, File(context.cacheDir, "vision-engine").apply { mkdirs() }.path)).join()
                        assertEquals(VisionPhase.READY, chat.state.value.phase)
                        assertNotNull(chat.selectImage(image.path)).join()
                    }
                }
                loadMs = SystemClock.elapsedRealtime() - loadStart
                PROMPTS.forEachIndexed { index, prompt ->
                    stage = "turn-${index + 1}"
                    withTimeout(180_000) {
                        withContext(Dispatchers.Main.immediate) {
                            val started = SystemClock.elapsedRealtime()
                            var firstPreviewMs: Long? = null
                            val observer =
                                owner.launch(start = CoroutineStart.UNDISPATCHED) {
                                    chat.state.collect {
                                        if (it.phase == VisionPhase.GENERATING && it.preview.isNotEmpty() && firstPreviewMs == null) {
                                            firstPreviewMs = SystemClock.elapsedRealtime() - started
                                        }
                                    }
                                }
                            try {
                                assertNotNull(chat.send(prompt)).join()
                                val state = chat.state.value
                                assertEquals(VisionPhase.READY, state.phase)
                                assertEquals(index + 1, state.turns.size)
                                assertEquals("", state.preview)
                                val answer = state.turns.last().answer
                                assertTrue(answer.isNotBlank())
                                assertTrue(answer.length <= VisionConversation.MAX_RESPONSE_CHARACTERS)
                                turns +=
                                    buildJsonObject {
                                        put("turn", index + 1)
                                        put("prompt", prompt)
                                        put("answer", answer.take(4096))
                                        put("answerCharacters", answer.length)
                                        put("answerTruncatedInReport", answer.length > 4096)
                                        put("completionMs", SystemClock.elapsedRealtime() - started)
                                        put("previewObserved", firstPreviewMs != null)
                                        firstPreviewMs?.let { put("firstPreviewMs", it) }
                                        put("mentionsRed", Regex("\\bred\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer))
                                        put("mentionsCircle", Regex("\\bcircle\\b", RegexOption.IGNORE_CASE).containsMatchIn(answer))
                                    }
                            } finally {
                                observer.cancel()
                                observer.join()
                            }
                        }
                    }
                }
                stage = "streaming-check"
                assertTrue(turns.any { it["previewObserved"].toString() == "true" }, "No streamed preview was observed")
                passed = true
            } finally {
                withContext(NonCancellable) {
                    withContext(Dispatchers.Main.immediate) {
                        chat.close().join()
                        closed = chat.state.value.phase == VisionPhase.CLOSED
                    }
                    owner.cancel()
                    if (closed) fixtureDirectory.deleteRecursively()
                    File(directory, "acceptance.json").writeText(
                        buildJsonObject {
                            put("schemaVersion", 1)
                            put("status", if (passed && closed) "passed" else "failed")
                            put("recordedAt", Instant.now().toString())
                            put("stage", stage)
                            put("modelRepository", "litert-community/LLaVA-OneVision-0.5B")
                            put("modelRevision", "5df98ee09d9659a29056d82ddbbb8aabf0e07351")
                            put("modelSha256", model.sha256)
                            put("modelSizeBytes", model.sizeBytes)
                            put("runtimeVersion", "0.20.0")
                            put("profile", "CPU text / CPU vision / 2048 context / 256 output / one image / three turns")
                            put("fixture", "private authored 512x256 PNG; white background; left red square; right blue circle")
                            put("loadAndImageSelectionMs", loadMs)
                            put("nativeCleanupCompleted", closed)
                            put("fixtureRemovedAfterCleanup", closed && !fixtureDirectory.exists())
                            put("qualityAssessed", false)
                            put("semanticObservationsAreAssertions", false)
                            putJsonArray("turns") { turns.forEach { add(it) } }
                        }.toString(),
                    )
                }
            }
            assertTrue(closed, "Native cleanup did not complete")
        }

    private fun authorImage(image: File) {
        val bitmap = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.color = Color.RED
            canvas.drawRect(64f, 64f, 192f, 192f, paint)
            paint.color = Color.BLUE
            canvas.drawCircle(384f, 128f, 64f, paint)
            image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    companion object {
        private const val MODEL_SHA256 = "5bf4a139cf9739cdc3968a0fde93cc49970dd20e533082fb66191872868f0ea8"
        private val PROMPTS =
            listOf(
                "Describe the two coloured shapes and their positions in this image. Keep the answer short.",
                "What colour is the shape on the left? Answer briefly.",
                "What shape is on the right? Answer briefly.",
            )
    }
}
