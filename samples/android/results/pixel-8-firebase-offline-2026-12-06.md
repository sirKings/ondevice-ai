# Firebase integration and offline regression — 6 December 2026

All ten Pixel 8 instrumentation checks passed after adding the optional Firebase
Gemini adapter and configuring the demo launcher to use it. The
[JSON receipt](pixel-8-firebase-offline-2026-12-06.json) records tested APK/model
hashes, source revisions and validation scope without private configuration or
credentials.

The six UI checks run against an explicitly scripted automation launcher. Real
LiteRT chat, native-required structured output and MiniLM retrieval/RAG passed
in the advanced workflows. The Android system model reported unavailable; no
download or system generation was attempted. Test packages were removed after
the run, preserving the normal sample application's private data.

The Firebase adapter's 22 host tests, sample's 45 unit tests and 51 offline Python
tests passed. Kotlin lint, public API checks, demo/automation debug builds and
release Kotlin compilation passed. Root JVM line coverage was 96.76%, above the
existing 90% gate. Firebase SDK network behavior and native runtimes are outside
that host coverage measurement.

APK manifest inspection confirmed network access and Firebase auto-initialization
in the demo only. The automation host and instrumentation APK have neither.
Optional Google Services configuration processing passed for the demo and was
skipped for automation. The configuration fixture was removed after that check.

The adapter source is recorded at `fc16ce8`, sample source at `49fb899`. These
revision records are not a reproducible-build attestation. Private Firebase
configuration is ignored by Git. Debug builds install the App Check debug
provider; release builds install Play Integrity. Server-side registration and
enforcement remain separate setup steps.

No live Gemini inference or App Check token exchange was validated in this
receipt. This is scoped offline regression acceptance, with no factual-accuracy,
energy, sustained-performance, cold-process recovery or 16 KiB-page execution
claim. Apple Private Cloud Compute and an iOS sample remain outside this Android
run.
