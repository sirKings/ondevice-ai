# Try one AI feature

Help improve OnDevice AI by installing **`0.1.0-alpha2`** in an existing app
and running one small local feature. This is an experimental alpha. Our
first-month target is **ten external
developers completing an integration**. Reports are voluntary; an installation
problem or unavailable model is useful feedback too.

## Choose your application

| Application | Install and initialize |
|---|---|
| Native Android | Follow the [Android quick start](../getting-started/android.md): add the runtime and selected provider from Maven Central, then initialize once during application startup. |
| Native Swift | Follow the [Swift quick start](../getting-started/swift.md): add the exact alpha2 SwiftPM package and `OnDeviceAIApple` product, then initialize at application startup. |
| Kotlin Multiplatform | Follow the [KMP quick start](../getting-started/kmp.md): use Maven Central for shared Kotlin and platform adapters, including the Gradle iOS provider. This route needs no app-side SwiftPM dependency. |

Keep all SDK modules on the same version. These consumer routes use published
packages; the [source examples](../../samples/README.md) illustrate complete
application wiring.

## Run the checklist

1. **Check availability.** ML Kit requires Android API 26+, eligible hardware
   and models, and actual top-foreground state. Apple system-model generation
   requires iOS 26+, eligible Apple Intelligence hardware/settings and a ready
   model; the ARM64 iOS 17 deployment target alone is insufficient. For LiteRT,
   explicitly download and load a supported model using its
   [provider guide](../../adapter-litert/README.md). See the complete
   [support boundaries](../support.md).
2. **Generate a short explanation:** `Explain photosynthesis in three short sentences.`
   Call the Kotlin API from a screen-owned coroutine, or use the Swift guide's
   retained streaming view model. Show loading, success and failure states.
3. **Try cancellation.** Start the same prompt again and request Stop while it
   is active. Cancel the request coroutine in Kotlin; Swift cancels its
   operation and retains ownership until `onFinished`. If generation finishes
   before Stop, record that outcome and do not count it as a cancellation check.
4. **Record the result.** A ready, eligible provider should deliver a completed
   response without blocking the UI. An unavailable provider should report that
   state. Cancellation should finish cleanup; it has no fixed completion-time
   guarantee. Output wording and factual accuracy are separate from integration
   success. Keep cloud providers disabled for this first local check.

## Share what happened

[Open an integration feedback issue](https://github.com/sirKings/ondevice-ai/issues/new?template=integration-feedback.yml)
with:

- Application type, SDK version, OS version and provider.
- Device **model**; model artifact/revision when relevant. Omit serial numbers
  and other device identifiers.
- Installation result and the step that was confusing or failed.
- Generation and cancellation outcomes, expected behavior and error category.
- A minimal synthetic reproduction or a short description of what worked.

Use the generic prompt above. Keep personal documents, contacts, private prompts,
credentials and raw diagnostic dumps out of public reports. Send security
findings through the [security reporting route](../../SECURITY.md).
