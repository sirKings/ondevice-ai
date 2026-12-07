package consumer.jvm

import dev.ondevice.ai.core.ExecutionLocation
import dev.ondevice.ai.core.InferenceEvent
import dev.ondevice.ai.core.ProviderDescriptor
import dev.ondevice.ai.core.ProviderEvent
import dev.ondevice.ai.core.ProviderId
import dev.ondevice.ai.core.TokenAccuracy
import dev.ondevice.ai.core.TokenCount
import dev.ondevice.ai.routing.localOnly
import dev.ondevice.ai.runtime.OnDeviceAi
import dev.ondevice.ai.testkit.ScriptedProvider
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/** Synthetic artifact smoke only: no native inference, device or cloud service. */
fun main() =
    runBlocking {
        val provider =
            ScriptedProvider(
                descriptor = ProviderDescriptor(ProviderId("synthetic-artifact-smoke"), ExecutionLocation.ON_DEVICE),
                tokenCount = TokenCount(8, TokenAccuracy.EXACT),
                streamBehavior = {
                    flowOf(
                        ProviderEvent.TextDelta("Synthetic artifact "),
                        ProviderEvent.TextDelta("smoke response."),
                        ProviderEvent.Completed(),
                    )
                },
            )
        OnDeviceAi.initialize(provider, maxOutputTokens = 32, policy = localOnly(maxAttempts = 1))
        try {
            check(provider.calls.value.statusCalls == 0)
            val events = OnDeviceAi.stream("A synthetic consumer request.").toList()
            val completed = events.filterIsInstance<InferenceEvent.Completed>().single()
            check(completed.response.text == "Synthetic artifact smoke response.")
            check(events.filterIsInstance<InferenceEvent.TextUpdated>().any { it.text.isNotBlank() })
            check(events.none { it is InferenceEvent.Failed })
            check(provider.calls.value.streamCollections == 1)
            check(provider.calls.value.finishedStreams == 1 && provider.calls.value.activeStreams == 0)
            println("artifact_smoke_not_device: PASS (published runtime/testkit, synthetic streaming, no cloud or native inference)")
        } finally {
            OnDeviceAi.shutdown()
        }
    }
