# Local Maven staging

The build can stage library artifacts into the checkout's
`build/maven-staging` directory. This is a file-based Maven repository for
inspection and isolated consumer tests. It does not upload anything, use signing
keys, configure a remote publication repository or establish ownership of a
namespace. Dependency/toolchain resolution can still require network access when
the corresponding artifacts are not already cached.

The default group `dev.ondevice.ai` and version `0.1.0-SNAPSHOT` remain
provisional. Explicit overrides can stage the selected
`io.github.sirkings.ondeviceai:*:0.1.0-alpha1` in a separate local directory.
No coordinates are advertised as publicly resolvable, and no tag is created.

## Build and inspect

From the repository root:

```sh
./gradlew libraryPublicationInventory
./gradlew stageLibraries
```

To inspect one library before staging the full set:

```sh
./gradlew :core:publishAllPublicationsToLocalStagingRepository
```

To stage the selected alpha without changing the snapshot defaults:

```sh
./gradlew --offline -Prelease.group=io.github.sirkings.ondeviceai \
  -Prelease.version=0.1.0-alpha1 \
  -Prelease.stagingDirectory=build/maven-staging-alpha stageLibraries

python3 validation/consumers/audit_staging.py \
  --repository build/maven-staging-alpha \
  --group io.github.sirkings.ondeviceai --version 0.1.0-alpha1
```

These overrides select local coordinates and a file destination; they do not
approve a namespace or enable remote publication. This alpha staging command
does not supply optional project, SCM or developer POM fields.

The convention uses `maven-publish` and the Kotlin/Android plugins' generated
publications, including target variants and real source JARs. It does not create
synthetic JVM/Android/native artifacts or empty documentation JARs. Only targets
already configured by each module are published. A module with Android only
does not acquire fictitious JVM/iOS support; the Apple aggregate's KMP artifacts
are distinct from a standalone distributable XCFramework.

The existing root Apache-2.0 `LICENSE` text is included at `META-INF/LICENSE` in
real library JAR tasks, including source JARs. A generated common resource
directory supplies the same text to JVM/Android packaging; inspect the resulting
AAR classpath resources when verifying the candidate. Each publication also
attaches the unchanged text as a `license` classifier with `txt` extension, so
Native KLIB recipients can retain it even where common resources are not packaged.
No KLIB archive is rewritten, and no empty documentation or invented NOTICE is
generated. License-only duplicate handling does not disable class-duplicate checks.

Redistributors must retain the project's license text and any applicable upstream
license/attribution notices. The project's Apache-2.0 license and this packaging
convention do not relicense transitive runtimes, model weights or optional service
terms. The full per-target dependency/license and notice review remains open.

The full task builds every configured publication. Use a compatible host with
the required Android SDK, Java and Kotlin/Native/Xcode toolchains; local staging
does not waive native compilation. The source inventory task does not build
artifacts. Generated staging output is ignored through the existing build rules.

The explicit library allowlist contains 19 modules:

- `core`, `routing`, `runtime`, `testkit`.
- `adapter-apple`, `adapter-gemini`, `adapter-gemini-firebase`, `adapter-mlkit`.
- `model-management`, `local-resources`, `adapter-litert`, `apple-bindings`.
- `structured-output`, `sessions`, `session-storage-sqldelight`.
- `retrieval`, `retrieval-storage-sqldelight`, `embedding-tokenizer`, `adapter-onnx`.

`testkit` is a public KMP testing library. All `:sample*` modules, including the
shared CMP example, and the separate validation applications are excluded.
Adding a module requires an explicit review of this allowlist. Root ABI,
coverage and `check` wiring remain independent of staging.

Inspect the actual `.pom`, `.module`, target archives and source JARs. Confirm
that target dependencies and versions are correct, public APIs/sources are
present, samples/test code/trained weights/private files are absent, required
upstream licenses/notices are retained and no absolute local paths or secrets
have entered the artifacts. Do not infer those results from successful task
execution alone.

## Local Apple distribution results — 8 December 2026

The selected alpha audit passed for **19 libraries / 88 publications / 493
payloads**, with **1,972 checksum sidecars**, **2,465 manifest-bound files** and
zero findings. This is a new alpha selection; the snapshot counts and manifest
below remain historical. The
[receipt](../../validation/releases/results/2026-12-08/apple-distribution.json)
also records **578 Python tests across eleven suites**, full root ktlint and ABI
checks, and the separate Apple consumer results.

