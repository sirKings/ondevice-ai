# Native iOS / Swift

Use Apple's on-device Foundation Models provider from SwiftUI or UIKit. For
app-managed weights, the separate [LiteRT Swift product](../../apple/README.md#downloaded-models)
provides the native backend.

Add the package in Xcode:

1. Choose **File → Add Package Dependencies**.
2. Enter `https://github.com/sirKings/ondevice-ai.git`.
3. Select **Exact Version → `0.1.0-alpha2`**.
4. Add **OnDeviceAIApple** to your app target. The optional products are
   **OnDeviceAILiteRT**, **OnDeviceAIOnnx**, and **OnDeviceAINotices**.

For a Swift package, declare:

```swift
.package(
    url: "https://github.com/sirKings/ondevice-ai.git",
    exact: "0.1.0-alpha2"
)
```

Add `.product(name: "OnDeviceAIApple", package: "ondevice-ai")` to the consuming
target's dependencies. SwiftPM downloads the prebuilt framework assets and
companion sources as part of package resolution. No SDK framework build is part
of this consumer setup.

Initialize once in your SwiftUI `App.init` or equivalent application startup:

```swift
import OnDeviceAI
import OnDeviceAIApple

OnDeviceAi.shared.initialize(
    provider: AppleProviders.onDevice(),
    maxOutputTokens: 128,
    policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
)
```

Stream a summary into a retained view model using the cancellable callback bridge:

```swift
import Foundation
import OnDeviceAI
import SwiftUI

@MainActor
final class NoteSummary: NSObject, ObservableObject, AppleStreamObserver {
    @Published private(set) var text = ""
    private let streams = AppleAiStream()
    private var operation: AppleStreamOperation?

    func summarize(_ note: String) {
        guard operation == nil else { return }
        text = ""
        operation = streams.stream(
            prompt: "Summarize this note in three sentences:\n\(note)",
            observer: self
        )
    }

    func stop() { operation?.cancel() }

    nonisolated func onEvent(event: InferenceEvent) {
        MainActor.assumeIsolated {
            if let update = event as? InferenceEventTextUpdated { text = update.text }
            if let complete = event as? InferenceEventCompleted { text = complete.response.text }
            if event is InferenceEventFailed { text = "" }
        }
    }

    nonisolated func onFinished(outcome: AppleStreamOutcome) {
        MainActor.assumeIsolated {
            operation = nil
            switch outcome {
            case .completed: break
            default: text = ""
            }
        }
    }
}
```

Call `stop()` when the screen leaves the foreground. Keep the model, bridge and
operation alive until `onFinished`; cancellation cleanup is asynchronous. The
[native iOS sample](../../samples/ios/README.md) adds user-facing notices and lifecycle
handling. Real Foundation Models generation needs iOS 26+, eligible hardware and
settings, and ready Apple Intelligence models; the app deployment minimum alone
does not establish eligibility.

## Private Cloud Compute

PCC is a separate remote provider. Configure Apple's assigned managed entitlement
before constructing an entitled PCC backend, then independently allow its exact
provider ID in the routing policy. Authorizing Gemini does not authorize PCC.
The [Apple provider guide](../../apple/README.md#native-entry-point) describes the
factory and requirements. A local-model failure does not grant cloud permission.

The released `AppleAiStream` bridge uses the global runtime's configured default
policy. Configure that runtime while idle; cancel and wait for `onFinished`
before shutdown or changing providers. A Swift `Task` wrapping a Kotlin `Flow`
does not replace this cancellation contract.

## Shared features

Kotlin structured output, sessions and retrieval can be exposed through your
application's shared Kotlin wrappers. The exported core is not a complete Swift
Codable/async façade for all these workflows. See the [use-case guide](../use-cases.md)
and [provider support](../support.md) for their scope.

[Back to the library](../../README.md).
