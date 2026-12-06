# Library examples

[OnDevice AI Lab for Android](android/README.md) is a runnable consumer of the
library and the application used by its sample UI and device acceptance tests.
Its launcher shows `OnDeviceAi.initialize(...)` followed by global streaming.
The **Advanced examples** screen demonstrates persistent chat, typed structured
output, and offline note retrieval through the public SDK APIs.

The sample is the ordinary `:sample-android` module in the root Gradle build.
Open the repository root in Android Studio and wait for Gradle sync; the
**Android** view shows `sample-android` alongside the SDK modules. Select its
`demoDebug` build variant and run configuration. The module uses direct project
dependencies on the SDK; sample application code and its models are not
published as SDK artifacts.

The basic screen uses an explicitly labelled scripted provider, so no model
download is needed. In **Advanced examples**, start with **Scripted demo** to
explore the full workflow. Real
Android system inference and imported LiteRT/ONNX models are separate, explicit
choices. The Android example registers local providers only. Cloud routing,
Gemini, and Apple Private Cloud Compute are not configured in this application.
There is no iOS sample application yet.

The Android build provides two independent applications:

- **OnDevice AI Lab** (`demo`): the example for users, with package
  `dev.ondevice.ai.sample`.
- **OnDevice AI Lab Tests** (`automation`): an isolated test host with package
  `dev.ondevice.ai.sample.testhost`. Instrumentation refuses to target the user
  application.

See the [Android guide](android/README.md) for setup, model import, test commands,
resource ownership, and the limits of the example. The lower-level
[trained-embedding validation harness](../validation/embeddings/README.md)
provides independent native numerical and retrieval checks.
