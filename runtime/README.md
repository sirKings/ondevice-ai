# Runtime

Initialize `OnDeviceAi` once, then generate or stream from a caller-owned
coroutine. Register an existing `InferenceProvider`; model availability,
downloads, and native loading remain explicit adapter operations. The
[root quick start](../README.md#quick-start) links native Android, native Swift
and shared Kotlin setup with usage examples.

```kotlin
import dev.ondevice.ai.runtime.OnDeviceAi

OnDeviceAi.initialize(localProvider, maxOutputTokens = 128)

// In your coroutine:
val result = OnDeviceAi.generate("Explain on-device AI in one sentence.")
```

`generate` returns `InferenceResult<TextResponse>`. Expected inference failures
are values; inspect the result before using the text. Coroutine cancellation and
programming errors propagate normally.

For streaming, replace the preview with each cumulative snapshot:

```kotlin
import dev.ondevice.ai.core.InferenceEvent
import kotlinx.coroutines.flow.collect

OnDeviceAi.stream("Explain on-device AI in one sentence.").collect { event ->
    when (event) {
        is InferenceEvent.TextUpdated -> preview = event.text
        is InferenceEvent.Completed -> showCompleted(event.response.text)
        is InferenceEvent.Failed -> showFailure(event.error)
        else -> Unit
    }
}
```

The display functions above belong to your application. A stream is cold:
creating it calls no provider, and each collection performs a fresh execution.

## Configure once

The one-provider initializer defaults to a 256-token output reserve and
`localOnly()`. Use the DSL for multiple providers or custom defaults:

```kotlin
import dev.ondevice.ai.routing.localOnly

OnDeviceAi.initialize {
    provider(localProvider)
    policy = localOnly()
    maxOutputTokens = 128
}
```

Choose one initializer. At least one provider is required; an empty or invalid
registry throws `IllegalArgumentException`. Duplicate initialization throws
`IllegalStateException` rather than replacing the active configuration.
`OnDeviceAi.isInitialized` reports whether a configuration is installed. The
builder runs on the caller's thread and should configure existing providers.
Later changes to its configuration do not affect the installed defaults.

Each call can override the configured policy or output reserve. The explicit
request overload preserves the request's output reserve and native constraint:

```kotlin
import dev.ondevice.ai.core.GenerationRequest

val shorter = OnDeviceAi.generate("Name one planet.", maxOutputTokens = 32)
val request = GenerationRequest("Name one planet.", maxOutputTokens = 32)
val streamed = OnDeviceAi.stream(request)
```

Local-only routing is the default even when remote providers are registered.
To authorize cloud fallback, explicitly register and allow the destination:

```kotlin
import dev.ondevice.ai.routing.preferLocal

OnDeviceAi.initialize {
    provider(localProvider)
    provider(remoteProvider)
    policy = preferLocal(allowedCloudProviders = setOf(remoteProvider.descriptor.id))
}
```

This is an alternative initialization example. Gemini and Apple Private Cloud
Compute have distinct remote identities; allowing one does not authorize the
other. Authorization precedes provider status probes and token counting. The
global API uses the same routing, budget, and pre-output fallback rules as
`HybridAi`.

## Ownership and shutdown

`OnDeviceAi` borrows providers and owns no background coroutine scope.
Initialization performs no availability probe, download, model loading, or
authentication discovery. The application owns adapter setup, foreground guards,
native resources, and the jobs that collect streams or call `generate`.

Stop and join your requests before clearing the configuration:

```kotlin
import kotlinx.coroutines.cancelAndJoin

generationJob.cancelAndJoin()
OnDeviceAi.shutdown()
// The owner can now explicitly unload or close its providers.
```

`shutdown()` is synchronous and requires an idle runtime. Active requests cause
`IllegalStateException`; it does not cancel or wait for them. Calling it before
initialization is harmless. It never unloads native models or closes borrowed
providers.

A stream captures the current configuration when it is created. After shutdown,
collecting that stream fails even if a new global configuration is initialized.
Create a fresh stream after reinitialization. Calling `generate` or `stream`
before initialization is also a configuration error.

Use `HybridAi(providers = listOf(localProvider))` directly when you need
independent clients, dependency injection, or different lifetimes in one
process. Those instances do not depend on global initialization. Structured
output, sessions, and retrieval retain their instance-owned APIs. The
[advanced Android examples](../samples/android/README.md#explore-the-advanced-examples)
demonstrate those workflows.
