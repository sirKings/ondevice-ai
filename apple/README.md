# Swift companion for Apple Foundation Models

This local Swift package implements `AppleBackend` with Apple's actual Foundation
Models framework. It builds with the repository's pinned Kotlin bridge and the
Xcode 27 SDK. The package deployment target is iOS 17; all model API access is
availability-guarded. On-device generation needs iOS 26+, while PCC needs iOS 27+,
Apple Intelligence-compatible hardware/region, and the managed PCC entitlement.

## Build the bridge first

From the repository root:

```sh
./gradlew :adapter-apple:syncAppleFramework
```

The task creates the ignored `Frameworks/OnDeviceAI.xcframework` consumed by the
local binary target. Generated frameworks and build directories must not be
committed. A hosted versioned binary distribution, checksum, signing, and release
artifact policy are production-release work; this package currently uses a local
artifact built from this checkout.

## Native entry point

```swift
import OnDeviceAI
import OnDeviceAIApple

let local = AppleProviders.onDevice()
let pcc = AppleProviders.privateCloudCompute(entitlementGranted: true)
// Pass providers to your shared Kotlin application configuration.
```

Only pass `true` after the application has configured Apple's assigned managed
entitlement. Without it, the companion reports missing entitlement and does not
start a PCC request. Apple's API still enforces actual eligibility. The provider
always declares PCC as remote; permission to use PCC does not authorize Gemini.

An existing KMP application should export `adapter-apple` and `core` from its own
shared framework and compile the Swift implementation against that framework.
The generated `OnDeviceAI` artifact is the standalone bridge for this checkout.
Do not embed multiple independently generated Kotlin runtimes in one application.
An aggregator/distribution module may be added before publishing the SDK.

## Swift tests

In this directory, select an installed ARM64 iOS simulator and run:

```sh
xcodebuild -scheme OnDeviceAIApple \
  -destination 'platform=iOS Simulator,name=iPhone 17' \
  -derivedDataPath /tmp/ondevice-ai-apple-derived \
  CODE_SIGNING_ALLOWED=NO test
```

The Swift tests verify entitlement gating, provider classification, estimates, and
safe error mapping without making cloud requests. The common Kotlin suite tests
operation ownership, cancellation races, buffering, and late/duplicate callbacks.
Successful model generation and PCC access are not established by simulator tests.
