# Experimental alpha readiness

Current release preparation: **10 December 2026**. The repository is public and
the maintainer has requested the first alpha release. The corrected hosted
[simulator preflight](https://github.com/sirKings/ondevice-ai/actions/runs/48637398779)
passed. The [fresh Swift package candidate](../../validation/releases/results/2026-12-10/swift-package-candidate.json)
passed all six isolated local consumer tests, and its checksum-bound root SwiftPM
feed is applied. Final candidate CI, real-key signing, public package delivery
and public-registry consumer checks remain pending. Earlier sections retain
their historical evidence and scopes.

The [first full public candidate run](https://github.com/sirKings/ondevice-ai/actions/runs/48647978585)
passed tooling, Android/JVM and Apple Kotlin checks but timed out the Swift Xcode
command after all 52 cases reported success; the whole command remains failed.
A local reproduction also exposed a 10-second first-ONNX-load test deadline.
The [targeted correction](../../validation/releases/results/2026-12-10/swift-cold-start-correction.json)
preserves assertions and successful-exit requirements, passes all 52 Swift tests
and eight lifecycle tests locally, and awaits a corrected hosted producer.

The [corrected producer](https://github.com/sirKings/ondevice-ai/actions/runs/48654190406)
passed the SDK Swift command, then failed native sample UI relaunches after its
first foreground-cancellation case. Its eight sample unit tests passed; three
UI cases failed before new inference. The
[sample isolation correction](../../validation/releases/results/2026-12-10/native-ui-isolation-correction.json)
adds explicit per-test application cleanup and foreground-state verification.
All eight unit and four UI cases pass locally; final hosted acceptance remains
pending. Production code and the release framework inputs are unchanged.

Assessment and progress date: **8 December 2026**. Initial audited source baseline:
`644be8cd11e9e3ba90817a642ad6b9636351cf2c`. This is a local preparation
assessment, not publication approval or a complete security/license audit.
The baseline scan below is historical; later staging and test evidence is recorded
separately. The final candidate commit and source archive are not yet attested.

The 7 December local Maven staging, bounded artifact audit and independent
consumer builds passed. Physical workflows and a five-minute Pixel 9 benchmark
add historical scoped evidence. On 8 December, resolved Maven graphs, an offline
schema-validated SBOM and exact-version advisory checks added dependency evidence;
a Guava update now has bound SBOM, staging/consumer and one physical Qwen
regression result. These are scoped preparation results, not public-release approval.
The final source-security scan, dependency review and public-release identity
still have open gates. An alpha must state its tested providers,
artifacts and hardware; it must not present the full production checklist as cleared.

The later [local Apple distribution stage](apple-distribution.md) passed separate
standalone Swift and app-owned KMP consumer checks for the selected alpha. Its
[receipt](../../validation/releases/results/2026-12-08/apple-distribution.json)
adds local package, staging and compiler evidence without changing the earlier
source, hosted-CI or physical-device receipt scopes.

The subsequent [delivery-preparation stage](public-delivery.md) verified the
Central namespace and prepared an unapplied root SwiftPM overlay for the existing
repository. Its [receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
binds those results and the passing documented alpha stage separately from
package publication.

The later [private-hosting phase](private-hosting.md) was explicitly authorized
on 8 December. Reviewed source history is now hosted privately on GitHub; this
does not approve public visibility, package publication or release metadata.

A later [local preparation](../../validation/releases/results/2026-12-09/local-alpha-preparation.json)
on source `4bf6817` passed a fresh selected-alpha stage, unsigned artifact audit
and JVM, Android, KMP and Apple KMP consumer checks. The
[latest hosted attempt](../../validation/releases/results/2026-12-09/hosted-budget-stop.json)
was rejected before any job steps by an account-level Actions budget restriction;
the unused temporary runner and its private working directories were removed.
Paid hosted runs are stopped. Complete candidate CI, real-key signing and public
publication remain unverified; local checks do not close those gates.

The later [native/Maven attribution review](../../validation/releases/results/2026-12-09/native-maven-attribution.json)
inspected the 26 remaining auxiliary AAR archives, retained exact-version
Reactive Streams terms and rechecked native notice delivery. The separate
[frontend review](../../validation/releases/results/2026-12-09/documentation-frontend.json)
reproduced the JavaScript and CSS assets byte for byte and identified three missing
runtime notice records. Their original texts are retained in the updated
103-resource documentation bundle. Exact native binary/source correspondence,
the Kotlin aggregate's linked-runtime attribution and legal clearance remain
open; these engineering checks do not complete the license review.

The [subsequent local stage](../../validation/releases/results/2026-12-10/documentation-frontend-stage.json)
on exact source `c5e5eb6` passed staging, metadata and unsigned-bundle checks.
All 88 documentation archives deliver the updated notices. The 493 remaining
payloads are byte-identical to the earlier consumer-tested alpha; only the
documentation archives and their checksums changed. The 183 targeted offline
checks passed. Paid hosted runs remain stopped and real-key signing is deferred.

`PASS` below means the named evidence exists within its stated scope.
`NOT_RUN` means the check has not been established for the release candidate.
`PENDING` identifies work underway; `BLOCKED` identifies a missing prerequisite
or implementation. The
[device checklist](../../validation/device/checklist.json) remains authoritative
for device criteria and is independent of this publication checklist.

## Proposed provider scope

The broader physical receipts below are from 7 December. A separate
[8 December Pixel 9 Qwen regression](../../validation/releases/results/2026-12-08/dependencies/pixel-9-qwen.json)
passed with newly built Guava-updated APKs. It refreshes that functional case
only; it does not rerun the workflow suite, sustained benchmark, ML Kit or cloud
acceptance. Pixel 8 was not used for this regression.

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
checkout. The local Maven and standalone Swift checks below prepare inspectable
artifacts; public Maven and SwiftPM delivery still require their own gates.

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
- [x] **PASS within scope — persistent prevention.** The
  [pinned guard](../../validation/security/README.md) checks exact committed
  blobs and locally reachable history, retains exact reviewed prose findings,
  and blocks new findings or incomplete/tampered execution. All **49 offline
  security tests** pass. It runs before CI classification and tooling tests,
  including documentation-only changes. The [new hosted receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48087520542.json)
  records a successful Linux guard step for exact source `02acc47c`; a separate
  local pre-push report binds 523 tracked files and 88 reachable commits to four
  retained reviewed findings and zero unreviewed findings. Local and hosted
  scopes remain distinct; no complete security claim is made.
  [.gitignore](../../.gitignore) explicitly covers local signing keys,
  key stores, certificate bundles and provisioning material, as well as build
  caches, environment files, Firebase configurations and Xcode user state.
  Ignore rules alone do not clean an exposed history or replace scanning.

## License and dependency inventory

The [8 December source review](../../validation/releases/results/2026-12-08/source-security.json)
also scans exact snapshot `ea3b599`, including the dependency tooling, remediation
and SBOM evidence, plus reachable Git patch history. Four matches remain at the
same two independently reviewed prose locations; their commit/TAR line bytes
were reverified. No confirmed credential was found within the pinned scan scope.
Later receipt/docs commits are outside that execution. This supplements the
historical `e18bb629` review above and does not establish complete security.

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
- [x] **PASS within scope — resolved production Maven inventory and SBOM.**
  The [dependency workflow](../../validation/dependencies/README.md) resolves
  **123 configuration contexts across 19 library projects**, including main
  JVM/Android compile and runtime configurations and common/iOS compile
  fallbacks. The initial inventory had **310 Maven coordinates**, all 310 POMs
  retrieved, with **301 direct license declarations and nine direct absences**.
  The [Maven license review](maven-license-review.md) found explicit ancestor
  declarations for those nine; it preserves the direct-only findings.
  The final scoped snapshot has **305 coordinates, 2,164
  component graph instances and 1,132 artifact instances**, with **298 direct
  declarations and seven direct absences**; all 305 POMs are available.
  The updated Maven review verified ancestor declarations for all seven,
  including the exact new Guava parent. Direct-only statuses remain unchanged;
  this is metadata evidence, not legal clearance. **CycloneDX 1.6** was generated
  and [validated offline](../../validation/releases/results/2026-12-08/dependencies/schema-validation.json)
  against the pinned official schema, including **3,297** closed component references.
  Schema validation is a format/structure check, not proof of inventory or
  license completeness. The [8 December evidence bundle](../../validation/releases/results/2026-12-08/dependencies)
  retains the final summary, SBOM, schema result and advisory/staging/device reports.
  Raw inventory SHA-256 is
  `2ade14f0e31bcf306d277825110e7307e962f560ee1e80d3587cbffb05b4f998`;
  [SBOM file](../../validation/releases/results/2026-12-08/dependencies/bom.cdx.json) SHA-256 is
  `70b8623c043efbb68622092eb143fb17985b0c7b20d38a99ac1fd3e1ce86d96c`.
- [ ] **PENDING — complete license, notices and non-Maven inventory review.**
  The selected Maven contexts do not assess every native component inside
  Maven archives, separately acquired Apple binaries, platform/build tooling,
  downloaded models or remote services. Follow the
  [Native review](native-dependency-review.md) and retain applicable upstream
  texts and notices. The SDK's own packaged Apache license does not cover its
  dependencies. A root `NOTICE` is currently absent; derive any notice bundle
  from actual redistribution/attribution requirements. External SBOM license
  entries retain declared names/URLs, without invented SPDX IDs or dual-license
  choices. `licenseReviewComplete` remains false.
- [x] **PASS within local scope — repeatable notice evidence collection.**
  The [offline workflow](../../validation/notices/README.md) and
  [local receipt](../../validation/releases/results/2026-12-08/notice-evidence.json)
  retain exact candidate bytes and gaps. Maven collection verified **275
  archives**, inspected **96 supported nested archives**, and retained **84
  occurrences / 32 distinct contents**. Coordinate statuses remain **40 found,
  10 empty, 214 no candidate and 41 metadata-only**, with **26 uninspected nested
  paths**. Native collection retained **361 records / 127 distinct objects**,
  including **355 occurrence-aware LiteRT entries** and exact ONNX resources.
  All **512 local tooling tests** pass, including **48 notice tests**. These are
  uncommitted-tooling/input/output bindings over base `f4f0318`, not a hosted
  execution or frozen public-candidate attestation. Native source mapping,
  applicability, corresponding source, final artifact delivery/accessibility,
  service terms and clearance remain open. No hosted CI was started in this stage.
- [ ] **PENDING — optional service/runtime terms and product eligibility.**
  Initial POM evidence identifies nine coordinates declaring Android SDK terms,
  three Play Core terms and three ML Kit terms, across distinct optional
  Android adapter graphs. The [license review](maven-license-review.md) records
  those exact initial coordinates and hashes. The public ML Kit GenAI additional
  terms include 18+ use/client-audience requirements and Preview/Experimental
  production restrictions; product eligibility and distribution need review.
  This is a service condition, independent of the SDK source's Apache license.
  Likewise distinguish Apple frameworks/entitlements and Google cloud terms.
  No compatibility or redistribution clearance is established here.

## Publication prerequisites

- [x] **PASS within scope — authorized private GitHub hosting.**
  The private [sirKings/ondevice-ai repository](https://github.com/sirKings/ondevice-ai)
  was created with verified administrator access and `main` as its default
  branch. The authorized explicit `main` push contained **77 reviewed commits**,
  with tip `dac73f251bc9e0b1bc6ede05534ec51498f1537b`. The fresh pre-hosting
  source/history preflight retained four known prose matches and found no new
  confirmed credential within that scope; no zero-match or complete security
  claim is made. [Private-hosting evidence](private-hosting.md) distinguishes
  this later authorization from the earlier local-only phases and scan receipts.
- [x] **PASS within scope — registered and verified Central namespace.**
  After the maintainer approved an empty public `sirKings/tr6aljflvu` ownership
  repository and verification submission, the signed-in Central Portal showed
  **`io.github.sirkings` — Verified**. The library's `ondeviceai` subgroup and
  selected alpha identity remain as recorded in the
  [publication record](publication-proposal.md). The GitHub API confirmed the
  library repository remains private; no source or artifact was uploaded to the
  challenge repository. The [delivery receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
  records this authorized external change. Explicit candidates may now declare
  `release.namespaceConfirmed=true`; default snapshot coordinates and tags are
  unchanged. Publisher credentials, transport, signatures and package acceptance
  are not established by namespace verification. Public authorship/privacy and
  disclosure decisions remain separate.
- [x] **PASS within setting/entry-point scope — private disclosure route.**
  The [10 December source launch](../../validation/releases/results/2026-12-10/public-source-launch.json)
  made the repository public with explicit approval, enabled GitHub private
  vulnerability reporting (HTTP 204), and read it back (HTTP 200, `enabled: true`).
  The signed-out reporting entry point was observed and led to sign-in.
  [GitHub documents](https://docs.github.com/en/code-security/how-tos/report-and-fix-vulnerabilities/configure-vulnerability-reporting/configure-for-a-repository)
  private disclosure separately from Watch/email notification preferences.
  The current alpha policy requires an enabled route and verified public entry
  point, without claiming tested delivery. Authenticated non-admin submission
  and end-to-end notifications remain **NOT_RUN**. Existing preferences were
  preserved at the maintainer's request; no SLA or monitored email is promised.
  Earlier private-repository/404 observations remain historical evidence.
  No test report is authorized or required by this setting/entry-point check.
- [x] **PASS — 7 December local Maven staging and bounded artifact inspection.** The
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
- [x] **PASS — 7 December isolated staged consumers.** The standalone JVM smoke, Android
  assembly and KMP common/JVM/iOS ARM64/iOS simulator compilations passed; the
  JVM consumer was refreshed after final staging. These
  [consumer builds](../../validation/consumers/README.md) resolve SDK coordinates
  from local staging without project substitution or Maven Local. They establish
  artifact consumption and compilation, not native device inference or Swift
  package distribution.
- [x] **PASS within scope — Guava-updated staging, audit and isolated consumers.**
  The initial Android constraint change is committed as `ca7cce8`; the subsequent
  outgoing-constraint refinement passed targeted verification and restaging in
  **8 seconds / 1,238 tasks**. Actual staged Gradle module metadata and four
  independent consumer graphs confirm that LiteRT API has no Guava dependency,
  LiteRT runtime selects `33.7.2-android`, and ML Kit API/runtime both select
  `33.7.2-android`. Fresh JVM, Android and KMP consumers passed, including
  Android assembly in **35 seconds** and KMP compilation in **10 seconds**.
  The [final staging audit](../../validation/releases/results/2026-12-08/dependencies/staging.json)
  passed with zero findings for **19 libraries / 88 publications / 493 selected
  files**. The new selection manifest SHA-256 is
  `4d865fc1d723b84a6f4730fa917dfbf007e2f718e2fde4b0381372dfae1a5d42`;
  the 7 December manifest remains historical, not the new selection.
- [x] **PASS within scope — updated physical Qwen dependency regression.**
  [One actual Qwen CPU test](../../validation/releases/results/2026-12-08/dependencies/pixel-9-qwen.json)
  passed on Pixel 9 Pro XL / Android 17 / API 37 / ARM64 / 4 KiB pages with
  Guava-updated debug APKs. The phase took **17,378 ms**, with **609 ms** to
  first visible output and **2,628 ms** for the measured generation. Native JSON,
  active cancellation acknowledgement (about **94.7 ms** observed), reuse, reload and zero retained
  reservations passed, with no cleanup errors. Both owned test packages were
  removed; normal/manual apps were preserved and Pixel 8 was untouched.
  The relevant source hashes match `b25b878`, which includes the final API
  constraint and consumer checks. The APK build completed before that commit;
  later source matching is not a clean or reproducible-build attestation.
  This functional run does not refresh sustained performance, ML Kit, remote
  providers or the broader hardware matrix.
- [x] **PASS within local scope — selected alpha staging and Apple distribution.**
  The [distribution guide](apple-distribution.md) and
  [receipt](../../validation/releases/results/2026-12-08/apple-distribution.json)
  bind separate `io.github.sirkings.ondeviceai:*:0.1.0-alpha1` staging:
  **19 libraries / 88 publications / 493 payloads**, **1,972 checksum sidecars**
  and **2,465 manifest-bound files**, with zero audit findings. A standalone
  Swift consumer uses the prepared package directory without Gradle. Six Swift
  simulator tests and one app-owned KMP ownership test passed on iOS 27.2 with
  Xcode 27.2, with zero failures/skips. Three unsigned generic ARM64 builds also
  passed: Swift device, KMP device and KMP simulator. The KMP host resolves staged
  KLIBs and uses one app-owned `OnDeviceAI` umbrella, without a second SDK core.
  The aggregate now exports eleven modules, including sessions and structured
  output; exported Kotlin APIs do not automatically create Swift Codable/async
  façades. Scripted Swift streaming/cancellation/unavailability and public
  structured/session/retrieval contracts were exercised; the KMP test checks
  reference identity and idle global-runtime ownership without inference.
  Notice resources were accessible. Complete attribution/source mapping,
  final signed-app embedding and broader platform/device qualification remain
  open. This stage used no trained model, cloud inference or physical device.
- [x] **PASS within local scope — documented alpha staging and audit.**
  `build/maven-staging-alpha-docs-04` passed for **19 libraries / 88 publications /
  581 payloads**, **2,324 checksum sidecars** and **2,905 manifest-bound files**,
  with zero findings. All **88 required documentation archives** have verified
  module identity. The audit counted **1,397 declaration HTML pages / 98 anchor
  occurrences**, repeated across publications rather than unique APIs. All
  88 POMs match the selected public project/SCM/developer fields; personal email
  is absent. `stageLibraries`, `validateReleaseMetadata` and full ktlint passed
  using the verified namespace. Selection manifest SHA-256 is
  `aae4ef0cc815526c6cc331661d1929729a634ff6ff392fba139a0ef0b8347bca`.
  The [delivery receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
  retains this new selection without replacing the earlier 493-payload alpha.
  Generated-asset attribution remains open: the core documentation contains
  seven JavaScript files and ten fonts. The shape pass is not legal clearance,
  publication approval or a new ABI result; default/alpha ABI proof is separate.
- [x] **PASS within local scope — documentation notice bytes and unsigned review.**
  The [notice-delivery receipt](../../validation/releases/results/2026-12-08/documentation-notice-delivery.json)
  binds final `build/maven-staging-alpha-notices-02`, which passed
  `stageLibraries`, `validateReleaseMetadata` and ktlint. All **88 staged javadoc
  aliases** deliver the verified **100 resource files / 93 original license and
  notice texts / 88 component or candidate records**, plus a readable root
  `third-party-notices.html`. **52 static assets** are pinned and the two
  generated metadata files validated. Original bytes and whitespace are retained;
  package/root/Prism and font-package/project terms remain distinct.
  [Unsigned preparation and checking](unsigned-review.md) passed for local
  `build/central-unsigned-review-02` using corrected code:
  **581 payloads / 2,324 sidecars / 2,905 ZIP
  entries**, **76,932,357 ZIP bytes**, **581 missing signatures / 0 present**.
  ZIP, plan and audit match prototype `review-01` byte for byte. All
  readiness/signing/upload/legal flags remain false. Compiled
  `main.js`/`main.css` surviving-module correspondence and overall native/Maven
  source/legal review remain open; byte delivery is not complete compliance.
- [x] **PASS within local scope — signing preparation and public-only verifier.**
  The [signing receipt](../../validation/releases/results/2026-12-08/signing-preparation.json)
  records 694 local Python tests, including 67 release-tooling tests. The
  [workflow](signing.md) prepares a preliminary workspace with exact unsigned
  evidence, 581 payloads and 2,324 checksum sidecars. Its fingerprint pin is null;
  all 581 signatures remain missing. Temporary TEST-ONLY RSA keys exercise real
  cryptographic verification, expiry, revocation and mutation failures. These
  tests create no maintainer key or release signatures. The verifier checks one
  selected payload and only the revocation information supplied in its public
  certificate; complete signed-candidate validation remains open. Interactive
  real-key creation, backup, distribution and publisher setup remain pending.
- [x] **PASS within local scope — actual public release certificate and key pin.**
  After maintainer-run creation, the [public-key receipt](../../validation/releases/results/2026-12-08/release-key.json)
  records successful inspection of `sirKings`, RSA 3,072, no email, expiring
  8 December 2027. New `central-signing-workspace-02` pins its complete primary
  fingerprint and matches the prior unsigned review. All 581 payload signatures
  remain missing; public checks establish no private-key possession, passphrase
  protection or backup/recovery proof. No code changed or test suite was rerun;
  all 30 prior tooling source bindings still match committed bytes. Release CI,
  protected secrets, public-certificate distribution and complete signed-artifact
  checks remain pending.
- [x] **PASS within local scope — manual CI signing components.**
  The [pipeline receipt](../../validation/releases/results/2026-12-08/ci-signing.json)
  records 744 passing Python tests, one explicit opt-in integration skip in the
  cheap run, and separate acceptance signing/verifying all 581 copied payloads
  using an encrypted TEST-ONLY key. The [workflow](ci-signing.md) separates the
  secret-free producer from the manual signer, binds run/attempt/commit/policy
  and reviewed plan SHA-256, and verifies complete output before retention.
  No real-key operation, CI secret/environment setup, hosted run, push or
  publication occurred. Real signatures remain missing; key backup/recovery,
  hosted protections, real-key signing, certificate distribution and final
  source/notice/candidate gates remain open.
- [ ] **BLOCKED for public Maven binaries — publisher and final artifact gates.**
  The earlier alpha staging command supplied group/version/staging-directory overrides
  only; optional project/SCM/developer POM fields were omitted in that selection. A separate
  negative invocation supplied the selected metadata and approval flag, with
  `release.namespaceConfirmed=false`, and failed only for namespace approval as
  expected before portal verification. Preserve that historical negative result.
  Publisher credentials, approved transport, signatures and complete candidate
  checks remain open. No remote publication repository or signing/upload flow
  is enabled.
- [ ] **BLOCKED for public SwiftPM delivery — hosting and final app checks.**
  The prepared standalone directory now has local package and consumer proof.
  The source-checkout [apple/Package.swift](../../apple/Package.swift) remains a
  separate integration path. The user selected the existing repository root;
  its overlay has local manifest proof but remains unapplied. Asset URLs were
  neither checked nor uploaded, and no release tag exists. Complete notice
  review and final app embedding/signing need separate evidence before a public
  installation URL is advertised.
- [ ] **NOT_RUN — final public-source/binary provenance.** Define frozen candidate
  artifacts, content hashes, signing/attestation policy and reproducible source
  provenance. The selected Maven archives have passed the bounded inspection
  above. Local Apple producer metadata now binds source inputs, toolchain and
  framework trees as worktree-candidate evidence; it is not a clean, hermetic or
  independently attested build. The final source archive and public-candidate
  binding remain separate. Existing device APK and local-staging
  hashes are not signed public-release provenance.
- [x] **PASS — preparation documentation refreshed.** The
  [changelog](../../CHANGELOG.md), [local publishing guide](local-publishing.md)
  and [security policy](../../SECURITY.md) retain experimental scope and open
  release gates. The policy now describes optional SQLDelight persistence and
  application-owned lifecycle, encryption and backups. Alpha identity is
  selected; the supported-version window and compatibility policy remain open.

## Candidate verification

- [x] **PASS within local scope — notice and unsigned-bundle tooling.**
  The [new receipt](../../validation/releases/results/2026-12-08/documentation-notice-delivery.json)
  records **649 Python tests across twelve suites** passing on the corrected source,
  including **16 notice + 22 unsigned-bundle tests**, with all three checker
  findings closed. The initial 645-test run remains historical. Normal no-Dokka
  behavior is unchanged; the new Python 3.12 verifier is required only for the
  opt-in documentation maintainer build.
  This stage adds no inference, device, simulator or ABI test result and changes
  no SDK public API. It generated no credentials/keys, performed no signing,
  push, Actions run or account change; repository privacy and namespace status
  remain as previously verified.
- [x] **PASS within local scope — feed and documentation preparation checks.**
  The [delivery receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
  records **611 Python tests across eleven suites**, including **22 feed tests**.
  The 144-file root overlay has six source targets, three remote binary/checksum
  references and zero package dependencies. `monorepo-02` matches the
  `dump-package`-tested `monorepo-01` byte for byte. No dependency or binary asset
  was downloaded by that parse. Normal builds avoid Dokka resolution/generation;
  the explicit documentation mode has an offline core proof. The full documented
  staging pass is recorded separately above; actual hosted-asset consumption
  remains open.
- [x] **PASS within local scope — Apple distribution tooling and source checks.**
  The [local distribution receipt](../../validation/releases/results/2026-12-08/apple-distribution.json)
  records **578 Python tests across eleven suites**, plus full root ktlint and
  ABI checks. The seven Apple consumer simulator cases and three generic builds
  above apply to their exact prepared artifacts. These passes do not replace
  the final public-candidate test, scan, coverage or device gates below.
- [x] **PASS — verification gates are configured in source.**
  [CI](../../.github/workflows/ci.yml) has read-only repository permissions,
  action references pinned by commit, offline tooling tests, host/native
  compilation, ABI and SQLDelight migration checks, and the 90% JVM coverage
  gate. The Gradle distribution is pinned by URL and SHA-256. Opt-in model
  harness compilation is separate from weight download and device execution.
- [x] **PASS — 7 December local verification.** Shared JVM/Android-host, ABI,
  style, migration and 90% JVM Kover gates passed in **39 seconds / 808 tasks**.
  The native simulator/device-compilation and ABI check passed in **49 seconds /
  426 tasks**. XML reports total **2,306 platform test executions**: 720 JVM,
  783 Android host, 698 iOS simulator, 55 Qwen sample and 50 lab sample, with
  zero failures, errors or skips. Common tests repeat across targets; these are
  not 2,306 unique cases. Seven offline Python suites also passed **301 tests**.
  Those were local runs of the then-current preparation sources, not attestation of a
  frozen release candidate or proof of device-model behavior.
- [x] **PASS within scope — 8 December local dependency-stage verification.**
  The shared batch passed in **87 seconds / 828 tasks**; the native/local-staging
  batch passed in **51 seconds / 1,428 tasks**. Eight offline Python suites
  passed **366 tests**, including **65 new dependency-tool tests**.
  Targeted constraint/staging and fresh consumers subsequently passed
  as recorded above. These results apply to the source inputs tested in those
  runs; the separate actual Qwen regression has its own APK/source binding.
  These scoped local passes are not signed public-release provenance or a full
  post-freeze candidate attestation.
- [x] **PASS within scope — third-run hosted SDK, compilation and artifact checks.**
  The [third CI run](https://github.com/sirKings/ondevice-ai/actions/runs/48054391400)
  tested source `7e6e90d`. Linux passed **390 Python tests** and all Gradle
  checks. Apple native checks, **52 Swift SDK tests**, both metadata-only
  acceptance compilations, the staging audit (**19 libraries / 88 publications /
  493 selected files**) and all three isolated consumers passed. These are
  source/fixture/simulator/compilation results, not trained-model or cloud
  inference acceptance. The earlier reported SDK count of 19 covered only
  constraints/Foundation; the complete raw-log suite count is 52. Prior receipts
  retain their original records.
- [x] **PASS within scope — complete local Apple sample replay.** The
  [local sample receipt](../../validation/releases/results/2026-12-08/apple-samples-local.json)
  binds source `6326e46e740519f70f12b2209c62a3c39c60d027` to Xcode 27.2 /
  iPhone 17 / iOS 27.2 ARM64 simulator execution. Framework preparation passed
  in **24 seconds** using a single-use Gradle process. All **14 tests passed**:
  native sample **8 unit + 4 UI**, and CMP sample **2 UI**, with **zero failures
  and zero skips**. The per-sample combined build/test budget was **1,200 seconds**;
  owned-simulator cleanup passed. XCTest summary schema 0.5.0 and log hashes
  are retained in the receipt. These use scripted/unavailable fixtures and
  establish local simulator evidence; the hosted result has its own attempt-2
  binding below. Trained-model inference is outside this local sample scope.
- [x] **PASS within local scope — native sample runtime-warning follow-up.**
  The [new comparison receipt](../../validation/releases/results/2026-12-08/native-sample-runtime-warning.json)
  binds the candidate `ChatView.swift` bytes to **8 unit + 4 UI tests passed**,
  zero failures/skips and zero XCTest runtime warnings or invalid-frame log
  messages. The Done control was exercised in all four UI cases. Moving it from
  the keyboard toolbar to a focus-dependent bottom inset removed the warning;
  a clean original-source reversal reproduced it. The underlying SwiftUI cause
  remains unproven. The older four-warning receipt is unchanged historical
  evidence. The later hosted source run also passed all sample cases and
  contains zero invalid-frame log messages. Hosted XCTest summary bundles were
  not retrieved, so this is not a hosted summary-warning count.
- [x] **PASS within scope — conservative CI resource policy.** All **464 offline
  tooling tests** pass, including **33 scope/workflow checks**. The
  [policy](../../validation/ci/README.md) preserves the full build commands for
  source/configuration or uncertain changes, while known documentation/new
  receipts use guard/validation only. A full manual candidate run remains
  available; branch protection must require `validation`. This source change
  does not configure protection settings. The hosted source run below verified
  the full-verification path. Documentation fast-path results belong to their
  separate source revision and must not be inferred from a full run.
- [x] **PASS within scope — hosted SDK, samples, staging and consumers.**
  [Run 48062136064, attempt 2](https://github.com/sirKings/ondevice-ai/actions/runs/48062136064)
  completed with **SUCCESS for both jobs** on exact source
  `6326e46e740519f70f12b2209c62a3c39c60d027`. The separate
  [attempt-2 receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48062136064-attempt-2.json)
  binds **390 Python tests**, the Gradle/native/ABI checks, both acceptance
  compilations, staging/audit (**19 libraries / 88 publications / 493 files**)
  and all three isolated consumers. The full Swift SDK suite passed **52 cases**:
  ONNX **11**, LiteRT **22**, constraints **10**, Foundation **9**. Samples passed
  native **8 unit + 4 UI** and CMP **2 UI**: **66 observed Swift cases total**,
  all passed with no observed skips and three `TEST SUCCEEDED` summaries.
  The **1,200-second** sample budget is now verified by hosted execution;
  simulator boot and SDK-test budgets remain **180/600 seconds**.
  This is fixture/simulator/compilation evidence, without trained-model, cloud
  or physical-device inference. Subsequent commit `8ff093f` differs only in
  documentation/receipts; the tested revision remains `6326e46e`, not that tip.
- [x] **PASS within scope — local-first hardening batch hosted verification.**
  [Run 48087520542](https://github.com/sirKings/ondevice-ai/actions/runs/48087520542)
  passed all three jobs on source `02acc47c1adc02e07878d833dc3167a76a63b17d`.
  Its [receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48087520542.json)
  retains **464 Python tests**, **52 Swift SDK + 14 sample cases**, three
  `TEST SUCCEEDED` markers, all acceptance compilations, the **19-library /
  88-publication / 493-file** audit and all three isolated consumers. The selected
  artifact manifest SHA-256 is
  `a5aa416be2284177730b2a3a901cd961781c3d8f97d7d5cc08cc7980be197cd0`.
  The raw Apple log contains zero invalid-frame messages. These are source,
  fixture, simulator and artifact checks; cloud, trained-model and physical-device
  acceptance remain separate. Later receipt/docs changes are not the tested SHA.

The [first run](https://github.com/sirKings/ondevice-ai/actions/runs/48042354991)
(`dac73f2`) and [second run](https://github.com/sirKings/ondevice-ai/actions/runs/48048937473)
(`f0c2f74`) failed during earlier simulator creation/readiness stages. Those
historical failures and corrections remain in [private hosting](private-hosting.md);
the third run's sample deadline failure remains specific to `7e6e90d`.
**Attempt 1** of run 48062136064 ended before execution with zero steps because
of an account-level Actions startup restriction. Its immutable
[attempt-1 receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48062136064.json)
remains historical and is not replaced by attempt 2. Those earlier failures no
longer describe the current hosted result.

- [ ] **NOT_RUN — final public-candidate verification.** Run all
  applicable shared, Android host, iOS simulator, ABI, style, migration and
  coverage gates after source freeze; record the commit and artifacts. The
  [dated receipts](../../validation/device/results/2026-12-07/README.md)
  document the earlier local-only scope. Actual hosted runner/setup observations
  now belong to the separate private CI runs above; they do not rewrite those
  historical receipts or attest a future public-release candidate.
- [x] **PASS within scope — exact-version Maven advisory query and replay.**
  The initial completed OSV query returned **three advisory records** affecting
  Guava `31.0.1-jre` in the ML Kit Android graph and `33.5.0-android` in the
  LiteRT Android graph. Scoped Android constraints select `33.7.2-android`.
  The [subsequent query](../../validation/releases/results/2026-12-08/dependencies/advisories.json)
  covered all **305** patched Maven coordinates and
  returned `complete_no_known_advisories`; replay of the captured exchanges
  reproduced the result offline. This reports what that database returned for
  those exact versions and capture. It does not establish absence of unknown
  vulnerabilities, independent exploitability/range analysis, native-binary
  coverage or global security completion. `securityComplete` remains false.
- [ ] **PENDING — release dependency integrity and complete security review.**
  Artifact sizes/SHA-256 and POM hashes are recorded, but global Gradle dependency
  verification metadata and dependency locking remain disabled. The workflow
  deliberately avoids turning them on indiscriminately for samples, tests and
  build plugins. Review a scoped enforcement/lock policy, refresh the advisory
  capture for the eventual candidate, and complete the excluded native/tooling
  scopes. Local hashes and a zero-known-match query do not replace those gates.
- [ ] **BLOCKED for broad production claims — remaining device criteria.**
  Keep remaining structured/RAG edges, remote authorization, eligible Apple
  hardware, durable-write faults, reboot recovery, lifecycle, energy and broader
  sustained-resource/hardware/OS/page-size criteria visible in the live checklist.
  An experimental provider scope can be narrower; its release notes must not
  silently convert those blockers into passes.

## Next source changes

1. Preserve the verified Central namespace and selected alpha identity in the
   [publication record](publication-proposal.md). Preserve the documented-stage
   audit, complete its generated-asset attribution review and configure reviewed
   publisher credentials, transport and
   signatures. Decide public exposure of historical authorship metadata and the
   selected GitHub private-reporting transition. No contact or ownership proof
   should be invented by a build script.
2. Finish the applicable third-party notice/legal review and excluded
   native/tooling/model scopes. Retain the scoped Guava artifact/consumer/SBOM,
   ancestor and Qwen evidence, and keep initial/patched advisory histories separate.
   Bind the eventual release source to a fresh scan and retain the hosted
   secret-scanning gate. Keep service terms and sample-only dependencies distinguishable from
   redistributable SDK code.
3. Preserve the standalone Swift and KMP app-owned framework paths, with one
   Kotlin core owner. Retain their local staging/audit/consumer bindings and
   rerun them when artifacts change. Prepare approved public SwiftPM hosting
   and final app embedding/signing separately.
4. Freeze the candidate, rerun the declared CI/device scope and final archive/
   history checks, then review the concrete staged outputs. Publication, tags,
   public-visibility changes and release uploads remain separate actions from
   the authorized private hosting.

The initial audit ran no Gradle tasks, tests, native/device operations, publication,
account changes or network uploads. Later local results came from separate test
and staging runs. Those earlier local-only phases did not authorize source upload;
the later private repository creation, reviewed-history push and hosted CI were
explicitly authorized as recorded above. This documentation update performed no
device operations or source/artifact uploads. The later empty public namespace
challenge repository and portal submission had their own explicit approval.
The repository became public with explicit approval on 10 December. The later
release request authorizes publication work; tags, package signing and public
package acceptance still require their concrete artifact checks.
