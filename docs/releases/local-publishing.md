# Local Maven staging

The build can stage library artifacts into the checkout's
`build/maven-staging` directory. This is a file-based Maven repository for
inspection and isolated consumer tests. It does not upload anything, use signing
keys, configure a remote publication repository or establish ownership of a
namespace. Dependency/toolchain resolution can still require network access when
the corresponding artifacts are not already cached.

The group `dev.ondevice.ai` and version `0.1.0-SNAPSHOT` remain provisional.
No coordinates are advertised as publicly resolvable. `0.1.0-alpha1` is a proposal
in the changelog, without a version change or tag.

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
No source has been uploaded.

## Owner-approved metadata

Every generated POM receives a module name, description and Apache-2.0 project
license. Project, SCM and developer identity fields are omitted until supplied.
Supply approved values through Gradle properties; no repository host, maintainer
identity or namespace ownership is invented by the convention.

The connected personal GitHub identity was verified as `sirKings`. The proposed
repository name is `sirKings/ondevice-ai`; this document does not claim it was
created or configured. `io.github.sirkings` is a proposed Maven group, subject to
explicit namespace approval and registry ownership verification. Neither proposal
changes the current group or populates POM defaults. Account-lookup contact
information is not publication metadata.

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

The current provisional snapshot intentionally fails that gate until ownership,
metadata and a release version are approved. Local staging remains available
while the gate is incomplete, allowing review of concrete outputs first.
The task checks structure and explicit approval flags; it does not verify domain
ownership, contact delivery, hosted settings or dependency license compatibility.

No remote publication task is enabled by this convention. Its repository
publication tasks reject destinations other than the configured file staging
repository. A future remote publication change must explicitly require the
metadata gate, authenticated/signing setup and candidate checks after review.

## Separate public-release requirements

Local staging is not release approval. Before publication, confirm repository
identity/namespace, configure and test private vulnerability reporting, settle
documentation artifacts/distribution requirements for the selected registry,
complete dependency/license/SBOM and credential scans, and run fresh applicable
tests, migrations, ABI, coverage and consumer checks against the frozen candidate.

Use fresh isolated JVM, Android and KMP consumers that resolve only from this
staging repository plus approved dependency repositories. Do not let existing
project substitutions or an operator's Maven Local cache conceal missing
variants. The dated passes above cover the named local staged selection;
repeat them after the final candidate or staged artifacts change.

The [alpha assessment](alpha-readiness.md), [changelog](../../CHANGELOG.md),
[security policy](../../SECURITY.md) and live
[device checklist](../../validation/device/checklist.json) retain the remaining
release limits. Dependency legal/vulnerability review and the SBOM remain open,
as do the chosen version, namespace, disclosure setup and source-publication
decisions. No GitHub push, repository creation, tag or remote publication is
authorized by the local preparation work. Those actions require their own
explicitly authorized stage.
