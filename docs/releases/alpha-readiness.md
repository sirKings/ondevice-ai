# Experimental alpha readiness

Assessment and progress date: **7 December 2026**. Initial audited source baseline:
`644be8cd11e9e3ba90817a642ad6b9636351cf2c`. This is a local preparation
assessment, not publication approval or a complete security/license audit.
The baseline scan below is historical; later staging and test evidence is recorded
separately. The final candidate commit and source archive are not yet attested.

Local Maven staging, its bounded artifact audit and independent consumer builds
now pass. Physical workflows and a five-minute Pixel 9 benchmark add scoped
evidence. The final source-security scan, dependency review and public-release
identity still have open gates. An alpha must state its tested providers,
artifacts and hardware; it must not present the full production checklist as cleared.

`PASS` below means the named evidence exists within its stated scope.
`NOT_RUN` means the check has not been established for the release candidate.
`PENDING` identifies work underway; `BLOCKED` identifies a missing prerequisite
or implementation. The
[device checklist](../../validation/device/checklist.json) remains authoritative
for device criteria and is independent of this publication checklist.

## Proposed provider scope

- **Android downloaded text and retrieval: experimental physical evidence.**
  LiteRT-LM 0.20.0 CPU with pinned SmolLM2-135M, plus MiniLM FP32 / ONNX Runtime
  1.24.3 / ASCII tokenization, ran on Pixel 8 and Pixel 9 Pro XL with Android 17
  and 4 KiB pages. Android integrity, request ownership and completed-write
  process recovery have their own [reliability evidence](../../validation/device/results/2026-12-07/reliability/README.md).
  Qwen2.5-1.5B INT8 adds a [Pixel 9 functional result](../../validation/device/results/2026-12-07/larger-model/README.md).
  Four later [workflow methods](../../validation/device/results/2026-12-07/qwen-workflows/README.md)
  passed on Pixel 9: its CROSS-07 context, CROSS-08 explicit compression and
  CROSS-11 incremental indexing criteria now pass. Summary persistence here is
  same-process SQLite reopening; derived-memory clearing has its own fresh-version
  conflict assertion. These runs do not establish automatic background compression,
  whole-chat deletion, multi-turn RAG or factual accuracy.
- **Android sustained benchmark: one provisional Pixel 9 profile.** A
  [release-derived, nondebuggable benchmark](../../validation/device/results/2026-12-07/qwen-benchmark/README.md)
  completed **81 measured requests over 303,243 ms**, excluding one warmup.
  Nearest-rank p95 first-visible/completion latency was **1,066 / 5,588 ms**;
  process-lifetime VmHWM was **2,190,016,512 bytes**, with maximum thermal status
  **1**. This is one pinned Qwen CPU workload on one device, not a production SLA,
  model-attributed peak, energy result or hardware-matrix qualification.
  **CROSS-17 remains BLOCKED.** Older/low-memory hardware, minimum OS and
  16 KiB pages remain unproved.
- **Android system models: provider/device dependent.** The initial
  [physical report](../../validation/device/results/2026-12-07/README.md)
  records actual system/Nano generation on Pixel 9 and observed unavailability
  on Pixel 8. Neither implies universal availability or download eligibility.
- **Apple downloaded models: limited physical evidence.** The same initial
  report records four LiteRT cases and two trained MiniLM cases on iPhone 12 /
  iOS 26.6.2. Native Swift/C embedding compatibility does not establish all
  Kotlin-provider ownership, SQLite retrieval or recovery behavior on iOS.
- **Apple Foundation Models: simulator positives and physical negatives.**
  Six native backend and two public API cases ran on a host-backed simulator.
  iPhone 12 establishes unsupported-device rejection. Positive eligible
  physical-iPhone acceptance, strict Kotlin guided-output integration and other
  open Apple criteria remain explicit limits.
- **Remote Gemini/Firebase and PCC: separate release gates.** Do not infer
  live cloud authentication, streaming, cancellation or authorized fallback
  from local tests or App Check setup. Positive PCC additionally needs eligible
  hardware and the managed entitlement. Keep the
  [remote-provider rows](../../validation/device/README.md) open until their
  matching evidence exists.

