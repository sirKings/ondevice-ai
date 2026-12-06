package dev.ondevice.ai.sample

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ondevice.ai.runtime.OnDeviceAi
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The smallest example uses the actual process-global facade with an explicitly scripted provider. */
@RunWith(AndroidJUnit4::class)
class BasicChatUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val chat: BasicChatController
        get() = (compose.activity.application as SampleApplication).basicChat

    @Before
    fun awaitPreviousCancellation() {
        compose.runOnIdle { chat.stop() }
        awaitIdle()
    }

    @Test
    fun explicitScriptedExampleStreamsThroughTheInitializedGlobalApi() {
        assertTrue(OnDeviceAi.isInitialized)
        assertTrue(chat.isScripted, "Automation must explicitly use the scripted provider.")
        assertTrue(chat.isConfigured)
        compose.onNodeWithText("Scripted demo · fixed responses. No model runs and no network is used.").assertIsDisplayed()
        compose.onNodeWithTag("basic_prompt").performTextInput("Show the basic streaming example.")
        compose.onNodeWithTag("basic_send").performScrollTo().performClick()
        awaitIdle()

        assertEquals(SCRIPTED_REPLY, chat.state.value.reply)
        compose.onNodeWithTag("basic_reply").performScrollTo()
        compose.onNodeWithText(SCRIPTED_REPLY).assertIsDisplayed()
        compose.onNodeWithTag("basic_advanced").performScrollTo().assertIsEnabled()
    }

    @Test
    fun stopAndActivityRecreationDrainTheStreamBeforeAnotherRequest() {
        sendAndAwaitPreview("Stop the basic example while it streams.")
        compose.onNodeWithTag("basic_stop").performScrollTo().performClick()
        awaitIdle()
        assertCompleteOrDiscarded()

        sendAndAwaitPreview("Recreate the basic example while it streams.")
        compose.activityRule.scenario.recreate()
        awaitIdle()
        assertCompleteOrDiscarded()
        assertTrue(OnDeviceAi.isInitialized, "Activity recreation must preserve the Application's SDK configuration.")
        compose.onNodeWithTag("basic_stop").assertIsNotEnabled()
        compose.onNodeWithTag("basic_prompt").performTextInput("A new request is allowed after draining.")
        compose.onNodeWithTag("basic_send").performScrollTo().assertIsEnabled()
    }

    private fun sendAndAwaitPreview(prompt: String) {
        compose.onNodeWithTag("basic_prompt").performScrollTo().performTextInput(prompt)
        compose.onNodeWithTag("basic_send").performScrollTo().performClick()
        compose.waitUntil(timeoutMillis = 20_000) {
            chat.state.value.busy &&
                chat.state.value.preview
                    .isNotBlank()
        }
        assertTrue(chat.state.value.preview.length < SCRIPTED_REPLY.length)
    }

    private fun assertCompleteOrDiscarded() {
        val state = chat.state.value
        assertEquals("", state.preview)
        assertTrue(state.reply.isEmpty() || state.reply == SCRIPTED_REPLY, "A completed reply may win cancellation; partial text may not.")
    }

    private fun awaitIdle() {
        compose.waitUntil(timeoutMillis = 20_000) { !chat.state.value.busy }
        compose.waitForIdle()
    }

    private companion object {
        const val SCRIPTED_REPLY =
            "This is a scripted demo response. No language model was used. " +
                "Choose the Android system model or import the LiteRT demo model to generate a real local answer."
    }
}
