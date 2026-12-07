# Qwen workflow acceptance — 7 December 2026

All four methods passed on **Pixel 9 Pro XL / Android 17 / API 37 / ARM64 /
4 KiB pages**, using real Qwen2.5-1.5B INT8 CPU generation and pinned MiniLM
FP32 / ONNX Runtime 1.24.3 embeddings. The [final receipt](pixel-9.json) binds
the APK pair, all model transfers, four phases, source hashes and cleanup.
Both owned test packages were removed without errors. The ordinary sample and
manual Qwen app were preserved. Pixel 8 and iOS were not used.

## Scoped passes

- **CROSS-07:** Six real turns crossed the configured 2,048-token framed budget
  with a 64-token output allowance. The planner retained a contiguous recent
  suffix, explicitly omitted older context, and preserved complete canonical
  history. Oversized mandatory input returned a typed failure before native
  generation. Counts are conservative estimates, not native tokenization.
- **CROSS-08:** Actual local summary passes retained source history and provider
  provenance. Cancellation after visible output did not commit partial memory.
  Both a candidate made stale by appending a turn and a fresh current-version
  candidate invalidated by clearing derived memory were rejected. Three summary
  passes covered the older prefix. Closing/reopening SQLite preserved that
  summary, and a subsequent real request used it. This is same-process store
  reopening, explicit compression and derived-summary clearing; it does not
  establish automatic background compression, whole-chat deletion, device reboot
  or summary factual accuracy.
- **CROSS-11:** Unchanged sources required zero new embeddings; changing one
  source embedded two replacement chunks while retaining untouched vectors.
  Cancelling after actual embedding and before commit preserved the previous
  coherent index. Deletion remained effective after SQLite reopened. There was
  no process kill or interrupted durable SQL commit.

These three Pixel 9 rows change the live checklist totals to **37 PASS,
2 OBSERVED_UNAVAILABLE, 78 BLOCKED and 43 NOT_APPLICABLE**. A passing method
does not automatically satisfy every broader criterion it touches.

## Partial results retained as open gates

The structured method obtained a valid typed object from actual raw generation,
but observed **zero naturally malformed outputs**. Bounded correction exhaustion
uses an explicitly injected application validator. Actual visible-output
cancellation, unsupported-schema rejection and an authored missing-field fixture
also passed. Genuine malformed-output repair and refusal remain unproved, so
**CROSS-06 stays BLOCKED**.

Real single-turn RAG retrieved eight passages, supplied two and dropped six to
fit the selected budget. Source identities and counted/generated prompt identity
were retained; local generation completed and mandatory overflow failed safely.
Multi-turn RAG is not assessed, so **CROSS-12 stays BLOCKED**. Neither result
establishes answer accuracy or sustained release performance.

## Reproduction and history

Use `samples/android/larger_model_device.py --suite workflows` with the prepared
Qwen model directory and `--embedding-dir samples/android/build/assets/search`.
The [larger-model guide](../../../../text-models/README.md) describes preparation.
The suite selects exactly four methods in
`SampleQwenWorkflowAcceptanceTest` and requires every typed phase receipt plus
the exact JUnit count. Each phase released all declared reservations. The
4.25 GiB combined text/embedding reservation is admission accounting, not an
Android memory limit or measured peak.

The final compiled test sources and runner sources match `f089332`; APK hashes
bind the actual artifacts used. ARM64 compilation and style checks passed.
The fresh-clear report contract passed 22 offline workflow tests. Later runner
safety and signing tests are separate host verification, not extra device cases.

[Historical attempts](historical-attempts.json) retains the initial locked-device
preflight and the earlier four-method pass whose clear check reused an already
stale candidate. Independent review identified that gap; the strengthened case
was compiled and all four methods reran together. Earlier success is not used
to substitute for missing assertions in the final receipt. Prompts, responses,
raw logs, device selectors and private paths are excluded.
