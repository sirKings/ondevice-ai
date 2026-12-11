# Changelog

## 0.1.0-alpha2 — 11 December 2026

Available from Maven Central and Swift Package Manager. Consumer instructions
use `0.1.0-alpha2`; the published alpha1 remains unchanged. [Public consumer
checks](validation/releases/results/2026-12-11/alpha2-package-release.json) passed
for JVM, Android, KMP/native iOS and six exact-tag SwiftPM tests.

- Fixed false Apple model unavailability when the OS reports `AVAILABLE` before
  initializing context metadata. Both Apple backends now prepare local resources
  without generating text and wait for the actual capacity within a cooperative
  deadline. Added shared readiness, cancellation and lifetime regression tests.
- Updated CMP startup to tolerate transient model readiness and added strict
  staged-consumer Apple inference checks using an ordinary iOS app lifecycle.
- Added Gradle-only native iOS modules `adapter-apple-ios`, `adapter-onnx-ios`
  and `adapter-litert-ios`. Their KLIBs carry native static code and linker
  metadata; KMP apps use their own dynamic framework without an SDK SwiftPM
  package or app-written backend. These modules are not in `0.1.0-alpha1`.
- Added Kotlin factories, explicit downloaded-model lifecycle, portable runtime
  notice accessors and native cancellation/drain tests. Apple system frameworks
  remain availability-checked and weak-linked; PCC authorization stays explicit.
- Updated the CMP iOS example to initialize the native Apple provider from Kotlin,
  with actual availability reporting and explicitly selected scripted UI tests.
- Added independent staged Gradle/Swift consumer validation and pinned native
  producer tooling. The standalone Swift products retain their existing native
  dependencies separately from the new KMP modules.
- Kept native LiteRT weight caches under the application's Caches directory,
  independent of installed model files, with stable per-model directories and
  explicit disk-budget documentation. Real Qwen/ONNX simulator acceptance and
  the CMP sample's native startup/stream/Stop checks are recorded separately.
- Recorded real local Apple streaming, provider reuse and native JSON in an
  ordinary UIKit app consuming pre-release SNAPSHOT KMP artifacts on iOS 27.0 and 27.2,
  plus real CMP iOS 27.2 generation without a skip. These warm-environment
  checks are [scoped simulator evidence](validation/releases/results/2026-12-11/apple-model/README.md),
  not eligible physical-device or public alpha2-package qualification.

## 0.1.0-alpha1 — 11 December 2026

