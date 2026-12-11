# Downloaded-model inference

For KMP iOS applications, the prepared **`0.1.0-alpha2`** adds
[`adapter-litert-ios`](../adapter-litert-ios/README.md) and the Kotlin factory
`createIosLiteRtProvider(...)`. Publication is pending. The
[Gradle iOS guide](../docs/ios-gradle.md) covers the app-owned dynamic framework;
no Swift backend injection or SwiftPM dependency is needed. Native Swift apps
continue to use `OnDeviceAILiteRT` from the [SwiftPM package](../apple/README.md).
Explicit trusted-model installation, load/unload and resource ownership apply to
both paths. Alpha1 KMP applications can still supply a custom backend.

`LiteRtProvider` runs trusted installed `.litertlm` models locally, using LiteRT-LM
0.20.0. The Android binding calls the official SDK; the native Swift product and
KMP iOS adapter call its C API. KMP iOS embeds a pinned source-built CPU runtime;
see its guide for retained notices and source information. CPU text generation
is the initial scope.
No weights, model licenses, downloads, server calls, or automatic fallback are
hidden in this adapter. Model compatibility and memory estimates are application
configuration, not properties inferred from a filename.

The pinned Android AAR requires API 24+ and ships ARM64/x86_64 native libraries;
32-bit-only devices cannot run it and must use another eligible provider. The
Swift package targets iOS 17+ on ARM64 devices/simulators. JVM is a shared-contract
test target, with no production JVM native binding in this module.
Android consumers need D8/R8 support for the upstream AAR's Java 25 class files;
the repository pins AGP 9.3.1. Running the SDK host tests also requires JDK 25,
independently of this library's JDK 17 compiler toolchain.

## Kotlin usage

```kotlin
val resources = LocalInferenceResources(maxResidentBytes = appModelBudgetBytes)
val model = LiteRtModel(
    path = installedModel.path.toString(), // e.g. a verified ModelStore result
    contextWindowTokens = 4096,
    maxOutputTokens = 512,
    estimatedResidentBytes = measuredModelResidentBytes,
)
val local = LiteRtProvider(
    backend = AndroidLiteRtBackend(), // Android; see adapter-litert-ios for KMP iOS
    model = model,
    resources = resources,
)
when (val loaded = local.load()) {
    is InferenceResult.Success -> useProvider(local)
    is InferenceResult.Failure -> handleFailure(loaded.error)
}
// Once application-owned requests finish:
local.unload()
```

Names representing model installation, measured budgets, and application behavior
are placeholders. These types live in `dev.ondevice.ai.litert`,
`dev.ondevice.ai.resources`, and `dev.ondevice.ai.core`. Register the loaded provider
with `HybridAi` to get routing preflight, context checks, and normalized streams.
Supply a different provider ID for each independently registered model. Reuse one
resource limiter across downloaded-model providers that share a device budget.

## Lifecycle guarantees

`load()` and `unload()` are suspending, explicit, and serialized with generation
and token counting. `state` exposes loading/readiness/cleanup state. Status does
not initialize the SDK or load weights. A fresh native conversation is created
and disposed for each request; chat persistence is a separate layer.

Resident memory admission uses application-supplied estimates, including native
runtime overhead and KV buffers. It cannot prevent an OS out-of-memory kill.
The reservation remains held after failed unload; retry `unload()` before reuse.
An unrecoverable native deletion failure can quarantine the backend until process
termination; releasing its admission reservation would falsely claim memory is free.
Keep the installed file intact for the entire loaded lifetime. ModelStore removal,
process lifetime, foreground eligibility, backup exclusions, file protection, and
thermal/battery policy remain application responsibilities.

Cancellation requests native stop and waits for native acknowledgment and teardown
before permitting another operation. Initialization and native cancellation are
not guaranteed to be promptly interruptible. If a runtime fails to acknowledge
stop, the library retains ownership rather than freeing live native handles.
Android SDK deletion also relies on its best-effort native drain, whose status is
not exposed to Kotlin; device acceptance tests must cover this upstream boundary.
Blocking SDK calls run on worker threads. Do not block the main thread waiting
for these suspending methods or launch unload from a cancelled scope without an
application-owned cleanup coroutine.

Native deltas enter a bounded callback queue. Overflow and response-size limits
produce explicit failure, cancel generation, and drain it; deltas received by the
adapter are never silently dropped. Android's SDK normalizes raw output internally,
so validation is limited to the message fields it exposes. Per-request output
limits are passed to native decoding. This SDK version
does not expose a portable stop reason, so completion means native generation
ended normally, potentially at its limit; it does not certify a semantically
complete JSON object. Structured-output validation is a later module.

Preflight counts are explicitly **estimated** until full tokenizer/template parity
is proven. Unknown generation usage stays null. A chunk is never treated as a
token. Keep a routing safety margin and handle native context overflow.

## Native schema constraints

When its backend implements `LiteRtStructuredBackend`, the provider advertises
native structured output and accepts compatible `JsonOutputConstraint` requests.
The original backend interface and ordinary text requests retain their behavior.
Android enables response-format guidance on each constrained conversation and
passes the schema to the SDK request. The iOS C bridge configures LLGuidance and
the per-request JSON-schema constraint; neither flag is omitted.

The closed core profile is mandatory. Current native adapters reject wide-integer
ranges and Char constraints before counting/generation. Structured counts include
rendered input, schema bytes, and framing as estimates; no exact tokenizer claim
is made. The same cancellation/drain/quarantine rules apply to constrained work.
Use `StructuredAi` native-required mode for independent final validation.

## Validation status

Common tests cover lifecycle, admission, cancellation races, callback overflow,
safe failures, and native teardown ordering. Platform bindings are compiled against
the pinned SDK and have deterministic tests without loading weights. Successful
generation, cancellation latency, peak residency, sustained thermal behavior,
quality, and the supported model/device envelope require real-device benchmarks
before a production support claim. See [the runtime decision](../docs/decisions/0001-downloaded-runtime.md).
