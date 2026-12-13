# Build with OnDevice AI

These examples use the Kotlin APIs on Android or in shared KMP code. Native Swift
can call your shared feature wrappers; the exported types do not provide a
complete Swift Codable/async façade for these advanced workflows.

### Prefer local inference, allow Gemini fallback

Choose this initialization **instead of** the single-provider initializer above.
Add `implementation("io.github.sirkings.ondeviceai:adapter-gemini-firebase:0.1.0-alpha2")`
to the Android dependencies and configure
Firebase AI Logic and App Check using the [Firebase guide](../adapter-gemini-firebase/README.md).

```kotlin
import com.google.firebase.FirebaseApp
import dev.ondevice.ai.gemini.firebase.FirebaseGeminiProvider
import dev.ondevice.ai.routing.preferLocal
import dev.ondevice.ai.runtime.OnDeviceAi

// local is your configured, application-owned local provider.
val cloud = FirebaseGeminiProvider(firebaseApp = FirebaseApp.getInstance())
OnDeviceAi.initialize {
    provider(local)
    provider(cloud)
    maxOutputTokens = 128
    policy = preferLocal(allowedCloudProviders = setOf(cloud.descriptor.id))
}
```

KMP apps can use the [portable Gemini adapter](../adapter-gemini/README.md) through
an application-owned authenticated HTTPS proxy. Firebase integration is Android
only. Apple [Private Cloud Compute](../apple/README.md#native-entry-point) is another
remote destination and requires its own explicit authorization and entitlement.
Fallback is bounded and stops after visible output; permission for Gemini never
authorizes PCC. The SDK does not supply PII redaction or automatic battery/thermal
policies.

### Generate a typed study card

Add `implementation("io.github.sirkings.ondeviceai:structured-output:0.1.0-alpha2")`
and apply the Kotlin serialization compiler plugin to the consuming module:

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.structured.StructuredAi
import dev.ondevice.ai.structured.StructuredResult
import kotlinx.serialization.Serializable

@Serializable
data class StudyCard(val question: String, val answer: String)

suspend fun createStudyCard(local: InferenceProvider): StructuredResult<StudyCard> =
    StructuredAi(listOf(local))
        .generate<StudyCard>("Create a study card about photosynthesis.")
```

On success, use `result.response.value`. Completed output is validated before
deserialization, with bounded syntax repair/correction. Explicit native-required
mode is available for compatible providers; see [structured output](../structured-output/README.md).

### Keep a multi-turn tutor conversation

Add `implementation("io.github.sirkings.ondeviceai:sessions:0.1.0-alpha2")`.
Construct a `ChatSession` with your providers and a store, then inspect
`create(...)` or `resume()` before sending. Given an opened session:

```kotlin
import dev.ondevice.ai.sessions.ChatResponse
import dev.ondevice.ai.sessions.ChatSession
import dev.ondevice.ai.sessions.ChatTurnId
import dev.ondevice.ai.sessions.SessionResult

suspend fun askTutor(
    session: ChatSession,
    turnId: ChatTurnId,
    question: String,
): SessionResult<ChatResponse> = session.send(userText = question, turnId = turnId)
```

Keep a stable, unique turn ID per logical message for retry recovery. Use an
application-initialized [SQLDelight store](../session-storage-sqldelight/README.md)
for persistence; `MemorySessionStore` is ephemeral. Context is fitted per backend.
[Local compression](../sessions/README.md#explicit-local-compression) is an explicit
suspending operation, not an automatically scheduled background job.

### Answer questions from local notes

Add `implementation("io.github.sirkings.ondeviceai:retrieval:0.1.0-alpha2")`.
Configure a local embedding provider, create or resume an `OfflineRetriever`, and
inspect its indexing results before asking:

```kotlin
import dev.ondevice.ai.core.InferenceProvider
import dev.ondevice.ai.retrieval.OfflineRetriever
import dev.ondevice.ai.retrieval.RagAi
import dev.ondevice.ai.retrieval.RagResponse
import dev.ondevice.ai.retrieval.RagResult

suspend fun answerFromNotes(
    indexedNotes: OfflineRetriever,
    local: InferenceProvider,
    question: String,
): RagResult<RagResponse> = RagAi(indexedNotes, listOf(local)).generate(question)
```

On success, `result.value.response.text` contains the answer and
`result.value.context.citations` identifies passages supplied as context. See
[chunking, indexing and retrieval setup](../retrieval/README.md), the
[ONNX embedding adapter](../adapter-onnx/README.md), and optional
[SQLite vector persistence](../retrieval-storage-sqldelight/README.md). Text-generation
providers do not automatically supply embeddings; applications provide compatible
models and tokenizers. Citations identify context, not proof of a model's claims.

## Lifecycle and configuration

Initialize the global runtime once. Initialization registers providers; it does
not authenticate, probe readiness, download weights or load native models. Remote
processing defaults to denied through `localOnly()`.

Applications own providers and request jobs. Cancel and drain active requests
before `OnDeviceAi.shutdown()`, then explicitly close or unload owned providers.
For Swift, wait for active `onFinished` callbacks. The [runtime guide](../runtime/README.md)
and [Swift bridge guide](../apple-bindings/README.md) cover these lifetimes.

`StructuredAi`, `ChatSession` and `RagAi` own their configurations and do not inherit
the global runtime's providers or cloud policy. Use `HybridAi` directly when you
need independent text clients instead of a process-wide singleton.

[Android setup](getting-started/android.md) · [Swift setup](getting-started/swift.md) ·
[KMP setup](getting-started/kmp.md) · [Example apps](../samples/README.md) ·
[Back to the library](../README.md)
