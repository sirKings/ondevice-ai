package dev.ondevice.ai.testkit

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderFailure
import dev.ondevice.ai.core.ProviderId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProviderContractTest {
    private val id = ProviderId("fake")

    @Test
    fun acceptsSuccessAndExpectedFailureTraces() {
        assertTrue(providerContractViolations(id, listOf(ProviderEvent.Completed())).isEmpty())
        assertTrue(
            providerContractViolations(
                id,
                listOf(
                    ProviderEvent.TextDelta("one"),
                    ProviderEvent.TextSnapshot("replacement"),
                    ProviderEvent.Failed(ProviderFailure(id, FailureReason.NETWORK)),
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun requiresATerminalEvent() {
        assertEquals(setOf(ProviderContractViolation.MISSING_TERMINAL), providerContractViolations(id, emptyList()))
        assertEquals(
            setOf(ProviderContractViolation.MISSING_TERMINAL),
            providerContractViolations(id, listOf(ProviderEvent.TextDelta("text"))),
        )
    }

    @Test
    fun rejectsEventsAfterTerminalIncludingAnotherTerminal() {
        assertEquals(
            setOf(ProviderContractViolation.EVENT_AFTER_TERMINAL),
            providerContractViolations(id, listOf(ProviderEvent.Completed(), ProviderEvent.TextSnapshot("late"))),
        )
        assertEquals(
            setOf(ProviderContractViolation.EVENT_AFTER_TERMINAL, ProviderContractViolation.MULTIPLE_TERMINALS),
            providerContractViolations(
                id,
                listOf(
                    ProviderEvent.Completed(),
                    ProviderEvent.Failed(ProviderFailure(id, FailureReason.NETWORK)),
                ),
            ),
        )
    }

    @Test
    fun checksFailureIdentityWithoutRetainingOutput() {
        assertEquals(
            setOf(ProviderContractViolation.FAILURE_PROVIDER_MISMATCH),
            providerContractViolations(
                id,
                listOf(
                    ProviderEvent.Failed(ProviderFailure(ProviderId("other"), FailureReason.NETWORK)),
                ),
            ),
        )
    }
}
