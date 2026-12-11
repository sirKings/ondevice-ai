package consumer

import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.runtime.OnDeviceAi

internal fun initializeConsumerRuntime(provider: InferenceProvider) {
    check(!OnDeviceAi.isInitialized)
    OnDeviceAi.initialize(provider, maxOutputTokens = 32)
    check(OnDeviceAi.isInitialized)
}

internal fun shutdownConsumerRuntime() {
    OnDeviceAi.shutdown()
    check(!OnDeviceAi.isInitialized)
}
