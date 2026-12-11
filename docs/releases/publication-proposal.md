# First-alpha publication identity and distribution

The maintainer selected the values below on 8 December 2026. The first alpha was
published on 11 December through Maven Central and the existing repository's
root SwiftPM feed. See the [release notes](alpha-release-notes.md) for installation
and the [publication receipt](../../validation/releases/results/2026-12-11/public-package-release.json)
for the frozen source, signing, public assets and actual consumer results.
The dated preparation evidence below retains its original scope. Default local
development coordinates stay
`dev.ondevice.ai:…:0.1.0-SNAPSHOT`; explicit alpha overrides do not register a
namespace, enable remote publishing, make the repository public or create a tag.

## Selected public metadata

- Publication group: `io.github.sirkings.ondeviceai`.
- First experimental version: `0.1.0-alpha1`.
- Public developer ID and display name: `sirKings`.
- Developer profile: <https://github.com/sirKings>.
- Project and SCM browsing URL: <https://github.com/sirKings/ondevice-ai>.
- Read-only SCM connection: `scm:git:https://github.com/sirKings/ondevice-ai.git`.
- Project license: the existing Apache-2.0 declaration.
- Developer email: omitted. Account-lookup email is not
  approved public POM metadata or a security-reporting contact.

The project-specific subgroup keeps generic artifact names such as `core` and
`runtime` separate from other projects under the same personal namespace.
Module names and Kotlin package names are not changed by this proposal.

The signed-in Central Portal showed **`io.github.sirkings` — Verified** after
the maintainer approved creation of the empty public
[ownership-challenge repository](https://github.com/sirKings/tr6aljflvu) and
submission of its verification. The library uses the `ondeviceai` subgroup.
At that 8 December check, the GitHub API confirmed the library was private; no source
or artifact was placed in the empty verification repository. The
[delivery guide](public-delivery.md) and
[receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
record this external account/repository change separately from local builds.
The later source launch and signed publication are recorded separately in the
delivery guide.

## Swift and KMP consumers

The selected requirement is support for both native Swift applications and KMP
applications. The recommended release formats are Maven modules for Kotlin
consumers and a versioned Swift Package with a prebuilt Kotlin XCFramework and
Swift companion sources for native Swift consumers. A Swift package can declare
remote binary targets by URL and checksum; see
[Apple's binary-package distribution guide](https://developer.apple.com/documentation/xcode/distributing-binary-frameworks-as-swift-packages).

The [local distribution workflow](apple-distribution.md) now produces a
self-contained standalone Swift package with a Release `OnDeviceAI` XCFramework,
the exact pinned ONNX/LiteRT archives, Swift companion sources and notice
resources. A native Swift consumer can add the prepared local directory in Xcode
without Gradle or an SDK source-checkout fallback. The existing source-checkout
integration remains available. The maintainer selected the existing repository's
root as the native Swift feed. The applied overlay has six
`apple/Sources` targets, three remote binary/checksum references and zero package
dependencies. The `0.1.0-alpha1` tag and all three checksum-matched assets are
public; the exact-tag consumer passed six simulator tests without a local SDK
fallback. The earlier local directory remains a maintainer validation path.

KMP iOS applications need one owner for the Kotlin core and exported callback
types. The current Swift companion imports `OnDeviceAI`; it must be compiled
against the application's compatible umbrella framework rather than linking a
second prebuilt copy of the same core. Kotlin documents the limitations of
[using multiple Kotlin/Native frameworks](https://kotlinlang.org/docs/multiplatform/multiplatform-build-native-binaries.html).
The app-owned KMP companion now compiles against that one umbrella, with no
second SDK aggregate. The [local receipt](../../validation/releases/results/2026-12-08/apple-distribution.json)
records six standalone Swift simulator tests and one KMP host ownership test,
all passing, plus three unsigned generic ARM64 compile/link builds: Swift device,
KMP device and KMP simulator. These checks used Xcode 27.2 / iOS 27.2 and no
trained model, cloud inference or physical device.

The aggregate exports eleven SDK modules, including sessions and structured
output. The Swift test covers native JSON constraints, structured options,
session mutation and retrieval chunking alongside scripted normalized streaming,
cancellation and unavailable-provider handling. Exported Kotlin types do not
automatically supply convenient Swift Codable/async façades. Supported slices,
minimum OS, compatibility, notices and final signed-app embedding retain their
own limits in the distribution guide.

## Retained checks and ongoing responsibilities

1. Preserve the selected public group, version and display identity above. Their
   approval is separate from namespace access, signing identity and public
   exposure of historical author/committer metadata.
2. Retain the verified namespace evidence. An explicit candidate can now set
   `release.namespaceConfirmed=true`; defaults remain unset. Configure approved
   publisher credentials, transport and signatures separately.
3. Retain the selected `release.*` POM values and refresh their checks when the
   candidate changes. The earlier alpha stage supplied group/version/staging-directory
   overrides only; its optional project, SCM and developer fields were omitted.
   The documented alpha now verifies the selected fields in all 88 POMs, with
   personal email absent.
   An earlier negative metadata check supplied the selected fields and
   `release.metadataApproved=true`, but intentionally retained
   `release.namespaceConfirmed=false`; it rejected only the missing namespace
   approval before the portal verification. Preserve that historical result;
   these flags cannot verify registry access or disclosure delivery.
4. Preserve and refresh the two local consumer proofs when artifacts change.
   Preserve the immutable tag and checksum-bound hosted assets. Verify remote
   consumers for each new release; downstream app embedding, signing and notice
   presentation retain their own acceptance scope.
5. The maintainer selected GitHub private vulnerability reporting for public
   launch. It was enabled after the authorized public-visibility change on
   10 December. Setting readback and the signed-out reporting route were checked;
   authenticated external submission and notification delivery remain untested.
   The maintainer chose to leave notification preferences unchanged.

## Historical local staging evidence

The current convention stages to a local file repository only. Its metadata gate
does not establish Maven Central readiness. Documentation artifacts, signatures,
the complete selected publication set and the applicable notices must still be
verified against [Central's requirements](https://central.sonatype.org/publish/requirements/).
Do not substitute an empty documentation archive for usable API documentation.
The opt-in Dokka 2.3.0 stage in `build/maven-staging-alpha-docs-04` now passes:
all 88 required documentation archives have verified module identity, and all
88 POMs match the selected project/SCM/developer fields without a personal email.
`stageLibraries`, `validateReleaseMetadata` and full ktlint passed. The
[delivery receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
binds the separate documented selection. Documentation shape/API checks do not
clear attribution for generated assets; the core archive contains seven
JavaScript files and ten fonts whose review remains open.

The explicit alpha staging audit passed for **19 libraries / 88 publications /
493 payloads**, with **1,972 checksum sidecars** and **2,465 manifest-bound
files**, reporting zero findings. These selected alpha bytes have their own
receipt; the earlier snapshot evidence remains historical.

The final publication has separate producer, signer and public consumer evidence.
A successful snapshot run does not attest different group/version metadata or
different artifacts. Source scanning and notice checks retain their stated
scope rather than establishing complete legal or security clearance.
See [local publishing](local-publishing.md) and
[alpha readiness](alpha-readiness.md) for the existing evidence and open gates.
