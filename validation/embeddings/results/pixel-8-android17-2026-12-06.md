# Pixel 8 physical embedding acceptance — 2026-12-06

All four instrumentation tests passed on a Google Pixel 8 running Android 17
(API 37), ARM64, with 4 KiB pages and security patch 2026-10-05. The tested source
revision is `bf683add0f37763f3fb093e402ca7a28579cd037`; the source tree was clean.
The [machine-readable report](pixel-8-android17-2026-12-06.json) binds both APK
hashes and the pinned model/corpus/reference identities. No device identifier is
included. Both temporary validation packages were removed and their absence was
independently confirmed afterward.
The debug app was compiled against SDK 36 and targeted SDK 36 while running on
the API 37 device; target-SDK-37 behavior is not covered by this run.

The runtime was ONNX Runtime 1.24.3 CPU, one intra-op thread and one inter-op
thread. The graph is the pinned all-MiniLM-L6-v2 FP32 export, with 384 output
dimensions, empty task prefixes, the ASCII WordPiece profile, and a 256-token cap.

## Correctness and ownership

- All 14 token sequences matched the independent reference exactly. Every vector
  passed in both unpadded and padded-to-256 modes. Maximum component error was
  `9.685754776e-8`, maximum padding difference was the same, and minimum cosine
  similarity was `0.9999999999998637`.
- All four authored retrieval queries returned the expected document first.
  Unchanged document submissions reused existing vectors and index versions.
- Three reload/embed/unload cycles completed. Confirmed unload released the
  declared memory reservation to zero; it does not mean process PSS becomes zero.
- Cancellation while admission was held made no backend inference call. A later
  cancellation request preceded native terminal acknowledgement, and the model
  remained usable afterward. In that single observation, request-to-terminal time
  was 2.51 ms and cancel/join time was 9.26 ms. Kernel entry is not observable in
  this SPI, so this establishes cancellation/drain ordering rather than proof of
  an already-running kernel being interrupted.

## Timing and memory observations

These are debug-instrumentation observations from one phone under its existing
settings. Each embedding input had two warmups and ten measured samples. Session
load/cache state was not controlled; earlier test phases and asset verification
can warm caches. Clocks and CPU affinity were not controlled by the harness.

- A 13-token query had median 78.23 ms, minimum 54.45 ms, and maximum 89.53 ms.
- A 256-token input had median 397.30 ms, minimum 313.18 ms, and maximum 421.16 ms.
- The observed session load took 352.38 ms and unload took 102.25 ms.
- Process PSS snapshots were 95.20 MiB before load, 167.21 MiB after load,
  200.04 MiB after embeddings, and 110.72 MiB after unload. These are process
  snapshots, not peak memory or memory attributable solely to the model.
- During the observational phase, the phone reported charging, battery 66%,
  battery temperature 30.3°C, and thermal status 0 before and after the samples.

The 256 MiB reservation used by the test is an admission estimate, not an OS
memory limit established by these measurements. This run does not establish
energy use, sustained throughput, 16 KiB-page execution, background/foreground
transitions, process-death recovery, iOS hardware behavior, or a broad
model/device/corpus quality envelope. Those remain release acceptance work.

Reproduce using the explicit [physical-device runner](../README.md#physical-android-device).
