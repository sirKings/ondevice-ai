# Library examples

Choose a UI integration:

- [Android Compose](android/README.md): Firebase Gemini launcher and advanced
  local inference, structured output, persistence, and retrieval workflows.
- [Native iOS / SwiftUI](ios/README.md): Apple's on-device provider, global
  initialization, cancellable streaming, and an explicit scripted test mode.
- [Compose Multiplatform](cmp/README.md): shared Android/iOS chat UI and Kotlin
  request controller with a labelled offline provider.

All applications consume the public SDK. Their application classes are excluded
from library publication. Model availability and cloud configuration are specific
to each example; fixture tests do not establish real-model quality.

## Android example

[OnDevice AI Lab for Android](android/README.md) is a runnable consumer of the
library and the application used by its sample UI and device acceptance tests.
Its launcher shows `OnDeviceAi.initialize(...)` with Firebase Gemini followed by
global streaming.
The **Advanced examples** screen demonstrates persistent chat, typed structured
output, and offline note retrieval through the public SDK APIs.

The sample is the ordinary `:sample-android` module in the root Gradle build.
Open the repository root in Android Studio and wait for Gradle sync; the
**Android** view shows `sample-android` alongside the SDK modules. Select its
`demoDebug` build variant and run configuration. The module uses direct project
dependencies on the SDK; sample application code and its models are not
published as SDK artifacts.

The user-facing launcher's Gemini setup needs the project owner's Firebase
configuration and App Check registration. No custom proxy or Gemini API secret
is required. Without configuration the app builds and displays a setup notice;
it never substitutes a scripted answer for Gemini.

In **Advanced examples**, start with **Scripted demo** to explore local workflows
without models. Real Android system inference and imported LiteRT/ONNX models
are separate, explicit choices. Those advanced workflows remain local-only.
Apple Private Cloud Compute is not configured in this Android application.
The [iOS example](ios/README.md) demonstrates the Apple integration separately.

The Android build provides two independent applications:

- **OnDevice AI Lab** (`demo`): the example for users, with package
  `dev.ondevice.ai.sample` and network access for its Gemini launcher.
- **OnDevice AI Lab Tests** (`automation`): an isolated test host with package
  `dev.ondevice.ai.sample.testhost`. Its launcher uses labelled scripted output,
  Firebase auto-initialization is disabled, and both test APKs have no Internet
  permission. Instrumentation refuses to target the user application.

See the [Android guide](android/README.md) for setup, model import, test commands,
resource ownership, and the limits of the example. The lower-level
[trained-embedding validation harness](../validation/embeddings/README.md)
provides independent native numerical and retrieval checks.
