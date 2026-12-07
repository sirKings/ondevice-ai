# Physical iOS acceptance host

This checked-in Xcode project hosts the real-backend tests from
[`../swift`](../swift/README.md) in a normal signed iOS application. A physical
iPhone cannot use the SDK's unsigned, hostless package-test executable.

The host application imports SwiftUI only. The `OnDeviceAIDeviceAcceptanceTests`
target links the local Apple, LiteRT and ONNX Swift products, keeping one Kotlin
runtime in the process. SwiftPM supplies the dynamic `CLiteRTLM` framework to
the test bundle; its runtime search paths include `@loader_path/Frameworks` and
`@executable_path/Frameworks`. Confirm embedding and signing in the built app
before claiming physical model execution.

Prepare the aggregate Kotlin framework and pinned native SDKs using the
[Apple companion instructions](../../../apple/README.md). From the repository
root, prepare the shared test resources with:

```sh
python3 validation/device/prepare_apple_assets.py
```

The preparation tool reverifies and copies 15 cached files: the pinned text and
embedding assets, model cards, catalog, lock, corpus and independent reference.
It performs no downloads. If the caches have not been prepared, first use the
explicit acquisition commands in the [acceptance package guide](../swift/README.md#prepare-existing-verified-assets).

The project references the existing acceptance test sources, including
`TrainedEmbeddingAcceptanceTests.swift`, and copies the resulting ignored Assets
folder into the XCTest bundle. No manual asset merge is needed, and model weights
remain outside Git.

Open `OnDeviceAIPhysicalAcceptance.xcodeproj`, select the shared
`OnDeviceAIPhysicalAcceptance` scheme and choose a paired, unlocked iPhone.
Supply the existing development team explicitly; no account or team is pinned
in this project. Both the host and test target use automatic signing.

From the repository root:

```sh
python3 apple/scripts/run_with_timeout.py --timeout-seconds 600 -- \
  xcodebuild -project validation/device/ios/OnDeviceAIPhysicalAcceptance.xcodeproj \
  -scheme OnDeviceAIPhysicalAcceptance \
  -destination 'platform=iOS,id=YOUR_DEVICE_UDID' \
  -derivedDataPath validation/device/build/physical-ios-host \
  -parallel-testing-enabled NO \
  -only-testing:OnDeviceAIDeviceAcceptanceTests/LiteRTDeviceAcceptanceTests \
  DEVELOPMENT_TEAM=YOUR_EXISTING_TEAM CODE_SIGN_STYLE=Automatic test
```

Choose `FoundationUnavailableDeviceAcceptanceTests` for actual ineligible Apple
Intelligence hardware. Positive `FoundationModelsDeviceAcceptanceTests` require
an eligible device with its model ready. Select classes explicitly: an unavailable
positive model case fails rather than passing as a successful no-op.

The physical iPhone 12 acceptance selection can include these three classes:

```text
OnDeviceAIDeviceAcceptanceTests/FoundationUnavailableDeviceAcceptanceTests
OnDeviceAIDeviceAcceptanceTests/LiteRTDeviceAcceptanceTests
OnDeviceAIDeviceAcceptanceTests/TrainedEmbeddingAcceptanceTests
```

Pass one `-only-testing:` argument for each selected class. This selects three
actual unsupported-device/entitlement checks, four real LiteRT cases and two
trained ONNX cases; it does not claim positive Apple Intelligence inference.

For simulator acceptance, use the [real-model simulator runner](../swift/README.md#simulator-execution).
Its Foundation Models selection includes a bounded cold-readiness prerequisite;
it does not retry generation. Simulator evidence remains distinct from physical
execution. Device identifiers, team choices, provisioning profiles, raw native
diagnostics and model resources must remain outside public result receipts.