The [Apple distribution guide](apple-distribution.md) describes the two paths.
A standalone Swift consumer adds a prepared local Swift package containing a
Release core, exact pinned ONNX/LiteRT archives, companion sources and accessible
notice resources. It needs no Gradle in the consumer and no SDK source fallback.
A KMP consumer resolves alpha KLIBs exclusively from local staging and compiles
the Apple companion against one app-owned `OnDeviceAI` umbrella. It must not add
the standalone aggregate as a second core.

Six standalone Swift simulator tests and one KMP host ownership test passed on
iPhone 17 / iOS 27.2 with Xcode 27.2, with zero failures/skips. Three unsigned
generic ARM64 compile/link builds passed: Swift device, KMP device and KMP
simulator. The Swift cases exercise scripted normalized streaming, cancellation,
unavailability, structured/session/retrieval public contracts, three-product
coexistence and notice access. The KMP case checks shared provider identity and
idle global initialization/shutdown. No trained model, cloud inference or
physical device was used.

The aggregate exports eleven SDK modules, including sessions and structured
output. This does not automatically create Swift Codable/async façades. The
local package is usable from its prepared directory; a public SwiftPM feed/root
manifest was still unprepared at this local Apple stage. Its later overlay proof
is recorded below; approved hosted assets and tag delivery remain open.
Complete notices/source mapping, final signed-app embedding and final public
candidate verification remain separate gates.

## Delivery preparation — 8 December 2026

