# First-alpha publication identity and distribution

The maintainer selected the values below on 8 December 2026. Local alpha staging
and both Apple consumer paths have passed the scoped checks below. Registry
access and public delivery remain unverified. The default build coordinates stay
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

The GitHub account and private repository are verified. Maven Central namespace
access is **NOT_VERIFIED**. Sonatype supports GitHub-based `io.github.<username>`
namespaces; access must be established in the actual publisher account before
claiming ownership. A GitHub login can provision that namespace in some cases,
but this repository's existence does not prove Central access. See
[Sonatype's namespace registration rules](https://central.sonatype.org/register/namespace/).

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
integration remains available. A public SwiftPM feed/root manifest and hosted
binary delivery are not configured.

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

## Checks before public delivery

1. Preserve the selected public group, version and display identity above. Their
   approval is separate from namespace access, signing identity and public
   exposure of historical author/committer metadata.
2. Verify publisher access to the selected namespace and its project subgroup.
   Keep `release.namespaceConfirmed` false until that evidence exists.
3. Supply the selected `release.*` POM values explicitly for the eventual
   candidate. The local alpha stage supplied group/version/staging-directory
   overrides only; its optional project, SCM and developer fields remain omitted.
   A separate negative metadata check supplied the selected fields and
   `release.metadataApproved=true`, but intentionally retained
   `release.namespaceConfirmed=false`; it rejected only the missing namespace
   approval. These flags cannot verify registry access or disclosure delivery.
4. Preserve and refresh the two local consumer proofs when artifacts change.
   Configure approved public SwiftPM hosting and verify final app embedding,
   signing and complete notices before advertising a public installation URL.
5. The maintainer selected GitHub private vulnerability reporting for public
   launch. Enable it after a separately authorized public-visibility change;
   it is unavailable for this private repository today. Verify the route and
   notification delivery before a public release, without publishing test reports
   or reusing account-lookup contact details.

## Package publication remains a separate stage

The current convention stages to a local file repository only. Its metadata gate
does not establish Maven Central readiness. Documentation artifacts, signatures,
the complete selected publication set and the applicable notices must still be
verified against [Central's requirements](https://central.sonatype.org/publish/requirements/).
Do not substitute an empty documentation archive for usable API documentation.

The explicit alpha staging audit passed for **19 libraries / 88 publications /
493 payloads**, with **1,972 checksum sidecars** and **2,465 manifest-bound
files**, reporting zero findings. These selected alpha bytes have their own
receipt; the earlier snapshot evidence remains historical.

The final candidate needs fresh applicable tests, source/history scanning,
notice review, artifact inspection and isolated consumers. A successful snapshot
run does not attest different group/version metadata or different artifacts.
See [local publishing](local-publishing.md) and
[alpha readiness](alpha-readiness.md) for the existing evidence and open gates.
