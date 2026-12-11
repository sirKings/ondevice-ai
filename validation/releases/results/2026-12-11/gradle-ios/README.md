# Gradle-only iOS acceptance

[acceptance.json](acceptance.json) binds native implementation `30decbe`, cache fix
`43e04fd` and producer `e09e4d2` to scoped local evidence. KMP applications use
Gradle dependencies with their own dynamic framework; no SDK SwiftPM package or
app-written bridge is required.

The final independent consumer passed both architecture links and real Qwen
text, native JSON, cancellation/reload and simultaneous ONNX checks on iOS 27.2.
All 15 copied inputs and both host model checksums stayed unchanged. The native
cache was created in app Caches, removed after unloading, and left no adjacent
model-cache changes. Owned simulators were deleted. An earlier iOS 18.5 run is
recorded separately.

Native cache tests passed 18 cases. CMP passed three UI cases with one explicit
Apple-model-unavailable skip, and nine common controller tests. The final
required-documentation audit passed 97 publications, 650 payloads and 2,600
sidecars with zero findings. Public native producer fetching passed.

New SDK Maven artifacts remain unpublished; `0.1.0-alpha1` is unchanged.
These checks establish the recorded integration cases, without general physical
hardware, performance, minimum-OS, security or legal clearance. No hosted CI,
physical/cloud inference, signing-key, notification or spending changes occurred.

Compiler-cache correction: `kotlin.native.cacheKind` was unsupported/ignored by
Kotlin 2.4.21 (removed in 2.3.20); the earlier cache-disabling claim was not
established. Successful runs used compiler defaults. Historical pass results
and the separate runtime XNNPACK cache-location evidence remain unchanged.
