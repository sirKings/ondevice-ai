# Experimental Qwen CPU benchmark — 7 December 2026

The Pixel 9 Pro XL passed the predeclared provisional budget. Latency nevertheless
nearly doubled across the run. This supplies partial sustained-text evidence;
the broad CROSS-17 production gate remains **BLOCKED**.

[pixel-9.json](pixel-9.json) retains the measured requests, samples, thresholds,
APK digests, cleanup results and source hashes. It records:

- One excluded warmup, then **81 real requests over 303,243 ms**, with 304 samples.
- First-visible p95 **1,066 ms**, within the provisional 5,000 ms budget.
- Completion p95 **5,588 ms**, within the provisional 10,000 ms budget.
- Process-lifetime RSS high-water `VmHWM` **2,190,016,512 bytes**, within 3 GiB.
  This is a whole-process high-water value, including setup; it is not model-attributed
  memory. Maximum sampled PSS was 2,059,426 KiB, not a measured true PSS peak.
- Maximum sampled thermal status **LIGHT (1)**, below the SEVERE (3) abort boundary.
- Zero native failures, late callbacks or remaining declared reservations.
  Both owned test packages were removed, with no cleanup errors.

## Sustained trend

Comparing requests 1–20 with requests 62–81, mean first-visible latency rose from
472.30 to 925.20 ms (**95.89%**), and mean completion rose from 2,620.75 to
5,134.80 ms (**95.93%**). The corresponding window p95 values rose from
506 to 1,084 ms and from 2,719 to 5,588 ms. These are descriptive windows from one
run, without confidence intervals or repeated-run stability evidence.

Every measured response contained 139 characters. Native output-token usage and
finish reasons were unavailable, so these character counts do not establish token
throughput or why a response ended. Battery temperature was 31.1°C initially,
37.7°C finally, and at most 38.4°C. All battery-status samples indicated discharging;
the energy counter was unavailable. These device observations do not establish
model energy consumption or a causal thermal-throttling explanation for the slowdown.

## Scope and provenance

The [fixed profile](../../../../performance/qwen-cpu-5min.json) uses the pinned
Qwen2.5-1.5B INT8 artifact, LiteRT-LM 0.20.0 CPU, a 2,048-token context and a
64-token output reserve. The target was nondebuggable and derived from release;
the isolated transport APK was debuggable, with matching signatures verified.
This uses local debug signing, not production signing. Asset verification warmed
the file cache, and model loading/warmup are excluded from measured request latency.

APK SHA-256 values bind the executed artifacts. Twenty relevant workspace files
match the later local commit `2542fdbd2035528021fd1ffcfc7eb184598f0338`.
Execution began from `f089332` with uncommitted build configuration. This does not
claim a clean build, an APK built with that later commit as HEAD, or reproducibility.
Private device identifiers, absolute local paths, certificate fingerprints, raw
logs and generated text are omitted.

[historical-attempts.json](historical-attempts.json) preserves four setup failures:
an SDK 37 certificate-output parsing rejection before installation, an early
unclassified harness failure, missing transient URI access, and a provider read
failure after signature permission succeeded. None reached native inference.
Scoped diagnosis of the final setup failure found a missing Kotlin runtime in
the standalone test-provider process: instrumentation dependencies come from the
target and are unavailable to that separate process. The successful transport is
a framework-only Java provider with signature permission, HOST UID/signature
checks, four fixed read-only files and no symlink following. Thresholds were unchanged.

Qualified battery energy, UI frame timing, sustained embeddings/RAG, model-attributed
memory and the supported device/model matrix remain open. There is no production
performance or answer-quality claim. See the [benchmark guide](../../../../performance/README.md)
for the reproducible command scope and measurement limits.
