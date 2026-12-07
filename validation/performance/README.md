# Experimental local inference performance

The [Qwen five-minute CPU profile](qwen-cpu-5min.json) defines one provisional
regression experiment. It does not establish a production SLA or close the
[CROSS-17 production gate](../device/README.md). The
[7 December Pixel 9 evidence](../device/results/2026-12-07/qwen-benchmark/README.md)
passed its numeric budgets while showing about a 96% increase in mean latency
between its first and last 20 requests.

## Run the fixed experiment

Prepare the [pinned Qwen files](../text-models/README.md), then use a new result
directory and an explicitly authorized, unlocked ARM64 Android device with its
screen on:

```sh
python3 samples/android/qwen_benchmark.py \
  --serial SERIAL \
  --model-dir validation/text-models/build/assets/qwen2.5-1.5b-int8 \
  --output validation/performance/build/qwen-run-1
```

Replace `SERIAL` with the intended device selector. The runner does not download
models. It refuses existing isolated test packages and preserves the ordinary
sample and manual Qwen app. `--skip-build` reuses APKs only after the same artifact,
profile, debug-flag, permission and signature checks. Fresh builds select
`sampleBenchmarkTests=true`, disable the other model-test profiles and target ARM64.

The target uses the release-derived `benchmark` build type and is nondebuggable.
A separately debuggable instrumentation APK receives the four verified files;
its signature-protected provider supplies read-only access to the target. The
provider runs in a dedicated process and uses Java/framework classes only,
because the target supplies Kotlin dependencies during instrumentation, not to
standalone test processes. Both APKs use matching local debug signing. No weights
are bundled, and the test target has no Internet permission.

The public `LiteRtProvider` and real Android CPU backend execute one fixed neutral
prompt, with a 2,048-token context and 64-token output reserve. One warmup is
excluded, then sequential real requests continue for at least 300,000 ms and
at least 20 requests. The predeclared provisional budgets are:

- Each request must finish within 30,000 ms.
- Nearest-rank first-visible p95 must be at most 5,000 ms; completion p95 at most 10,000 ms.
- Process-lifetime RSS `VmHWM` must be at most 3 GiB.
- A one-second thermal guard aborts at SEVERE (3), covering load, warmup and measured work.
- Initial available memory must be at least 3 GiB with `lowMemory=false`.
  The declared 4 GiB reservation is admission accounting, not an OS memory limit.

The test has a 390-second cooperative work limit and a 420-second outer test
deadline. Native initialization or cleanup can outlive coroutine cancellation;
the host runner uses a 480-second instrumentation deadline and attempts to stop
its owned target before removing its packages. These are not hard native-runtime
interrupt guarantees. Failure evidence and cleanup errors prevent a passing verdict.

## Interpret the evidence

The runner requires exactly one passing test and a validated passing receipt.
It independently checks raw-request counts, warmup exclusion, percentile results,
sample coverage, thresholds and zero reservations. Reports preserve bounded raw
timing/sample arrays and APK hashes, without generated text, private identifiers,
absolute local paths, certificate fingerprints or arbitrary native diagnostics.

First-visible and completion timings use a monotonic clock after loading and
warmup. Asset hashing warms the file cache, so this is not a cold-start experiment.
Native output usage and finish reasons are unknown; chunks and character counts
are not tokens, and no tokens-per-second result is reported.

PSS is sampled whole-process memory, not a true peak or model attribution.
`VmHWM` is a true process-lifetime RSS high-water value, including setup and UI/runtime
overhead. Current, charge state, temperature and optional energy-counter readings
describe the device. Charging state or a discharging trace alone cannot qualify
model-attributed energy consumption.

Keep failed setup attempts and changes to the harness visible. Preserve any
sustained slowdown even when provisional percentile budgets pass; repeated runs,
controlled environment and representative text/embedding/RAG workloads are still
needed. This experiment does not measure UI frames, answer accuracy, longer manual
reply limits, other devices or the complete production performance envelope.