The live checklist currently has **37 PASS, 2 OBSERVED_UNAVAILABLE, 78 BLOCKED
and 43 NOT_APPLICABLE** slots. CROSS-06 still lacks genuine malformed-output
repair/refusal evidence, and CROSS-12 lacks multi-turn RAG evidence. The
explicitly injected validator failure and single-turn passage dropping do not
close those criteria.

If the first alpha is source-only, say so and document building from this
checkout. The passing local Maven checks below prepare inspectable artifacts;
public Maven and standalone Swift distribution still require their own gates.

## Source and history checks

- [x] **PASS — bounded current/history recognizer scan at the baseline.**
  Read all **436 tracked working-tree files** and **654 unique reachable Git
  blobs** across **58 commits**, with a 2 MiB per-file/blob content bound. No
  object exceeded that bound and none was skipped. A separate traversal of all
  commit trees covered **439 distinct historical paths**. Recognizers found no
  private-key headers, Google service-account markers, Google API-key patterns,
  AWS access-key IDs, GitHub tokens, OpenAI/Anthropic-style keys, literal OAuth
  refresh tokens or assigned App Check debug-token patterns. Sensitive filename
  checks found no tracked or historical environment/configuration credential
  files, service-account files or signing-key stores. No values were printed.
- [x] **PASS — trained weights absent from the baseline tracked/history inventory.**
  The baseline tree contains fourteen ONNX files: seven authored graphs and
  their seven Swift resource copies, each **455–603 bytes**. Their
  [generator and explanation](../../native-test-fixtures/onnx/README.md)
  identify them as tensor-contract fixtures without trained weights. No
  historical trained-weight, APK, IPA, native-framework or model-ZIP candidate
  was found in the examined path/object inventory. Ignored downloaded models
  and generated build/framework directories are outside the tracked source tree.
- [x] **PASS — local Firebase configuration was excluded at the baseline.**
  `samples/android/app/src/demo/google-services.json` exists locally, matches
  the Firebase client-configuration schema, and is ignored and untracked. It
  was absent from reachable history. Its API-key configuration is Firebase
  client configuration; it is distinct from a service-account private key,
  OAuth refresh token or App Check debug secret. No private-credential field
  names were found in that local JSON. Project identifiers and values are not
  reproduced here. The [sample setup](../../samples/android/README.md)
  already requires each operator's own configuration.
- [x] **PASS within scope — frozen source snapshot and reachable-history review.**
  The [local scanning workflow](../../validation/security/README.md) used the
  verified Gitleaks 8.30.1 binary on source snapshot `e18bb629` and its exact
  5,672,960-byte plain TAR, with all reachable Git patch history scanned separately.
  The [receipt](../../validation/releases/results/2026-12-07/source-security.json)
  preserves **four matches at two ordinary prose locations**, repeated across
  history and archive. Two reviewers verified the commit/TAR line bytes and
  classified all four as non-secret documentation. No confirmed credential was
  found within this scope; this is not a zero-match result. No rule suppression
  or baseline was added, and no source was uploaded. A separate nonfunctional
  synthetic pattern confirmed archive traversal with the same settings.
  Pinned rules, built-in allowlists, depth/decode limits and unreachable objects
  remain limitations. Later evidence/documentation commits are outside this
  frozen archive and history execution. An eventual public release needs its
  own exact candidate binding; this is not complete security clearance.
- [ ] **NOT_RUN — persistent prevention.** Add a reviewed secret-scanning CI
  gate. [.gitignore](../../.gitignore) now explicitly covers local signing keys,
  key stores, certificate bundles and provisioning material, as well as build
  caches, environment files, Firebase configurations and Xcode user state.
  Ignore rules alone do not clean an exposed history or replace scanning.

## License and dependency inventory

- [x] **PASS — baseline project and contribution terms exist.** The root
  [LICENSE](../../LICENSE) contains Apache-2.0 and
  [CONTRIBUTING.md](../../CONTRIBUTING.md) states the contribution terms.
- [x] **PASS — ONNX Apple notices are retained.** The tracked
  [MIT license](../../apple/Sources/OnDeviceAIOnnx/Resources/LICENSE) and
  [upstream third-party notices](../../apple/Sources/OnDeviceAIOnnx/Resources/ThirdPartyNotices.txt)
  are copied as resources by [apple/Package.swift](../../apple/Package.swift).
  The preparation tool pins the official SDK archive and its inner framework.
