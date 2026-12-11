# Apple Foundation Models adapter

For KMP iOS applications, the prepared **`0.1.0-alpha2`** adds
[`adapter-apple-ios`](../adapter-apple-ios/README.md): call
`AppleProvider.onDevice()` or `AppleProvider.privateCloudCompute(...)` directly
from Kotlin. Publication is pending. The [Gradle iOS guide](../docs/ios-gradle.md)
shows the ordinary app-owned dynamic framework setup; no Swift backend injection
or SwiftPM dependency is needed. Native Swift applications use the
[standalone SwiftPM package](../apple/README.md). The callback contract below
remains available for custom backends and describes alpha1's KMP integration.

`AppleProvider` implements the shared `InferenceProvider` contract through a small
callback interface implemented by a native backend. It supports Apple's on-device model and
Private Cloud Compute as **separate destinations** with identities
`apple-on-device` and `apple-pcc`. PCC is always `REMOTE` and must be independently
allowed by routing policy.

The common bridge compiles on all repository targets to run the same cancellation,
race, availability, and streaming tests. Real Foundation Models inference is an
Apple-platform integration supplied by the native Gradle adapter or
[Swift companion](../apple/README.md).
JVM/Android compilation does not make Apple's native service available there.

## Custom backend integration

For a custom backend or alpha1 KMP integration, create the native backend in your Swift application entry point and inject it into
your shared Kotlin code as an `AppleBackend`. Shared Kotlin then uses
`AppleProvider(backend)` in its provider registry. No Swift SDK types leak into the
shared inference request contract.

For a standalone Swift consumer, `AppleProviders.onDevice()` and
`AppleProviders.privateCloudCompute(entitlementGranted:)` construct the provider.
The PCC flag records host configuration; it cannot grant an entitlement from Apple.
The host must meet Apple's current developer, hardware, region, and OS requirements.

## Native behavior

- On-device Foundation Models are guarded by iOS 26 availability. PCC is guarded
  by iOS 27 availability and explicit host entitlement configuration.
- Each generation creates a new native session. The adapter neither owns hidden
  chat history nor performs cloud fallback internally.
- Native snapshots remain cumulative snapshots. The common runtime normalizes
  them into `InferenceEvent.TextUpdated` events.
- Output token reserve is forwarded as `maximumResponseTokens`.
- Exact input token counting is used for on-device models on iOS 26.4+. PCC lacks
  a public tokenizer in the pinned SDK, so it and older on-device APIs use explicit
  UTF-8 byte estimates. These estimates are conservative for typical text, not a
  formal tokenizer bound. Keep a framing safety margin and handle overflow.
- Native usage is reported on iOS 27+, and remains unknown on older APIs.
- Task cancellation flows from Kotlin to Swift, including cancellation before a
  native operation handle is returned. Completed handles are also released.
- The callback buffer defaults to eight events, with a 262,144-character snapshot
  limit. A producer that outruns the consumer fails explicitly; no text is silently
  dropped. Both limits can be configured in the Kotlin constructor.
- Refusals, invalid inputs, and unknown native errors fail closed. Arbitrary native
  error descriptions are not attached to public failures.

Swift operations are independent, using one session per generation. There is no
shared model-memory scheduler in this adapter; the runtime's future resource
coordination remains a separate milestone.

## Native guided schemas

`AppleStructuredBackend` is an optional extension of the original callback SPI.
It provides schema compatibility, schema-aware counting, and native structured
streaming without changing existing backend implementations. The provider reports
structured capability only for this extension and retains text streaming.

The Swift companion maps the bounded core schema vocabulary to runtime
DynamicGenerationSchema values for both on-device Foundation Models and PCC.
Required and nullable fields remain independent. Nullable schemas need iOS 26.4+;
PCC retains its iOS 27+, eligibility, and entitlement requirements. Current adapters
reject wide integers, Char constraints, and Foundation Models schemas with
canonically equivalent property/enum spellings that Swift cannot distinguish.

Structured previews replace previous JSON; they are provisional even if their JSON
looks closed. The bridge collects the final native response and requires complete
content before completion. Counts include the prompt, schema, and framing as explicit
estimates. Typed success still requires the shared strict parser and validator.

## Build and verification

From the repository root, run:

```sh
./gradlew :adapter-apple:jvmTest :adapter-apple:testAndroidHostTest :adapter-apple:iosSimulatorArm64Test
./gradlew :adapter-apple:syncAppleFramework
```

The second task builds a local static XCFramework for the companion package. It
requires macOS and Xcode. Native integration tests use a simulator and synthetic
inputs. Actual staged KMP inference is recorded in the
[Apple model checks](../validation/releases/results/2026-12-11/apple-model/README.md).
Thermals, cancellation latency on physical hardware and entitled PCC requests
remain outside that simulator evidence.

References: [Kotlin reverse import](https://kotlinlang.org/docs/native-lib-import-stability.html#swift-library-import),
[Foundation Models](https://developer.apple.com/documentation/foundationmodels),
[PCC integration](https://developer.apple.com/documentation/foundationmodels/adding-server-side-intelligence-with-private-cloud-compute),
[PCC eligibility](https://developer.apple.com/private-cloud-compute/).
