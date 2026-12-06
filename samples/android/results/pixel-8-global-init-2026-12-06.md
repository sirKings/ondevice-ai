# Global initialization and basic launcher — 6 December 2026

All ten Pixel 8 instrumentation checks passed after introducing `OnDeviceAi` and
the basic launcher. The [JSON receipt](pixel-8-global-init-2026-12-06.json) binds
the APK/catalog/model hashes and source revisions without a device identifier or
generated text.

The two new basic checks exercise the actual global API: Application initializes
it once, a request completes through `OnDeviceAi.stream`, and cancellation drains
across activity recreation before another request starts. The basic example is
explicitly scripted and does not claim model inference.

The four existing advanced UI checks and four native phases also passed. Real
LiteRT chat, native-required typed output, MiniLM retrieval, and persisted RAG
continue to work under **Advanced examples**. The system model reported
unavailable; no system download or generation was attempted.

The new initialization API has 19 common tests passing on each of JVM, Android
host, and iOS simulator targets. The sample's 40 unit tests, 50 offline tooling
tests, Kotlin lint, and API compatibility checks passed. Measured JVM line
coverage was 97.8%, above the existing 90% gate.

Runtime sources are recorded at `78b52d4`, sample sources at `3637d9b`. Source
records are not a reproducible-build attestation. Test packages were removed
after the run. The normal example was updated to the basic launcher while
preserving its existing private data.

This is scoped fixture acceptance, not a factual-accuracy, energy, sustained
performance, cold-process recovery, or 16 KiB-page execution claim. Gemini,
Apple Private Cloud Compute, an iOS app, and successful Android system-model
generation remain outside this Android receipt.