- [x] **PASS — optional model profiles record provenance.** The
  [SmolLM2/MiniLM catalog](../../samples/android/app/src/main/assets/model-catalog.json),
  [MiniLM lock](../../validation/embeddings/assets.lock.json) and
  [Qwen lock](../../validation/text-models/qwen2.5-1.5b-int8.lock.json)
  pin revisions, sizes and digests. Their declared model license is Apache-2.0;
  Qwen preparation includes both model cards and the upstream license file.
  This is provenance evidence, not a complete redistribution clearance.
- [ ] **NOT_RUN — complete per-target dependency/license inventory and SBOM.**
  No repository-wide inventory or generated SBOM is tracked. Sampled locally
  cached POMs declare Apache-2.0 for Kotlinx, Ktor, Okio, SQLDelight, LiteRT-LM
  0.20.0 and Firebase AI 18.2.0; ONNX Runtime 1.24.3 declares MIT. This does not
  cover every resolved transitive/native component or build tool. Derive the
  inventory from each candidate artifact and retain applicable upstream texts
  and notices. A root `NOTICE` is currently absent; decide its contents from
  actual attribution requirements, rather than assuming its absence alone
  invalidates the project's Apache license.
- [ ] **NOT_RUN — optional service/runtime terms review.** The exact cached
  POM for `com.google.mlkit:genai-prompt:1.0.0-beta4` declares **ML Kit Terms of
  Service**, rather than Apache-2.0. Keep this dependency optional and document
  its distinct terms. Likewise distinguish Apple frameworks/entitlements and
  Google cloud service terms from the SDK's source license. This assessment
  does not determine legal compatibility or grant redistribution rights.

## Publication prerequisites

- [ ] **BLOCKED — hosted identity and namespace.** There are no configured
  Git remotes or tags at the baseline. [build.gradle.kts](../../build.gradle.kts)
  declares provisional group `dev.ondevice.ai` and version `0.1.0-SNAPSHOT`;
  the [README](../../README.md) explicitly says nothing is published. Confirm
  the repository owner/URL, maintainers and an owned publication namespace
  before setting release URLs or claiming usable coordinates. Select the
  alpha version deliberately; this assessment changes no version or tag.
- [ ] **BLOCKED — verified private security reporting.**
  [SECURITY.md](../../SECURITY.md) explicitly requires a verified disclosure
  contact and configured private reporting before first public release.
  Neither a working contact nor a hosted configuration is established here.
  Configure and verify these without publishing private reports or tokens.
- [x] **PASS — local Maven staging and bounded artifact inspection.** The
  [publication convention](local-publishing.md) staged **19 libraries / 88
  publications**. The [artifact audit](staged-artifact-review.md) passed for
  **493 metadata-selected files**, 1,972 checksum sidecars and 228 ZIP containers.
  All 88 license attachments and 176 embedded JAR/AAR license copies match the
  root license. The rebuilt 34 KLIBs have no recognized absolute home/workspace
  paths. The selection manifest SHA-256 is
  `f9a27ad1b780bb0c346e78df40d6deea1c6937affc792ccdfa2170c31ce11c85`.
  Samples, validation apps, trained weights and recognized credential candidates
  were absent from the inspected selection. Initial path/license findings and
  their resolution remain in the audit history.
- [x] **PASS — isolated staged consumers.** The standalone JVM smoke, Android
  assembly and KMP common/JVM/iOS ARM64/iOS simulator compilations passed; the
  JVM consumer was refreshed after final staging. These
  [consumer builds](../../validation/consumers/README.md) resolve SDK coordinates
  from local staging without project substitution or Maven Local. They establish
  artifact consumption and compilation, not native device inference or Swift
  package distribution.
- [ ] **BLOCKED for public Maven binaries — approved release metadata.**
  Project/SCM/developer fields remain omitted, namespace/version remain
  provisional, and the explicit metadata gate intentionally fails. No remote
  publication repository or signing/upload flow is enabled. Select registry
  documentation requirements and reviewed public metadata before remote release.
- [ ] **BLOCKED for standalone Swift binaries — distributable inputs.**
  [apple/Package.swift](../../apple/Package.swift) references ignored local
  `OnDeviceAI.xcframework` and `onnxruntime.xcframework` paths. The documented
  sync task creates a **debug** aggregate framework. A source-checkout workflow
  exists; a public package requiring no local preparation is not ready.
  Choose and verify the distribution model, release configuration, supported
  slices, checksums, embedding/signing and single Kotlin runtime ownership
  before advertising independently consumable Swift binaries.
