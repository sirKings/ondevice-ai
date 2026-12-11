package dev.ondevice.ai.sample.cmp

import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.core.ProviderAvailability
import dev.ondevice.ai.core.ProviderStatus
import dev.ondevice.ai.core.UnavailableReason
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Status-only sample warmup. A null result means the readiness deadline expired. */
internal suspend fun awaitCmpProviderReadiness(provider: InferenceProvider): ProviderStatus? =
    withTimeoutOrNull(30_000) {
        var status = provider.status()
        while (status.availability == ProviderAvailability.Unavailable(UnavailableReason.MODEL_NOT_READY)) {
            delay(500)
            status = provider.status()
        }
        status
    }
