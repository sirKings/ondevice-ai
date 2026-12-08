# Apple framework and Swift streaming bridge

This module aggregates the public Kotlin contracts, adapters and global runtime
into one `OnDeviceAI` XCFramework. The [Swift companions](../apple/README.md)
implement native backends against that framework. Embed one aggregate Kotlin
framework in an application, rather than separate frameworks containing their
own copies of the runtime.

The aggregate also exports session and structured-output types. Release
production and the independent Swift/KMP paths are described in the
[distribution workflow](../docs/releases/apple-distribution.md). Exported Kotlin
types do not by themselves establish a complete native Swift façade.

Swift application entry points can initialize the global runtime directly:

```swift
let provider = AppleProviders.onDevice()
OnDeviceAi.shared.initialize(
    provider: provider,
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

`AppleAiStream` adapts Kotlin Flow to callbacks while retaining cancellation:

```swift
let streams = AppleAiStream()
let operation = streams.stream(prompt: "Say hello", observer: observer)
// Later, for example when the screen loses the foreground:
operation.cancel()
```

Implement `AppleStreamObserver.onEvent(event:)` to handle the core events. Text
updates contain the complete current preview. Expected inference failures keep
their content-free core error classification. The observer's
`onFinished(outcome:)` callback reports `COMPLETED`, `FAILED` or `CANCELLED` after
Kotlin collection cleanup and release of the runtime request lease. Unexpected exceptions are reported as
`FAILED` without their messages or stack traces.

Callbacks are dispatched asynchronously to Main, after `stream` returns its
handle. Observer methods must return promptly and must not throw. Keep an active
operation until `onFinished`; cancellation alone does not mean cleanup has
finished. Each operation has independent cancellation.

This callback describes the provider's Flow boundary. In particular, the current
Apple backend's cancellation handle requests native task cancellation without a
separate acknowledgement of task exit. The bridge does not establish the time
at which Apple's underlying inference engine has stopped.

The application owns the bridge. `close()` requests cancellation of all its
operations, and future calls finish as cancelled without invoking providers.
Wait for active terminal callbacks before global `OnDeviceAi.shutdown()` or
provider disposal. The bridge never initializes, shuts down or replaces the
global runtime, and never closes borrowed providers. It does not authorize
remote processing or perform implicit fallback.

Common tests cover asynchronous callback ordering, cumulative output, safe
failure delivery, cancellation before dispatch, provider-drain ordering,
independent operations, and close behavior. The [native iOS sample](../samples/ios/README.md)
shows SwiftUI lifecycle integration.
