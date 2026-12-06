package dev.ondevice.ai.sample.cmp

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

@RunWith(AndroidJUnit4::class)
class CmpChatUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val chat: CmpChatController get() = (compose.activity.application as CmpApplication).chat

    @Before
    fun drainPreviousWork() {
        compose.runOnIdle { chat.stop() }
        awaitIdle()
    }

    @Test
    fun sharedScreenStreamsThroughTheGlobalLibrary() {
        assertTrue(OnDeviceAi.isInitialized)
        compose.onNodeWithText("Scripted offline demo").assertIsDisplayed()
        compose.onNodeWithTag("cmp_prompt").performTextInput("Show the shared example.")
        compose.onNodeWithTag("cmp_send").performScrollTo().performClick()
        awaitIdle()
        assertEquals(SCRIPTED_REPLY, chat.state.value.reply)
        compose.onNodeWithTag("cmp_reply").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("cmp_stop").assertIsNotEnabled()
    }

    @Test
    fun recreationStopsStreamingWithoutLosingInitialization() {
        compose.onNodeWithTag("cmp_prompt").performTextInput("Keep streaming until recreation.")
        compose.onNodeWithTag("cmp_send").performScrollTo().performClick()
        compose.waitUntil(20_000) {
            chat.state.value.busy &&
                chat.state.value.preview
                    .isNotBlank()
        }
        compose.activityRule.scenario.recreate()
        awaitIdle()
        assertTrue(OnDeviceAi.isInitialized)
        assertEquals("", chat.state.value.preview)
        assertTrue(
            chat.state.value.reply
                .isEmpty() ||
                chat.state.value.reply == SCRIPTED_REPLY,
        )
        compose.onNodeWithTag("cmp_prompt").performTextInput("A second request.")
        compose.onNodeWithTag("cmp_send").performScrollTo().assertIsEnabled()
    }

    private fun awaitIdle() {
        compose.waitUntil(20_000) { !chat.state.value.busy }
        compose.waitForIdle()
    }
}
