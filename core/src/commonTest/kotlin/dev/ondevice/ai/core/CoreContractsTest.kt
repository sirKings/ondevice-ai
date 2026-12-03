package dev.ondevice.ai.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class CoreContractsTest {
    private val id = ProviderId("fake")

    @Test
    fun validatesIdentitiesRequestsAndAttemptNumbers() {
        assertFailsWith<IllegalArgumentException> { ProviderId("") }
        assertFailsWith<IllegalArgumentException> { ProviderId(" \t") }
        assertFailsWith<IllegalArgumentException> { GenerationRequest("  ") }
        assertFailsWith<IllegalArgumentException> { GenerationRequest("prompt", maxOutputTokens = 0) }
        assertFailsWith<IllegalArgumentException> { GenerationRequest("prompt", maxOutputTokens = -1) }
        val descriptor = ProviderDescriptor(id, ExecutionLocation.ON_DEVICE)
        assertFailsWith<IllegalArgumentException> { InferenceAttempt("", 1, descriptor) }
        assertFailsWith<IllegalArgumentException> { InferenceAttempt("request", 0, descriptor) }
        assertFailsWith<IllegalArgumentException> { InferenceAttempt("request", -1, descriptor) }
        assertEquals(1, InferenceAttempt("request", 1, descriptor).number)
    }

    @Test
    fun validatesModelLimitsCountsAndUsage() {
        assertFailsWith<IllegalArgumentException> { ProviderCapabilities(0) }
        assertFailsWith<IllegalArgumentException> { ProviderCapabilities(-1) }
        assertFailsWith<IllegalArgumentException> { TokenCount(-1) }
        assertFailsWith<IllegalArgumentException> { TokenUsage(inputTokens = -1) }
        assertFailsWith<IllegalArgumentException> { TokenUsage(outputTokens = -1) }
        assertEquals(0, TokenCount(0).tokens)
        assertEquals(TokenAccuracy.ESTIMATED, TokenCount(0).accuracy)
        assertEquals(TokenUsage(null, null), TokenUsage())
        assertEquals(0, TokenUsage(0, 0).outputTokens)
    }

    @Test
    fun originalCapabilitiesConstructorDefaultsOutputLimitToContextCapacity() {
        val capabilities = ProviderCapabilities(4_096)
        assertEquals(4_096, capabilities.contextWindowTokens)
        assertEquals(4_096, capabilities.maxOutputTokens)
        assertEquals(setOf(Capability.TEXT_GENERATION, Capability.STREAMING), capabilities.features)
        assertEquals(1, ProviderCapabilities(1, emptySet()).maxOutputTokens)
    }

    @Test
    fun explicitOutputLimitValidatesIndependentBoundaries() {
        assertFailsWith<IllegalArgumentException> { ProviderCapabilities(0, maxOutputTokens = 1) }
        assertFailsWith<IllegalArgumentException> { ProviderCapabilities(4_096, maxOutputTokens = 0) }
        assertFailsWith<IllegalArgumentException> { ProviderCapabilities(4_096, maxOutputTokens = -1) }
        assertFailsWith<IllegalArgumentException> { ProviderCapabilities(4_096, maxOutputTokens = 4_097) }
        assertEquals(1, ProviderCapabilities(1, maxOutputTokens = 1).maxOutputTokens)
        assertEquals(4_096, ProviderCapabilities(4_096, maxOutputTokens = 4_096).maxOutputTokens)
        assertEquals(Int.MAX_VALUE, ProviderCapabilities(Int.MAX_VALUE, maxOutputTokens = Int.MAX_VALUE).maxOutputTokens)
    }

    @Test
    fun explicitOutputLimitConstructorCopiesItsFeatures() {
        val features = mutableSetOf(Capability.TEXT_GENERATION)
        val capabilities = ProviderCapabilities(8_192, maxOutputTokens = 1_024, features = features)
        features += Capability.STREAMING
        assertEquals(8_192, capabilities.contextWindowTokens)
        assertEquals(1_024, capabilities.maxOutputTokens)
        assertEquals(setOf(Capability.TEXT_GENERATION), capabilities.features)
    }

    @Test
    fun copiesMutableInputCollections() {
        val features = mutableSetOf(Capability.TEXT_GENERATION)
        val capabilities = ProviderCapabilities(4_096, features)
        features.clear()
        assertEquals(setOf(Capability.TEXT_GENERATION), capabilities.features)

        val required = mutableSetOf(Capability.STRUCTURED_OUTPUT)
        val request = GenerationRequest("prompt", requiredCapabilities = required)
        required.clear()
        assertEquals(setOf(Capability.TEXT_GENERATION, Capability.STRUCTURED_OUTPUT), request.requiredCapabilities)

        val rejections = mutableListOf(ProviderRejection(id, RejectionReason.UNAVAILABLE))
        val failure = InferenceFailure.NoEligibleProvider(rejections)
        rejections.clear()
        assertEquals(listOf(ProviderRejection(id, RejectionReason.UNAVAILABLE)), failure.rejections)
    }

    @Test
    fun textGenerationIsAlwaysRequired() {
        assertEquals(setOf(Capability.TEXT_GENERATION), GenerationRequest("prompt", requiredCapabilities = emptySet()).requiredCapabilities)
    }

    @Test
    fun fallbackUsesAnExplicitTransientAllowlist() {
        val transient = setOf(FailureReason.UNAVAILABLE, FailureReason.NETWORK, FailureReason.RATE_LIMITED, FailureReason.QUOTA_EXHAUSTED)
        for (reason in FailureReason.entries) {
            assertEquals(reason in transient, ProviderFailure(id, reason).permitsFallback, reason.name)
        }
        assertFalse(ProviderFailure(id, FailureReason.BLOCKED).permitsFallback)
        assertFalse(ProviderFailure(id, FailureReason.AUTHENTICATION_FAILED).permitsFallback)
    }

    @Test
    fun providerExceptionMessageHasOnlySafeMetadata() {
        assertEquals("Provider fake: NETWORK", ProviderException(ProviderFailure(id, FailureReason.NETWORK)).message)
    }
}
