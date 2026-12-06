package dev.ondevice.ai.sample

import dev.ondevice.ai.core.GenerationRequest
import dev.ondevice.ai.core.JsonOutputConstraint
import dev.ondevice.ai.core.JsonSchemaValue
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderException
import dev.ondevice.ai.core.TokenAccuracy
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DemoInferenceProviderTest {
    @Test
    fun scriptedCompletionIsClearlyLabelledAndOutputUnitsAreBounded() =
        runTest {
            val provider = DemoInferenceProvider(0)
            val request = GenerationRequest("Question", maxOutputTokens = 128)
            val events = provider.stream(request).toList()
            assertIs<ProviderEvent.Completed>(events.last())
            val text = events.filterIsInstance<ProviderEvent.TextDelta>().joinToString("") { it.text }
            assertTrue("scripted demo" in text)
            assertTrue("No language model was used" in text)
            assertEquals(TokenAccuracy.ESTIMATED, provider.countTokens(request).accuracy)
            val bounded =
                provider
                    .stream(GenerationRequest("Question", maxOutputTokens = 1))
                    .toList()
                    .filterIsInstance<ProviderEvent.TextDelta>()
                    .sumOf { it.text.length }
            assertEquals(4, bounded)
        }

    @Test
    fun nativeConstraintsAreRejectedInsteadOfSilentlyIgnored() =
        runTest {
            val request = GenerationRequest("Task", JsonOutputConstraint(JsonSchemaValue.String()), maxOutputTokens = 128)
            val provider = DemoInferenceProvider(0)
            assertFailsWith<ProviderException> { provider.countTokens(request) }
            assertFailsWith<ProviderException> { provider.stream(request).toList() }
        }
}