The maintainer selected the existing library repository root for the native Swift
feed. A local overlay now contains 144 bound files, six `apple/Sources` targets,
three remote binary/checksum references and zero package dependencies.
`monorepo-02` is byte-identical to `monorepo-01`, which passed local
`swift package dump-package`. The overlay remains unapplied; URLs were not
checked or uploaded, and the parse downloaded no dependency or binary asset.
The [delivery guide](public-delivery.md) and
[receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
record **611 Python tests across eleven suites**, including **22 feed tests**.

The optional Dokka 2.3.0 convention attaches real Kotlin HTML API documentation
as the `javadoc` classifier for each library publication. Enable it explicitly
with `-Prelease.documentation=true`; ordinary builds and CI avoid Dokka
resolution and generation. The default/offline core proofs passed. The full
documented alpha in `build/maven-staging-alpha-docs-04` also passed:
**19 libraries / 88 publications / 581 payloads**, **2,324 checksum sidecars**,
**2,905 manifest-bound files** and zero findings. All **88 required documentation
archives** have verified module identity. The audit counted **1,397 declaration
HTML pages / 98 anchor occurrences**, repeated across publications rather than
unique APIs. Selection manifest SHA-256 is
`aae4ef0cc815526c6cc331661d1929729a634ff6ff392fba139a0ef0b8347bca`.

All 88 POMs match the selected public project/SCM/developer fields, without a
personal email. `stageLibraries`, `validateReleaseMetadata` and full ktlint
passed with the verified namespace. This new selection leaves the earlier
493-payload alpha and historical snapshot receipts intact. Generated-asset
attribution remains open: core documentation contains seven JavaScript files
and ten fonts. Shape/content checks do not establish their clearance or a new
ABI result; default/alpha ABI verification is separate.

This stage also made an authorized external change: creation of the empty public
`sirKings/tr6aljflvu` ownership repository and submission of Central verification.
The signed-in portal showed `io.github.sirkings` as **Verified**. The GitHub API
confirmed the library repository remains private. No source push, hosted-CI run,
publisher token, GPG/Apple signing, artifact upload, tag, model/cloud inference or
physical-device operation occurred in this stage.

## Manual release-signing pipeline — 8 December 2026

The [CI signing guide](ci-signing.md) describes the prepared two-stage flow:
explicitly opt into unsigned candidate preparation in the existing CI, review
its plan/source/digests, then manually dispatch the separate signing workflow on
the same commit. PR/push behavior stays credential-free. Only the isolated core
Gradle signing step receives environment secrets; a full public-only batch check
must pass before a three-day signed artifact can be retained. No remote Maven
upload or release/tag action is enabled.

The [pipeline receipt](../../validation/releases/results/2026-12-08/ci-signing.json)
records 744 passing Python tests and one explicit opt-in integration skip in the
cheap run. A separate full acceptance used a disposable encrypted TEST-ONLY key
to sign and verify copies of all 581 frozen payloads through the actual runner,
standalone Gradle build and batch verifier. No real maintainer key was read or
exported, no environment/secrets were configured, and no Actions run or source
push occurred. Hosted integration and real-key possession remain unverified.

## Local release signing preparation — 8 December 2026

The maintainer subsequently created the key locally. Its actual public
certificate passed inspection as `sirKings`, RSA 3,072, no email, expiring
8 December 2027. The [public-key receipt](../../validation/releases/results/2026-12-08/release-key.json)
binds full fingerprint `0D8D02AEC66DDFAE6FC4555AA6D356AE5677F8F8` and certificate
digest to a new checked `build/central-signing-workspace-02`. All 581 signatures
remain missing. Only public material was read/exported; no private-key export,
secret creation, signing or publication occurred. The earlier unpinned result
below is retained as historical preparation. No code changed or test suite was
rerun; all 30 prior tooling source bindings still match committed bytes.

The [signing guide](signing.md) separates library release signatures from
developers' app signing. It provides a user-run interactive `sirKings` key setup,
a frozen unsigned signing workspace and an offline public-certificate /
single-payload verifier. The [new receipt](../../validation/releases/results/2026-12-08/signing-preparation.json)
records 694 local Python tests and a checked preliminary workspace with
581 missing signatures, zero present and no fingerprint pin. Its exact three
unsigned evidence files and all 2,905 extracted repository files are bound.
No real maintainer key or release signatures were created. The private-key
passphrase must be entered locally through Pinentry; key backup, public
distribution, signing and Central acceptance remain later steps.

## Documentation notice delivery and unsigned review — 8 December 2026

The later `build/maven-staging-alpha-notices-02` passed `stageLibraries`,
`validateReleaseMetadata` and ktlint. All 88 staged javadoc aliases passed the
actual-byte notice verifier. Each JAR contains **100 resource files**, including
**93 unchanged original license/notice texts** and **88 component or candidate
records**, under `META-INF/documentation-notices`; a self-contained readable
`third-party-notices.html` also sits at its documentation root. **52 static
assets** are pinned and two generated metadata files validated. Original
whitespace is retained through attributes scoped to the license path. JS package
notices, Dokka root/Prism terms and font package/project variants are retained
together. Normal builds still avoid Dokka; the Python 3.12 verifier is required
only for the opt-in documentation maintainer build.

The [unsigned review](unsigned-review.md) tool prepared and checked local
`build/central-unsigned-review-02` with corrected code:
**581 payloads / 2,324 checksum sidecars /
2,905 ZIP entries**, with a **76,932,357-byte ZIP**. It reports **581 missing
signatures / 0 present**. All readiness/signing/upload/legal flags are false.
The [new receipt](../../validation/releases/results/2026-12-08/documentation-notice-delivery.json)
also records **649 Python tests across twelve suites** passing on the corrected source,
including 16 notice and 22 unsigned-bundle tests, with all three checker findings
closed. ZIP, plan and audit are byte-identical to prototype `review-01`; the
initial 645-test run and earlier selection hashes, counts and receipts remain
historical.

This stage ran no new inference, device, simulator or ABI tests and changed no
SDK public API. It created no credentials/keys and performed no signing, GitHub
push, Actions run or account change. Repository privacy and the verified
namespace are unchanged. Complete compiled `main.js`/`main.css` surviving-module
correspondence and overall native/Maven source/legal review remain open.

## Local results — 7 December 2026

All **19 libraries / 88 publications** staged successfully. The
[bounded artifact review](staged-artifact-review.md) passed for the actual
metadata-selected snapshot `0.1.0-20261207.211158-2`: **493 files**, 1,972
checksum sidecars, 228 ZIP containers and 4,442 archive entries. Its
[sanitized receipt](../../validation/releases/results/2026-12-07/staging.json)
binds selection manifest SHA-256
`f9a27ad1b780bb0c346e78df40d6deea1c6937affc792ccdfa2170c31ce11c85`.

The rebuilt 34 Native KLIBs have no recognized absolute home/workspace paths.
All 88 license attachments and 176 embedded JAR/AAR copies match the root
license, including every Android AAR's nested `classes.jar`. No sample or
validation app, trained weight, recognized private credential or raw device
report was identified in the inspected selection. Earlier native-path and
license-packaging failures are retained as resolved history in the review.
These bounded checks do not establish complete secret detection, dependency
license clearance or a vulnerability review.

The independent [consumer builds](../../validation/consumers/README.md) passed
for standalone JVM execution, Android assembly and KMP common/JVM/iOS ARM64/iOS
simulator compilation against staging. The final JVM refresh also passed. The
JVM uses an authored provider fixture; Android and iOS are compilation checks.
None of these consumer results is physical inference or standalone Swift
distribution evidence. The current local shared and native verification gates
also passed; [alpha readiness](alpha-readiness.md) records their scope.

Any restage needs a new selected-file
digest, artifact inspection and refreshed consumers; these results do not
attest future bytes or approve publication. The separate
[source snapshot review](../../validation/releases/results/2026-12-07/source-security.json)
binds `e18bb629` and its exact TAR: four matches at two prose locations were
independently reviewed as non-secret. Later evidence/docs commits are outside
that scan, and the eventual public release needs its own candidate binding.
That 7 December local-only stage uploaded no source. The later authorized
[private-hosting phase](private-hosting.md) is recorded separately below.

## Private hosting phase — 8 December 2026

The maintainer authorized creation of the private
[sirKings/ondevice-ai repository](https://github.com/sirKings/ondevice-ai), an
explicit push of reviewed `main` history and hosted CI. Private visibility,
administrator access and the default `main` branch were verified. The first
push contained **77 commits**, with tip
`dac73f251bc9e0b1bc6ede05534ec51498f1537b`.

The [first run](https://github.com/sirKings/ondevice-ai/actions/runs/48042354991)
(`dac73f2`) and [second run](https://github.com/sirKings/ondevice-ai/actions/runs/48048937473)
(`f0c2f74`) failed during simulator setup/readiness. Their historical details and
corrections remain in [private hosting](private-hosting.md).

The [third run](https://github.com/sirKings/ondevice-ai/actions/runs/48054391400),
source `7e6e90d`, passed 390 Python tests and all Linux Gradle checks, Apple native
checks, 52 Swift SDK tests, both acceptance compilations, staging/audit for
**19 libraries / 88 publications / 493 files**, and all three isolated consumers.
Its overall result is still **FAILURE**: sample units and foreground-cancellation
UI passed, but the next UI test was running when the combined **600-second**
build/test deadline expired (exit 124); CMP was not run. The sample budget alone
is now **1,200 seconds**, checked by 38 local Apple Python tests; boot and SDK
budgets remain 180/600 seconds. Those passes and the timeout remain specific to
`7e6e90d`. The previously reported 19 SDK cases covered only the constraints/
Foundation subset; raw logs establish the full 52-case SDK suite. Prior receipts
are preserved.

The complete [local Apple sample replay](../../validation/releases/results/2026-12-08/apple-samples-local.json)
passed for source `6326e46e740519f70f12b2209c62a3c39c60d027` on the Xcode 27.2 /
iPhone 17 / iOS 27.2 ARM64 simulator. Framework preparation took 24 seconds in
a single-use Gradle process. All 14 sample tests passed: native 8 unit + 4 UI,
and CMP 2 UI, with zero failures/skips and successful owned-simulator cleanup.
The 1,200-second sample budget was used. The native summary records four invalid
frame-dimension runtime warnings, CMP zero; follow-up remains open. These fixture
tests establish local simulator evidence. The hosted result has its separate
attempt-2 binding below; model inference is outside this sample scope.

**Attempt 1** of [run 48062136064](https://github.com/sirKings/ondevice-ai/actions/runs/48062136064)
ended before execution with zero steps under an account-level Actions startup
restriction. Its [original receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48062136064.json)
remains immutable historical evidence.

**Attempt 2 completed with SUCCESS in both jobs**, on exact source
`6326e46e740519f70f12b2209c62a3c39c60d027`. Its
[separate receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48062136064-attempt-2.json)
binds 390 Python tests, the Gradle/native checks, both acceptance compilations,
the **19-library / 88-publication / 493-file** staging audit and all three
isolated consumers. All **52 SDK Swift cases** (ONNX 11, LiteRT 22, constraints
10, Foundation 9) and **14 sample cases** (native 8 unit + 4 UI, CMP 2 UI)
passed, with no observed skips and three `TEST SUCCEEDED` summaries. The updated
1,200-second sample budget is now verified on hosted CI. The later `8ff093f`
commit changes only documentation/receipts and is not the tested SHA. These are
fixture/simulator/compilation results, without trained-model, cloud or physical
inference. A [later local comparison and 12-test replay](../../validation/releases/results/2026-12-08/native-sample-runtime-warning.json)
records zero native runtime warnings after replacing the keyboard toolbar with
a focus-dependent Done bar. The original-source control reproduced the warning;
the underlying SwiftUI cause remains unproven. The [later hosted hardening run](../../validation/releases/results/2026-12-08/private-hosted-ci-48087520542.json)
passed all three jobs on source `02acc47c1adc02e07878d833dc3167a76a63b17d`:
464 Python tests, 66 Swift cases, all acceptance builds, the same artifact
selection counts and all three consumers. Its selected artifact manifest is
`a5aa416be2284177730b2a3a901cd961781c3d8f97d7d5cc08cc7980be197cd0`.
The Apple raw log records zero invalid-frame messages; hosted XCTest summaries
were not retrieved. The [CI scope policy](../../validation/ci/README.md) preserves
full artifact checks for source/configuration and uncertain changes, while
recognized documentation/new results keep guard/validation without repeating
the heavy jobs.

That private-hosting phase left the file-only Maven staging destination,
provisional default coordinates and publication authorization unchanged. See
[private hosting](private-hosting.md) for the failures, corrections and distinct
source/preflight/privacy scope.

## Owner-approved metadata

Every generated POM receives a module name, description and Apache-2.0 project
license. Project, SCM and developer identity fields are omitted until supplied.
Supply approved values through Gradle properties; no repository host, maintainer
identity or namespace ownership is invented by the convention.

The personal GitHub identity `sirKings` and private `sirKings/ondevice-ai`
repository are verified. The maintainer selected `io.github.sirkings.ondeviceai`,
version `0.1.0-alpha1` and public display name `sirKings`, omitting a personal POM
email. The [publication record](publication-proposal.md) separates these approved
values from publisher setup and final release artifacts. Central now verifies
the parent namespace `io.github.sirkings`; explicit candidates may declare
`release.namespaceConfirmed=true`, while defaults remain unset.
Private repository creation does not populate POM defaults or approve a public
project URL, maintainer identity or contact. Account-lookup contact information
is not publication metadata; do not copy it into POMs. Before any public-visibility
change, decide how historical author/committer metadata should be exposed;
private hosting does not imply a history rewrite or a noreply authorship choice.

Required for the explicit `validateReleaseMetadata` gate:

- `release.projectUrl`: public HTTPS project URL.
- `release.scmUrl`: public HTTPS repository browsing URL.
- `release.scmConnection`: public `scm:git:https://...` connection.
- `release.developerId` and `release.developerName`: approved maintainer identity.
- `release.metadataApproved=true`: maintainer approval of these public values.
- `release.namespaceConfirmed=true`: maintainer confirmation of publication rights
  to the configured group.
- A deliberately selected, non-SNAPSHOT project version in the build.

Optional properties are `release.scmDeveloperConnection`, `release.developerUrl`
and `release.developerEmail`. Any supplied developer email becomes public POM
metadata; choose whether to expose one. These properties contain public metadata,
not signing keys, repository passwords or deployment tokens.

```sh
./gradlew validateReleaseMetadata
```

The default snapshot invocation intentionally fails that gate. An earlier local
negative check supplied the selected alpha group/version and public metadata,
`release.metadataApproved=true` and `release.namespaceConfirmed=false`. It
rejected only the missing namespace approval, as expected before the portal
verification. That historical check did not populate the optional POM fields
in the earlier undocumented alpha selection or establish publisher credentials
or transport. The documented selection above now verifies those POM fields. Local
staging remains available before publication, allowing review of concrete outputs
first.
The task checks structure and explicit approval flags; it does not verify domain
ownership, contact delivery, hosted settings or dependency license compatibility.

No remote publication task is enabled by this convention. Its repository
publication tasks reject destinations other than the configured file staging
repository. A future remote publication change must explicitly require the
metadata gate, authenticated/signing setup and candidate checks after review.

## Separate public-release requirements

Local staging is not release approval. Before publication, retain the verified
namespace evidence, configure publisher credentials/transport/signatures and an
approved private disclosure route, settle documentation artifacts/distribution
requirements for the selected registry,
complete dependency/license/SBOM and credential scans, and run fresh applicable
tests, migrations, ABI, coverage and consumer checks against the frozen candidate.
GitHub private vulnerability reporting is the selected public-launch route, but
is unavailable while this repository is private. It requires a separately approved public-visibility
change, followed by enablement and verification before release. Route selection
alone does not establish notification delivery or authorize sending a test report.

Use fresh isolated JVM, Android and KMP consumers that resolve only from this
staging repository plus approved dependency repositories. Do not let existing
project substitutions or an operator's Maven Local cache conceal missing
variants. The dated passes above cover the named local staged selection;
repeat them after the final candidate or staged artifacts change.

The [alpha assessment](alpha-readiness.md), [changelog](../../CHANGELOG.md),
[security policy](../../SECURITY.md) and live
[device checklist](../../validation/device/checklist.json) retain the remaining
release limits. Complete dependency/legal/notice review and SBOM scope remain open,
as do publisher setup, disclosure setup and public-source decisions. The alpha
identity is selected; public delivery and a release tag are still unconfigured.
The 7 December local preparation authorized no remote change; the later private
repository creation, reviewed-history push and hosted CI have their own explicit
authorization above. The later empty public ownership repository and portal
submission had separate approval as recorded above. The library remains private;
tags, remote Maven publication and release uploads remain separate decisions.
