package dev.ondevice.ai.sample

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Uses the visible app, its real workflows, and its private SQLite stores. */
@RunWith(AndroidJUnit4::class)
class SampleUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<AdvancedExamplesActivity>()

    private val app: SampleApplication
        get() = compose.activity.application as SampleApplication

    private val controller: SampleController
        get() = app.controller

    @Before
    fun prepareScriptedConversation() {
        awaitIdleController()
        compose.runOnIdle { controller.selectBackend(TextBackend.DEMO) }
        awaitIdleController()
        compose.runOnIdle { controller.clearConversation() }
        awaitIdleController()
    }

    @Test
    fun scriptedReplyIsExplicitAndCompletedHistorySurvivesRecreation() {
        reveal("backend_demo").performClick()
        awaitIdleController()
        compose.onNodeWithTag("backend_demo").assertIsSelected()
        compose.onNodeWithText("Scripted demo uses fixed responses.", substring = true).assertExists()

        val prompt = "Explain the purpose of this scripted example."
        reveal("prompt_input").performTextInput(prompt)
        reveal("send").performClick()
        awaitIdleController()

        val expected = listOf(ChatMessage("You", prompt), ChatMessage(TextBackend.DEMO.title, SCRIPTED_REPLY))
        assertEquals(expected, persistedSnapshot().messages)
        compose.onNodeWithTag("chat_history").performScrollToNode(hasText(SCRIPTED_REPLY))
        compose.onNodeWithText(SCRIPTED_REPLY).assertIsDisplayed()

        compose.activityRule.scenario.recreate()
        awaitIdleController()
        assertEquals(expected, controller.state.value.snapshot.messages)
        assertEquals(expected, persistedSnapshot().messages)
        compose.onNodeWithTag("chat_history").performScrollToNode(hasText(prompt))
        compose.onNodeWithText(prompt).assertIsDisplayed()
    }

    @Test
    fun stopDuringStreamingNeverSavesAnIncompleteTurn() {
        val prompt = "Stop this scripted response while it is still streaming."
        reveal("prompt_input").performTextInput(prompt)
        reveal("send").performClick()
        compose.waitUntil(timeoutMillis = TIMEOUT_MILLIS) {
            val state = controller.state.value
            state.busy && state.preview.isNotBlank()
        }
        val partial = controller.state.value.preview
        assertTrue(partial.length < SCRIPTED_REPLY.length, "Stop must be requested during a provisional preview.")
        compose.onNodeWithTag("stop").performClick()
        awaitIdleController()

        val state = controller.state.value
        assertFalse(state.busy)
        assertEquals("", state.preview)
        assertEquals("", state.pendingPrompt)
        compose.onNodeWithTag("chat_preview").assertDoesNotExist()
        val saved = persistedSnapshot().messages
        // A fully completed turn may win a cancellation race; partial canonical turns may not.
        assertTrue(
            saved.isEmpty() || saved == listOf(ChatMessage("You", prompt), ChatMessage(TextBackend.DEMO.title, SCRIPTED_REPLY)),
            "Cancellation may preserve only a turn that completed in full.",
        )
        compose.activityRule.scenario.recreate()
        awaitIdleController()
        assertEquals(saved, persistedSnapshot().messages)
        assertEquals(saved, controller.state.value.snapshot.messages)
    }

    @Test
    fun studyCardIsDecodedAndDisplayedAsTypedFields() {
        reveal("card_topic").performTextInput("On-device AI")
        reveal("create_card").performClick()
        awaitIdleController()

        val card = assertNotNull(controller.state.value.card)
        assertEquals("What is on-device AI?", card.question)
        assertEquals("Inference that runs on your device.", card.answer)
        assertEquals(listOf("scripted-demo"), card.tags)
        reveal("study_card")
            .assertTextContains(card.question)
            .assertTextContains(card.answer)
            .assertTextContains("scripted-demo")
    }

    @Test
    fun savedNoteAndIdempotentExampleNotesRemainVisibleAfterRecreation() {
        compose.onNodeWithTag("tab_knowledge").performClick()
        // Reuse the fixed test note on repeat runs; the bounded notebook is never wiped.
        if (controller.state.value.snapshot.notes
                .none { it.title == NOTE_TITLE && it.text == NOTE_BODY }
        ) {
            reveal("add_note").performClick()
            compose.onNodeWithTag("note_title").performTextInput(NOTE_TITLE)
            compose.onNodeWithTag("note_body").performTextInput(NOTE_BODY)
            compose.onNodeWithTag("save_note").performClick()
            awaitIdleController()
        }
        reveal("add_examples").performClick()
        awaitIdleController()
        val first = persistedSnapshot().notes
        assertTrue(first.any { it.title == NOTE_TITLE && it.text == NOTE_BODY })
        val examples = first.filter { it.id.startsWith("example-") }
        assertEquals(4, examples.size)
        reveal("add_examples").performClick()
        awaitIdleController()
        assertEquals(first, persistedSnapshot().notes)

        compose.activityRule.scenario.recreate()
        awaitIdleController()
        compose.onNodeWithTag("tab_knowledge").performClick()
        assertEquals(first, persistedSnapshot().notes)
        assertEquals(first, controller.state.value.snapshot.notes)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(NOTE_TITLE))
        compose.onNodeWithText(NOTE_TITLE).assertIsDisplayed()
        compose.onNodeWithText(NOTE_BODY).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Bicycle repair"))
        compose.onNodeWithText("Bicycle repair").assertIsDisplayed()
    }

    private fun awaitIdleController() {
        compose.waitUntil(timeoutMillis = TIMEOUT_MILLIS) { !controller.state.value.busy }
        compose.waitForIdle()
    }

    private fun reveal(tag: String): SemanticsNodeInteraction {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasTestTag(tag))
        return compose.onNodeWithTag(tag).performScrollTo()
    }

    private fun persistedSnapshot(): SampleSnapshot {
        val runtime = app.runtime
        return runBlocking(Dispatchers.IO) { runtime.snapshot() }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 20_000L
        const val NOTE_TITLE = "UI acceptance note"
        const val NOTE_BODY = "A saved local note remains available after the example activity is recreated."
        const val SCRIPTED_REPLY =
            "This is a scripted demo response. No language model was used. " +
                "Choose the Android system model or import the LiteRT demo model to generate a real local answer."
    }
}
