# Firebase Gemini adapter for Android

`FirebaseGeminiProvider` connects the public inference contract to Firebase AI
Logic's managed Gemini backend. Applications can initialize the library once
without running a custom proxy or embedding a Gemini API secret. This optional
Android module uses Firebase BoM `35.2.0` and Firebase AI Logic `18.2.0`.

With an already configured Firebase application and App Check provider:

```kotlin
import com.google.firebase.FirebaseApp
import dev.ondevice.ai.gemini.firebase.FirebaseGeminiProvider
import dev.ondevice.ai.routing.preferLocal
import dev.ondevice.ai.runtime.OnDeviceAi

val gemini = FirebaseGeminiProvider(
    firebaseApp = FirebaseApp.initializeApp(applicationContext),
)
OnDeviceAi.initialize(
    gemini,
    policy = preferLocal(allowedCloudProviders = setOf(gemini.descriptor.id)),
    maxOutputTokens = 1024,
)

// Inside a caller-owned coroutine:
val result = OnDeviceAi.generate("Explain on-device AI in one sentence.")
```

The example application performs this registration in `SampleApplication` and
uses `OnDeviceAi.stream(prompt)` from its launcher. Inspect `InferenceResult`
for complete requests or collect `InferenceEvent` for streaming. Cumulative
`TextUpdated` snapshots replace the displayed preview.

## Configuration

The defaults are `gemini-3.5-flash-lite`, provider identity `gemini-firebase`, an
8,192-token admission context, and a 1,024-token maximum output reserve. These
are the adapter's configured limits, not a statement of the model's entire
available context window. Select limits and a model appropriate to the project.

Firebase/Gemini executes remotely. `localOnly()` never authorizes it, including
content-bearing token counting. Explicitly allow this provider's exact identity
when initializing the global API or supplying a policy to an instance-owned
`HybridAi`. Registering the provider alone does not grant remote permission.

The application owns the Firebase project, app configuration, App Check setup,
and caller coroutines. Initialization registers the provider without generating
content or discovering credentials. A missing Firebase application is reported
as unavailable; it does not select a fake response or another cloud service.
`OnDeviceAi.shutdown()` retains the runtime's borrowed-provider ownership rules.

`status()` reports local configuration readiness only. It does not test network
reachability, App Check validity, or server availability. Plain-text token
counting uses the remote model tokenizer and reports exact counts on success.
The adapter supports text and streaming; native structured constraints are
rejected before any backend operation. Use the portable proxy adapter when its
native schema contract is required.

The default model supports the configured `MINIMAL` thinking level; any custom
model must support it too. Thinking content is not included in visible output.
A streamed response succeeds only after a normal `STOP`, clean stream closure,
and nonblank text. Blocked, truncated, malformed, tool, and nontext replies fail
instead of being reported as complete answers. Visible output is bounded to
262,144 UTF-16 characters and 1,048,576 UTF-8 bytes. Reported usage uses the latest
metadata rather than summing repeated chunk counters.

Cancel and join caller jobs before `gemini.close()`. Closing rejects future
requests; it never deletes the borrowed `FirebaseApp` or closes Google SDK
infrastructure, and does not cancel work owned by the application.

## Firebase project setup

The project owner registers the Android package and enables Firebase AI Logic
with the chosen Gemini backend. An app's `google-services.json` supplies its
Firebase project ID, Firebase app ID, and Firebase API key. These identify the
project and app; they are not a Google Gemini API secret. Firebase manages the
Gemini authorization service account. See
[Android configuration](https://firebase.google.com/docs/android/setup) and
[Firebase authorization](https://firebase.google.com/docs/ai-logic/faq-and-troubleshooting#gemini-api-key).

Firebase AI Logic requires App Check. Use its debug provider only for private
development builds and have the project owner register each private debug token.
Do not commit tokens or publish them in logs, issues, or test receipts. Released
Android applications use production attestation such as Play Integrity. See
[App Check setup](https://firebase.google.com/docs/ai-logic/app-check) and
[Play Integrity](https://firebase.google.com/docs/app-check/android/play-integrity-provider).

The [Android sample guide](../samples/android/README.md#configure-firebase-for-the-demo)
uses `samples/android/app/src/demo/google-services.json`, ignored by Git. It
builds without this file, displays a setup notice, and disables **Send** until
configured. Its isolated automation flavor disables Firebase auto-initialization,
has no Internet permission, and uses scripted fixtures for reproducible UI tests.
Those tests do not claim live Firebase acceptance.

Live operation requires an eligible project operator and compliance with the
selected backend's [service terms](https://aistudio.google.com/docs/terms),
including age requirements and UK distribution conditions. This module creates
no accounts or billing configuration and supplies no workaround for service
restrictions.

## Relationship to the portable Gemini adapter

The existing [Gemini proxy adapter](../adapter-gemini/README.md) remains available
for Android and Apple applications that own an authenticated HTTPS proxy.
It keeps Google credentials on that server. The Firebase adapter is a separate,
optional Android integration; portable runtime, routing, session, and retrieval
modules do not depend on Firebase. An iOS Firebase adapter is not implemented.

Real network availability, project permissions, App Check attestation, quotas,
and model responses need opt-in validation against a configured project. Unit
and offline sample tests cover their stated protocol/UI behavior without making
cloud requests. No local-model download is required for Firebase generation.