- [ ] **NOT_RUN — final source/binary provenance.** Define frozen candidate
  artifacts, content hashes, signing/attestation policy and reproducible source
  provenance. The selected Maven archives have passed the bounded inspection
  above; the final source archive, any standalone XCFramework and post-freeze
  candidate binding remain separate. Existing device APK and local-staging
  hashes are not signed public-release provenance.
- [x] **PASS — preparation documentation refreshed.** The
  [changelog](../../CHANGELOG.md), [local publishing guide](local-publishing.md)
  and [security policy](../../SECURITY.md) retain experimental scope and open
  release gates. The policy now describes optional SQLDelight persistence and
  application-owned lifecycle, encryption and backups. The alpha version,
  maintainership, supported-version window and compatibility policy still need
  explicit decisions.

## Candidate verification

- [x] **PASS — verification gates are configured in source.**
  [CI](../../.github/workflows/ci.yml) has read-only repository permissions,
  action references pinned by commit, offline tooling tests, host/native
  compilation, ABI and SQLDelight migration checks, and the 90% JVM coverage
  gate. The Gradle distribution is pinned by URL and SHA-256. Opt-in model
  harness compilation is separate from weight download and device execution.
- [x] **PASS — current local verification.** Shared JVM/Android-host, ABI,
  style, migration and 90% JVM Kover gates passed in **39 seconds / 808 tasks**.
  The native simulator/device-compilation and ABI check passed in **49 seconds /
  426 tasks**. XML reports total **2,306 platform test executions**: 720 JVM,
  783 Android host, 698 iOS simulator, 55 Qwen sample and 50 lab sample, with
  zero failures, errors or skips. Common tests repeat across targets; these are
  not 2,306 unique cases. Seven offline Python suites also passed **301 tests**.
  These are local runs of the current preparation sources, not attestation of a
  frozen release candidate or proof of device-model behavior.
- [ ] **NOT_RUN — post-freeze candidate verification and remote CI.** Run all
  applicable shared, Android host, iOS simulator, ABI, style, migration and
  coverage gates after source freeze; record the commit and artifacts. The
  [dated receipts](../../validation/device/results/2026-12-07/README.md)
  document earlier scoped runs and explicitly say remote CI was not run.
  Verify that the Apple job's `xcode-27` runner label resolves to an available
  runner with the declared SDK/toolchains. This local audit did not inspect
  hosted settings or establish runner availability.
- [ ] **NOT_RUN — dependency integrity and vulnerability checks.** Direct
  versions are pinned, but Gradle dependency verification metadata and a
  resolved dependency lock inventory are not tracked. Review checksums/locks,
  the final dependency graph and relevant vulnerability advisories for the
  candidate. No vulnerability database scan was performed by this assessment.
- [ ] **BLOCKED for broad production claims — remaining device criteria.**
  Keep remaining structured/RAG edges, remote authorization, eligible Apple
  hardware, durable-write faults, reboot recovery, lifecycle, energy and broader
  sustained-resource/hardware/OS/page-size criteria visible in the live checklist.
  An experimental provider scope can be narrower; its release notes must not
  silently convert those blockers into passes.

## Next source changes

1. Confirm release ownership/namespace, alpha version and security-reporting
   details, then populate reviewed public metadata and verify private reporting.
   No host, contact or identity should be invented by a build script.
2. Add a per-target dependency/model inventory, applicable notice bundle, SBOM
   and vulnerability review; bind the eventual release source to a fresh scan
   and add a reviewed secret-scanning CI gate. Keep service terms and sample-only
   dependencies distinguishable from redistributable SDK code.
3. Decide whether the first Apple alpha is explicitly source-only or includes
   a separately verified binary distribution. Retain local staging/audit/consumer
   bindings and rerun them whenever the selected artifacts change.
4. Freeze the candidate, rerun the declared CI/device scope and final archive/
   history checks, then review the concrete staged outputs. Publication, tags,
   remote repository changes and release uploads remain separate actions.

The initial audit ran no Gradle tasks, tests, native/device operations, publication,
account changes or network uploads. Later results above come from separate local
test and staging runs. This documentation update performed no builds, device
operations or uploads. No source was uploaded, and no GitHub push, repository
creation, tag or public publication is authorized by this preparation work.
