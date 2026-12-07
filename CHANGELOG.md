# Changelog

## Unreleased

No version has been published. `0.1.0-alpha1` is a proposed first experimental
release name; the build remains `0.1.0-SNAPSHOT` with provisional group
`dev.ondevice.ai`. Repository ownership, publication namespace and release
metadata require maintainer confirmation.

### Added

- Kotlin Multiplatform provider contracts, normalized streaming, cancellation,
  local-only defaults, explicit cloud authorization and global initialization.
- Optional adapters for Apple system models, ML Kit, LiteRT-LM, ONNX embeddings,
  an application-owned Gemini HTTPS proxy, and Android Firebase AI.
- Structured schema validation, bounded JSON syntax repair, same-provider
  correction and native-required constraint integration where supported.
- Canonical chat sessions, rolling context selection and explicit local
  compression, with optional SQLDelight session persistence.
- Local chunking, semantic retrieval, bounded RAG context and optional
  SQLDelight vector persistence.
- Android, SwiftUI and Compose Multiplatform examples, opt-in trained-model
  validation and scoped hardware receipts in the device checklist.
- Credential-free local Maven staging for library modules, generated KMP
  publications, source JARs and verified SDK license packaging. This prepares
  inspectable local artifacts and does not enable a public repository, signing
  or release upload.

### Local preparation evidence — 7 December 2026

- Four real Qwen/MiniLM workflow methods passed on Pixel 9 Pro XL. Scoped
  CROSS-07 context selection, CROSS-08 explicit local compression and CROSS-11
  incremental indexing now pass. Compression includes a fresh summary
  invalidated by clearing derived memory and same-process SQLite reopening.
  The [workflow report](validation/device/results/2026-12-07/qwen-workflows/README.md)
  retains the exact limits and earlier insufficient clear assertion.
- One [provisional Qwen CPU benchmark](validation/device/results/2026-12-07/qwen-benchmark/README.md)
  passed on Pixel 9: 81 measured requests in 303,243 ms, excluding one warmup;
  p95 first-visible/completion latency 1,066/5,588 ms, process-lifetime VmHWM
  2,190,016,512 bytes and maximum thermal status 1. This release-derived,
  nondebuggable workload does not close broader CROSS-17 resource acceptance.
- The [local artifact audit](docs/releases/staged-artifact-review.md) passed
  for all 19 libraries / 88 publications, with resolved Native path and Android
  license-packaging findings. Isolated JVM, Android and KMP common/JVM/both iOS
  staged consumers passed. These are local artifact/compilation checks.
- Local shared verification passed in 39 seconds / 808 tasks; native simulator,
  iOS device compilation and ABI verification passed in 49 seconds / 426 tasks.
  Reports contain 2,306 platform test executions with zero failures, errors or
  skips, including common tests repeated across targets, plus 301 offline
  Python checks. These are current preparation results, not a frozen-candidate
  or public-release attestation.

### Experimental scope and limitations

Provider support is conditional on the OS, hardware, model artifact and runtime.
The [alpha assessment](docs/releases/alpha-readiness.md) and
[device checklist](validation/device/checklist.json) describe tested scopes;
earlier debug APK receipts are not verification of a future Maven release.
The live checklist has 37 PASS, 2 OBSERVED_UNAVAILABLE, 78 BLOCKED and
43 NOT_APPLICABLE slots.

Open CROSS criteria remain open until their individual acceptance conditions
have matching evidence. New workflow tests do not establish spontaneous malformed
model output or refusal handling merely by injecting a validation failure, nor
do they imply automatic background compression, app-process restart, reboot
recovery or multi-turn RAG when only narrower cases were executed.

Eligible physical Apple-system inference, remote Gemini/PCC workflows, broader
sustained resources, energy, older/low-memory devices, 16 KiB pages and remaining
context/storage edges require their own recorded acceptance. Model schemas,
summaries and supplied citations do not certify factual correctness.

The first supported version window and API compatibility policy have not been
declared. Local source snapshot `e18bb629` and reachable history were scanned:
four matches at two prose locations were independently reviewed as non-secret.
No zero-match or complete security claim is made; subsequent evidence/docs
commits and the eventual public-release candidate need their own binding.
Dependency legal/vulnerability review, SBOM, verified security disclosure,
namespace, version and source-publication decisions remain open. Source has not
been uploaded, and no GitHub push, repository creation, tag or publication is
authorized by this preparation work. Fresh post-freeze candidate checks remain
separate from the local passes above.
