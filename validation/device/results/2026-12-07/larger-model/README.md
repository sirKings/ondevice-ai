# Qwen larger-model result — 7 December 2026

**PASS:** one physical Pixel 9 Pro XL method exercised the real
Qwen2.5-1.5B-Instruct INT8 model through the Kotlin LiteRT provider. The
[receipt](pixel-9.json) retains all runner phases, asset and APK hashes,
transport verification, source bindings, observations and cleanup.

The phone reported Android 17, API 37, ARM64 and 4,096-byte pages. The test used
LiteRT-LM 0.20.0 CPU, a 2,048-token context and a 64-token output allowance in
the isolated debug automation host. Its APKs have no INTERNET permission.
Pixel 8 and iOS were not used for this larger-model experiment.

## Assets and checks

The [fixed lock](../../../../text-models/qwen2.5-1.5b-int8.lock.json) pins the
Apache-2.0 model's upstream and conversion revisions. All four files—the
1,597,922,856-byte weights, conversion card, upstream card and license—were
downloaded or verified from cache, checked before transfer, checked after
transfer, and hashed again on the device before native loading. Weights were
transferred separately and were absent from Git and both APKs.

The single method passed all of these assertions:

- Real streamed text completed with nonempty visible output.
- Native constrained decoding produced a Kotlin-validated typed boolean object
  with `NATIVE_REQUIRED`, zero correction attempts and no repair.
- Cancellation after visible text received exactly one native terminal
  acknowledgement before the collecting owner joined; no late callbacks were
  observed, and a subsequent real request completed.
- Repeated loading kept the same declared reservation without another native
  load. Unload, reload and another real generation completed.
- Final declared reservations were zero. Both owned test packages were removed
  without cleanup errors; the ordinary example app and its data were preserved.

## Observations and limits

The first load took **4.322 s**, the first stream produced visible text after
**626 ms**, and that stream completed after **2.749 s**. Native cancellation
acknowledgement followed the request by **97.3 ms**. The method body took
**18.828 s**, excluding APK installation and model transfer. These are single
debug observations, with file cache warmed by asset verification, not cold-load
or release performance guarantees.

The process PSS snapshot after generation was **2,142,788 KiB** (about 2.04 GiB),
and the snapshot after unloading was **254,496 KiB**. These include the entire
test process and are neither peaks nor isolated model memory. Available system
memory was 3,359,956,992 bytes before loading, above the declared 3 GiB
prerequisite, with `lowMemory=false`. The 4 GiB library reservation is an
admission estimate, not an Android memory cap or OOM guarantee.

The 166 input-token count was estimated. Native output-token usage was
unavailable, so no tokens-per-second result is claimed. Typed JSON establishes
schema validation, not answer accuracy. No sustained load, battery, energy,
thermal, low-memory hardware or release-build benchmark was executed.
`CROSS-17` remains **BLOCKED**; the checklist totals remain **34 PASS,
2 OBSERVED_UNAVAILABLE, 81 BLOCKED and 43 NOT_APPLICABLE**.

## Reproduction and provenance

The [usage guide](../../../../text-models/README.md) documents preparation and
the explicit-device runner. The existing SmolLM2 catalog and import limits are
unchanged; this result does not establish import of the larger profile through
the normal sample UI.

The APKs were built from base `89e2d45` with the larger acceptance sources and
Gradle profile present as working-tree changes. Execution began from `053164f`
with the exported-launcher correction uncommitted. The recorded relevant source
hashes match the later local commit `7833772`. This post-run match does not claim
that commit was HEAD when the APKs were built. Exact APK hashes bind this one
physical method to its artifacts.

Host checks passed: 106 Android Python tooling tests, including 40 larger-runner
tests; 16 model-preparation tests; ARM64 APK builds; and Kotlin style checks.
The Android unit-test task was up to date, with 50 passing tests and no skipped
tests in its retained XML. The full KMP suite, ABI validation, coverage and
remote CI were not rerun during this stage.

[Historical attempts](historical-attempts.json) retains two pre-inference
harness failures: an overly broad APK binary-file check, then an attempt to
launch a non-exported activity. The first changed no packages; the second
removed both owned installations cleanly. Neither attempted native inference.
The final passing receipt is from a complete new run using one APK pair.
Raw logs, device selectors, private paths and generated text are excluded.

## Manual sample handoff

The separate **OnDevice AI Qwen** app was then installed on Pixel 9 and
intentionally left open with verified model files for user exploration.
Its [manual receipt](manual-qwen-pixel-9.json) binds its own APK and source hashes.
Android UI Automator observed a complete nonempty response, Stop clearing a
subsequent active preview and enabling Send again, Ready after Home/foreground
return, and another complete nonempty response. These UI observations are
separate from the earlier provider JUnit result and do not time native cleanup.

All 53 Qwen-flavor host tests passed, including three held-cleanup controller
regressions, alongside 120 Android Python tooling tests, 16 model-preparation
tests, the ARM64 build and Kotlin style. An initial owned manual installation
was interrupted and removed cleanly to fix a review-discovered background
cleanup/Stop-state race before handoff. The final installer preserves the
ordinary sample and uses only `dev.ondevice.ai.sample.qwen`.

The [subsequent usability stage](qwen-sample-polish-pixel-9.json) updated that
verified app in place, retaining its model files. Pixel 9 completed real replies
at 128 and 512 requested output tokens. All four reply controls worked; they
were disabled during generation, and Stop cleared the preview and restored the
controls. The selected limit was restored to 256, while the last completed
reply correctly retained its original request limit. System-bar spacing and
dark status icons were visually checked; screenshots and generated text were
not retained. All 55 Qwen-flavor host tests, ARM64 build and style checks passed.
This manual 2,048/512 maximum profile is separate from the frozen 2,048/64
provider acceptance above. Completion notices explain the possible limit;
unknown native finish reasons are not reported as confirmed truncation.