First experimental release through Maven Central and Swift Package Manager,
using group `io.github.sirkings.ondeviceai` and maintainer name `sirKings`, with
no personal POM email. The immutable tag is
[`b61a3a2`](https://github.com/sirKings/ondevice-ai/tree/0.1.0-alpha1).
See the [alpha1 release](https://github.com/sirKings/ondevice-ai/releases/tag/0.1.0-alpha1)
for its original installation and verification; the
[current release notes](docs/releases/alpha-release-notes.md) describe alpha2
installation and migration. The dated preparation entries below retain their original scope; their unpublished status describes those
earlier stages.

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
- Published Kotlin modules with sources, generated API documentation, retained
  notices and verified release signatures. Native Swift installation uses the
  root package and three checksum-bound XCFramework assets.

### Public source launch — 10 December 2026

- Made `sirKings/ondevice-ai` public at reviewed source `52c6e3a`, following
  explicit approval for exposure of the existing Git history and retained GitHub
  content. No history rewrite, release tag or package upload was performed.
- Enabled GitHub private vulnerability reporting and verified its setting.
  Observed the signed-out report link and sign-in requirement; authenticated
  non-admin submission and end-to-end notification delivery remain untested.
  Notification preferences were preserved by maintainer choice; notification
  readiness remains unverified. The
  [launch receipt](validation/releases/results/2026-12-10/public-source-launch.json)
  records the exact transition and check scope. Paid CI remains stopped.

### Public launch preparation — 10 December 2026

- Added [draft alpha release notes](docs/releases/alpha-release-notes.md) and an
  [experimental support scope](docs/support.md), distinguishing implemented
  features, build targets, observed device/model tests and remaining acceptance.
  Maven and hosted SwiftPM packages remain unpublished.
- Prepared the selected GitHub private vulnerability reporting transition,
  including setting readback, reporter-view and notification checks. The
  repository remains private; reporting is not yet verified as operational.
  No personal disclosure email or response SLA is introduced.
- Public exposure of repository history and existing GitHub surfaces remains a
  separate maintainer decision. Paid Actions runs remain stopped.

### Attribution evidence and notice correction — 9–10 December 2026

- Inspected all 26 auxiliary archives recorded by the Maven notice collector,
  retained version-specific Reactive Streams terms and rechecked native notice
  bytes. Tagged native recipes identify source candidates without attesting
  the released binaries' exact source or build flags.
- Reproduced the documentation JavaScript and CSS assets byte for byte, then
  decoded actual source-map references. Added missing original notices for
  css-loader 6.11.0, style-loader 3.3.4 and webpack 5.94.0. The bundle now retains
  96 original texts across 91 component/candidate records and 103 resources.
- All 183 targeted checks passed. A fresh local alpha stage verified the updated
  bundle in all 88 documentation archives. Only those archives and their 352
  checksum sidecars changed; the other 493 payloads match the earlier tested
  alpha. The [delivery receipt](validation/releases/results/2026-12-10/documentation-frontend-stage.json)
  preserves the exact source and prior consumer-test scope. Native/source and
  terms review, real-key signing and publication remain pending.

### Manual CI signing preparation — 8 December 2026

- Added optional unsigned-candidate preparation to manual CI and a separate
  manual-only signing workflow. Normal push/PR jobs receive no signing secrets.
  Producer/source/run-attempt/policy and reviewed plan digests are checked before
  the isolated core Gradle signer loads credentials into memory. No application
  build runs with signing secrets, and only fully verified output is retained.
- Added complete public-only batch verification, current-at-completion expiry
  checks, safe subprocess/cache/dump boundaries and a committed public key policy.
  The [pipeline receipt](validation/releases/results/2026-12-08/ci-signing.json)
  records 744 passing Python tests with one explicit opt-in integration skip in
  the cheap run. Separate full acceptance signed and verified copies of all
  581 payloads using a disposable encrypted TEST-ONLY key.
- No real maintainer private key was accessed/exported, no CI secrets/environment
  configured, no hosted Actions run started, and no source push, tag or package
  publication performed. Real-key and hosted integration remain pending.

### Local signing preparation — 8 December 2026

- After maintainer-run key creation, verified the actual public `sirKings`
  certificate (RSA 3,072, no email, expiry 8 December 2027) and pinned its full
  fingerprint to a fresh checked unsigned workspace. The
  [public-key receipt](validation/releases/results/2026-12-08/release-key.json)
  retains both certificate and workspace digests. All 581 signatures remain
  missing. No private key/passphrase was read or exported, no CI secret created,
  and no signing or publication performed. Code is unchanged; the prior 30
  tooling source bindings still match. The preparation bullets below remain
  historical results from before maintainer key creation.
- Added an interactive, user-run `sirKings` release-key setup outside source
  trees, an exact unsigned signing workspace and an offline public-certificate /
  single-payload verifier. Library users keep their own application signing.
- The [new receipt](validation/releases/results/2026-12-08/signing-preparation.json)
  records 694 local Python tests, including 67 release-tooling tests. Temporary
  TEST-ONLY keys exercise actual RSA/SHA-256 verification and policy failures.
  Review fixes bound repeated ZIP metadata reads and protect key-home/input
  paths against unsafe shared directories, symlinks and nonregular files.
- The real preliminary workspace has 581 unsigned payloads, 2,324 sidecars and
  exact copies of the three prior review evidence files. No maintainer key,
  release signatures, publisher credentials, upload, push or Actions run was
  created. Key creation, backups, public distribution, signing and complete
  candidate approval remain pending. Apple app signing remains LENCE LTD.

### Documentation notice delivery and unsigned review — 8 December 2026

- Added exact documentation notice delivery for **52 pinned static assets +
  2 generated metadata files**. Each documentation JAR carries **100 resource
  files**, including **93 original license/notice texts** and **88 component or
  candidate records**, under `META-INF/documentation-notices`. A self-contained
  `third-party-notices.html` is also delivered at the documentation root.
  All 88 staged javadoc aliases passed actual-byte verification. Original
  whitespace is retained with Git attributes for licence paths and narrow
  whitespace rules for generated mirrors. JS package notices, Dokka root/Prism terms and font
  package/project license variants are retained together.
- Final local `build/maven-staging-alpha-notices-02` passed `stageLibraries`,
  `validateReleaseMetadata` and ktlint. The [new receipt](validation/releases/results/2026-12-08/documentation-notice-delivery.json)
  keeps this result separate from earlier documented-alpha and Apple receipts.
  Ordinary builds still avoid Dokka; the new Python 3.12 verifier is required only
  by the opt-in documentation maintainer build.
- The [unsigned review](docs/releases/unsigned-review.md) preparation and check
  passed with corrected code for `build/central-unsigned-review-02`:
  **581 payloads / 2,324 checksum
  sidecars / 2,905 ZIP entries**, in a **76,932,357-byte ZIP**. It records
  **581 missing signatures / 0 present**. Readiness, signing, upload and legal
  flags remain false; this is a local review artifact, not a publishable release.
  Its ZIP, plan and audit are byte-identical to prototype `review-01`.
- The corrected source passed **649 Python tests across twelve suites**, including
  16 notice tests and 22 unsigned-bundle tests. The initial 645-test run remains
  historical. All three checker review findings are closed. No new inference,
  device, simulator or ABI
  tests ran, and the SDK public API is unchanged. No credentials or keys were
  generated, signing performed, GitHub source pushed, Actions started or account
  settings changed in this stage. The private library repository and verified
  namespace are unchanged.
- Complete surviving-module/source correspondence for compiled `main.js` and
  `main.css`, and overall native/Maven source and legal review, remain open.
  Exact retained-text delivery does not establish complete compliance.

### Public delivery preparation — 8 December 2026

- The maintainer approved creation of the empty public
  [`sirKings/tr6aljflvu`](https://github.com/sirKings/tr6aljflvu) ownership
  repository and submission of the Central namespace verification. The
  signed-in portal showed **`io.github.sirkings` — Verified**. The GitHub API
  confirmed the library repository remains private; no source or artifact was
  put in the challenge repository. The [delivery guide](docs/releases/public-delivery.md)
  and [receipt](validation/releases/results/2026-12-08/public-delivery.json)
  distinguish this authorized external change from local preparation.
- Selected the existing library repository root for the native Swift feed.
  The unapplied overlay has **144 bound files**, six source targets under
  `apple/Sources`, three remote binary/checksum references and zero package
  dependencies. `monorepo-02` is byte-identical to the `dump-package`-tested
  `monorepo-01`. The three SDK binaries are absent from the source overlay;
  exact upstream notice text ZIP resources are retained. URLs were neither
  checked nor uploaded, and no dependency or binary asset was downloaded by
  the manifest parse.
- Added optional Dokka **2.3.0** documentation wiring. Normal builds avoid its
  resolution/generation; explicit mode has a successful offline core proof.
  Full documented-alpha staging in `build/maven-staging-alpha-docs-04` and its
  audit passed for **19 libraries / 88 publications / 581 payloads**, **2,324
  checksum sidecars** and **2,905 manifest-bound files**, with zero findings.
  All **88 documentation archives** have verified module identity; **1,397
  declaration HTML pages / 98 anchor occurrences** count repeated publication
  contents rather than unique APIs. All 88 POMs match the selected public
  project/SCM/developer fields, with personal email absent. `stageLibraries`,
  `validateReleaseMetadata` and full ktlint passed with the verified namespace.
  Manifest SHA-256 is
  `aae4ef0cc815526c6cc331661d1929729a634ff6ff392fba139a0ef0b8347bca`.
- All **611 Python tests across eleven suites** passed, including **22 feed
  tests** after the output-containment fix.
  Earlier 21-test feed and other tooling totals remain historical.
- Documentation script/font attribution remains open; the core archive has
  seven JavaScript files and ten fonts. Documentation shape/content passes are
  separate from that review and from the default/alpha ABI proof. No new ABI
  pass is claimed in this delivery-stage result.
- Namespace evidence permits explicit `release.namespaceConfirmed=true`;
  defaults remain unset. The earlier namespace-negative check is preserved as
  historical evidence. Publisher credentials, approved transport, signatures,
  final source/artifact checks, complete notices and signed-app gates remain
  open. This stage made no source push, hosted-CI run, publisher token,
  GPG/Apple signing, artifact upload, tag, cloud/model inference or device call.

### Local Apple distribution preparation — 8 December 2026

- Added a [local distribution workflow](docs/releases/apple-distribution.md)
  for a self-contained standalone Swift package with a Release core, exact
  pinned ONNX/LiteRT archives, companion sources and resource-backed notices.
  Native Swift consumers can add the prepared local directory without Gradle
  or an SDK source-checkout fallback. The aggregate now exports eleven modules,
  including sessions and structured output; Kotlin exports do not automatically
  provide Swift Codable/async façades.
- Added the separate app-owned KMP integration: staged alpha KLIBs feed one
  application `OnDeviceAI` umbrella, and the Apple Swift companion uses that
  core rather than adding a second SDK aggregate. The
  [local receipt](validation/releases/results/2026-12-08/apple-distribution.json)
  records **6 standalone Swift + 1 KMP simulator tests**, all passing with zero
  failures/skips on Xcode 27.2 / iOS 27.2. Three unsigned generic ARM64 builds
  passed: Swift device, KMP device and KMP simulator. The Swift tests use
  scripted text; the KMP test checks identity and idle runtime ownership.
  This stage used no trained model, cloud inference or physical device.
- Explicit `release.group`, `release.version` and `release.stagingDirectory`
  overrides staged the selected alpha locally. Its bounded audit passed for
  **19 libraries / 88 publications / 493 payloads**, **1,972 checksum sidecars**
  and **2,465 manifest-bound files**, with zero findings. Default
  `dev.ondevice.ai:…:0.1.0-SNAPSHOT` coordinates remain unchanged. The stage
  supplied no optional project/SCM/developer POM fields; a separate negative
  check supplied the selected metadata and `metadataApproved=true` but retained
  `namespaceConfirmed=false`, correctly rejecting only namespace approval
  before the later portal verification.
- All **578 Python tests across eleven suites**, full root ktlint and ABI
  checks passed locally. Producer/input/tree hashes, package inventory and
  consumer results are scoped candidate evidence, not an independently attested
  or signed public release. Earlier test totals and receipts remain historical.
- At this local Apple stage, the public SwiftPM feed/root manifest and approved
  hosted binaries were unconfigured. The subsequent overlay/namespace work is
  recorded above. Complete notices/source mapping, final app embedding/signing,
  disclosure delivery and final public-candidate checks remain open. This earlier
  stage made no publication, push, tag, signing or hosted-CI change.

### Release notice preparation — 8 December 2026

- Added [offline notice collectors](validation/notices/README.md) with 48 focused
  tests. The combined ten local tooling suites pass **512 tests**; CI wiring
  includes the new synthetic suite without collecting real SDKs on the runner.
- A [scoped local receipt](validation/releases/results/2026-12-08/notice-evidence.json)
  binds 275 cached Maven archives and 96 supported nested archives to 84
  candidate occurrences / 32 distinct contents. It retains empty, missing and
  metadata-only statuses, plus 26 uninspected nested archive paths.
- The native collector retains 361 provenance records, including all 355
  occurrence-aware LiteRT notice entries and exact ONNX CRLF notice resources.
  The original cached LiteRT ZIP now has independently verified size/hash
  evidence. No SDK binaries, weights or complete SDK archives are copied into
  either generated notice bundle.
- Source mapping, applicable license obligations, final notice packaging,
  service terms and legal clearance remain open. Generated material and raw
  logs remain local; committed receipts contain metadata/hashes. This stage
  ran no Gradle/Xcode, cloud inference, physical-device or hosted-CI work.
- Recorded both native Swift and KMP consumers as release requirements. At this
  notice-collection stage, standalone packaging and separate consumer proof were
  still pending; the later local Apple distribution results are recorded above.
  Source-checkout examples alone were not standalone distribution evidence.
- GitHub private vulnerability reporting is selected for public launch. It is
  unavailable for the current private repository; no route was enabled, report
  sent, visibility changed or release published.

### Private hosting — 8 December 2026

- Added a pinned, fail-closed source/history secret guard for Darwin ARM64 and
  Linux x64. It retains exact reviewed prose findings and rejects new findings,
  incomplete execution and altered tool/policy bytes. Forty-nine offline
  security tests pass; this does not establish complete security clearance.
- Added conservative CI scope selection: every change runs the guard and
  offline tooling tests, while recognized documentation/new-result changes skip
  the expensive build jobs. Source/configuration changes and uncertain inputs
  keep full verification. Heavy jobs cancel superseded full runs independently;
  fast-path documentation runs cannot cancel them. Dependabot groups weekly minor/patch
  updates, with at most three open version-update PRs per ecosystem.
  All **464 offline tooling tests**, including **33 CI-policy checks**, pass
  locally and in [hosted CI](validation/releases/results/2026-12-08/private-hosted-ci-48087520542.json)
  for source `02acc47c1adc02e07878d833dc3167a76a63b17d`. All three jobs
  passed, including **66 Swift cases**, all acceptance builds, staging/audit
  and all three isolated consumers. The Apple log records zero invalid-frame
  messages; hosted XCTest summary bundles were not retrieved.
- Replaced the native sample's keyboard toolbar with a focus-dependent bottom
  Done bar. The [local comparison and full-suite receipt](validation/releases/results/2026-12-08/native-sample-runtime-warning.json)
  records **8 unit + 4 UI tests passed**, zero failures/skips and zero runtime
  warnings. A clean reversal reproduced the original warning. The underlying
  SwiftUI implementation cause was not established; no model, initialization,
  signing or physical-device behavior changed.
- Authorized private [sirKings/ondevice-ai hosting](docs/releases/private-hosting.md)
  was created with verified administrator access and default branch `main`.
  An explicit push of 77 reviewed commits set its tip to
  `dac73f251bc9e0b1bc6ede05534ec51498f1537b`. This is private source hosting,
  without public visibility, tags or package publication.
- The fresh pre-hosting source/history preflight retained four known reviewed
  prose matches, with no new confirmed credential within that scope. It is not
  a zero-match or complete security claim and does not change older receipt
  bindings. Future public exposure of author/committer metadata and public POM
  contact information remain separate maintainer/privacy decisions.
- The [first](https://github.com/sirKings/ondevice-ai/actions/runs/48042354991)
  (`dac73f2`) and [second](https://github.com/sirKings/ondevice-ai/actions/runs/48048937473)
  (`f0c2f74`) hosted failures during simulator setup/readiness remain historical
  in the [private-hosting record](docs/releases/private-hosting.md).
- The [third run](https://github.com/sirKings/ondevice-ai/actions/runs/48054391400)
  for `7e6e90d` passed 390 Python tests, all Linux Gradle checks, Apple native
  checks, 52 Swift SDK tests, both acceptance compilations, the 19-library /
  88-publication / 493-file staging audit and all three isolated consumers.
  Overall CI still failed only in the sample phase: eight sample unit tests and
  foreground-cancellation UI passed, but the next UI test was running at the
  combined 600-second build/test timeout (exit 124); CMP was not run.
  The earlier 19-case SDK count represented only constraints/Foundation; the
  complete raw-log count is 52. Immutable prior receipts are preserved.
- Increased only the sample build/test budget to 1,200 seconds, checked by 38
  local Apple Python tests. Boot remains 180 seconds and SDK tests 600 seconds.
  A [complete local sample replay](validation/releases/results/2026-12-08/apple-samples-local.json)
  passed on source `6326e46e740519f70f12b2209c62a3c39c60d027` after 24-second
  single-use framework preparation: native 8 unit + 4 UI and CMP 2 UI, all 14
  passing with zero failures/skips and successful owned-simulator cleanup.
  The native summary records four invalid frame dimension runtime warnings;
  CMP records zero; the later fix is recorded above. This verifies local simulator
  fixture execution; hosted verification is recorded separately below.
  Trained-model and cloud inference are outside this sample scope.
- **Attempt 1** of [run 48062136064](https://github.com/sirKings/ondevice-ai/actions/runs/48062136064)
  ended before execution with zero steps under an account-level Actions startup
  restriction. Its original receipt remains unchanged historical evidence.
- **Attempt 2 passed both hosted jobs**, on exact source
  `6326e46e740519f70f12b2209c62a3c39c60d027`. The
  [new receipt](validation/releases/results/2026-12-08/private-hosted-ci-48062136064-attempt-2.json)
  binds 390 Python tests, Gradle/native checks, both acceptance compilations,
  staging/audit for 19 libraries / 88 publications / 493 files and three isolated
  consumers. The full SDK suite passed 52 Swift cases (ONNX 11, LiteRT 22,
  constraints 10, Foundation 9); native sample 8 unit + 4 UI and CMP 2 UI also
  passed. All 66 observed Swift cases passed with no observed skips and three
  `TEST SUCCEEDED` summaries. This verifies the 1,200-second sample budget on
  hosted CI. Later `8ff093f` contains only documentation/receipt changes; it is
  not the tested SHA. Model/cloud/physical inference and a warning-free sample
  result are not established by this source/fixture/simulator pipeline.

### Dependency preparation — 8 December 2026

Source snapshot `ea3b599` and reachable history were also scanned locally. Four
matches at previously reviewed prose locations were retained and reverified;
no confirmed credential was found within that scope. Later receipt/docs commits
remain outside the scan, and no complete security claim is made.

- Added owner-resolved production dependency inventory for 123 configuration
  contexts across 19 libraries, recording graph edges, variants, artifact hashes
  and POM evidence. The initial 310-coordinate snapshot retrieved all POMs;
  301 had direct license declarations and nine had ancestor evidence documented
  in the [Maven review](docs/releases/maven-license-review.md).
- Generated CycloneDX 1.6 and validated it offline against the pinned official
  schema. The patched snapshot contains 305 Maven coordinates, 2,164 component
  graph instances and 1,132 artifact instances, with 298 direct declarations
  and seven direct absences. Ancestor declarations were verified for all seven,
  including the exact new Guava parent; direct-only SBOM statuses are preserved.
  Third-party notices, non-Maven/native contents and legal clearance remain open.
- Added scoped Android Guava `33.7.2-android` constraints after the initial
  exact-version OSV query returned three advisory records affecting Guava
  `31.0.1-jre` through ML Kit and `33.5.0-android` through LiteRT. The patched
  305-coordinate query returned `complete_no_known_advisories`, with an exact
  offline capture replay. This is a database/capture result, not a claim that
  the project is vulnerability-free or its full native contents are assessed.
- Shared verification passed in 87 seconds / 828 tasks; the native/local-staging
  batch passed in 51 seconds / 1,428 tasks. Eight offline Python suites passed
  366 tests, including 65 new dependency-tool tests.
  The initial constraint fix is `ca7cce8`; subsequent outgoing-constraint
  verification and restaging passed in 8 seconds / 1,238 tasks. Actual module
  metadata and independent consumer graphs verified LiteRT runtime and ML Kit
  API/runtime select `33.7.2-android`, with Guava correctly absent from LiteRT
  API. Fresh JVM, Android and KMP consumers passed, and the new staging audit
  reported zero findings for 19 libraries / 88 publications / 493 selected files.
- One [actual Guava-updated Qwen regression](validation/releases/results/2026-12-08/dependencies/pixel-9-qwen.json)
  passed on Pixel 9 Pro XL. Its phase took 17,378 ms, with first visible output
  at 609 ms and measured generation at 2,628 ms; native JSON, cancellation
  acknowledgement (about 94.7 ms observed),
  reuse, reload and reservation cleanup passed. Owned test packages were removed
  without errors, normal apps were preserved and Pixel 8 was untouched. Source
  hashes match `b25b878`; the APKs were built before the commit and matched
  afterward, without a clean/reproducible-build claim. This is one debug
  functional case, not refreshed benchmark, ML Kit or cloud acceptance.
- The [scoped evidence bundle](validation/releases/results/2026-12-08/dependencies)
  retains the final SBOM, summary, offline schema validation with 3,297 component
  references, exact-version advisory results, staging audit and Qwen receipt.
  Global Gradle verification and locking, final source/candidate scanning, hosted CI,
  service-term/product eligibility and publication gates remain open.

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

No stable compatibility or backport commitment is made for alpha versions.
The final tagged source and reachable history passed the bounded source guard
with four reviewed prose findings and zero unreviewed findings; the
[publication receipt](validation/releases/results/2026-12-11/public-package-release.json)
binds that result separately from earlier snapshot scans. No zero-match or
complete security claim is made.
The scoped Maven SBOM and advisory progress above do not complete dependency
legal/notice or security review. In particular, public ML Kit GenAI terms include
18+ use/client-audience and Preview/Experimental production conditions; optional
adapter inclusion does not establish product eligibility. Authenticated external security
disclosure submission and end-to-end notification delivery remain untested;
the enabled route and public entry point have been checked. Public source,
package delivery, the immutable tag and signing have their own later
authorization and acceptance evidence. These do not change the scopes of the
earlier local-only preparation or private-hosting receipts.
