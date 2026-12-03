# Android system-model adapter

`MlKitProvider` integrates the Android ML Kit direct-model API, pinned to
`com.google.mlkit:genai-prompt:1.0.0-beta4`. This optional Android-only module has
minimum API 26; the shared core retains its lower Android minimum.

```kotlin
val provider = MlKitProvider.create(
    executionAllowed = { foregroundState.value },
)
val ai = HybridAi(providers = listOf(provider))
```

`foregroundState` belongs to the application and must represent the app being the
top foreground application. A foreground service does not grant permission to run
ML Kit GenAI. The guard is checked before SDK operations and streamed chunks;
ML Kit also enforces its own lifecycle and device eligibility restrictions.
The adapter does not install a global lifecycle observer or retain an Activity.

The `create` factory owns its client. Cancel active operations before calling the
suspending `provider.close()`, which serializes with operations and releases that
client once, including when called from an already cancelled coroutine. A failed
SDK release can be retried without reopening the provider. The public constructor accepts a borrowed `GenerativeModel` and
leaves closing the underlying client to its owner. Closing either kind prevents
further provider operations. Sharing a client outside the provider bypasses its
serialization guarantee.

Status does not download a model. Applications can explicitly collect
`provider.download()` to request OS-managed model assets and receive safe progress
events. Cancellation propagates to the SDK flow. These assets remain OS-managed;
this adapter does not implement app-managed downloads, storage, or deletion.

Input counts and total context capacity come from the native API. The pinned
SDK restricts `maxOutputTokens` to 1–4096 independently of context capacity.
Only implemented text and streaming features are advertised. Streaming emits
native deltas and requires an explicit normal stop before successful completion.
Truncation, malformed streams, and other finish reasons fail without claiming
a complete answer. The SDK does not expose token usage for these responses, so
usage remains unknown. Native exception messages and causes are not copied into
domain failures. Unknown native errors fail without routine fallback.

Android host tests cover the provider with a deterministic engine boundary,
request construction and error codes from the real pinned SDK, serialization,
cancellation, lifecycle checks, and ownership. They do not establish actual model
availability, quality, or native cancellation latency. Before production support,
run entitled/supported-device tests for model download/readiness, foreground
transitions, quotas, memory, repeated load/release, and sustained generation.
The upstream API is beta and its terms are separate from this library's license.

References:

- [ML Kit direct-model setup](https://developers.google.com/ml-kit/genai/prompt/android/get-started)
- [GenerativeModel API](https://developers.google.com/android/reference/kotlin/com/google/mlkit/genai/prompt/GenerativeModel)
- [Execution restrictions](https://developers.google.com/ml-kit/genai/)
