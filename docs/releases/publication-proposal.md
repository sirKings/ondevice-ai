# First-alpha publication identity and distribution

The maintainer selected the values below on 8 December 2026. Registry access and
release artifacts remain unverified. This record does not change
the build's `dev.ondevice.ai:…:0.1.0-SNAPSHOT` coordinates, register a namespace,
enable remote publishing, make the repository public or create a release tag.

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

The current package uses a locally generated `OnDeviceAI` framework and a locally
prepared ONNX framework. It is a source-checkout integration, not that standalone
release package. Native Swift users currently need the preparation scripts.
The source-based integration remains available while the release format is prepared.

KMP iOS applications need one owner for the Kotlin core and exported callback
types. The current Swift companion imports `OnDeviceAI`; it must be compiled
against the application's compatible umbrella framework rather than linking a
second prebuilt copy of the same core. Kotlin documents the limitations of
[using multiple Kotlin/Native frameworks](https://kotlinlang.org/docs/multiplatform/multiplatform-build-native-binaries.html).
The standalone Swift product and the app-owned KMP integration need separate
consumer proofs before claiming that both installation paths are release-ready.

Those proofs must cover a Swift-only app that installs without Gradle, and a KMP
app whose iOS host uses the Swift native adapters with one runtime/initialization
owner. Test public structured-output, session and retrieval entry points as well
as inference; the existing nine-module aggregate is not evidence that all Kotlin
modules have a convenient Swift surface. Keep supported targets, minimum OS,
binary size, API compatibility, notice propagation and model downloads explicit.

## Checks before applying these values

1. Preserve the selected public group, version and display identity above. Their
   approval is separate from namespace access, signing identity and public
   exposure of historical author/committer metadata.
2. Verify publisher access to the selected namespace and its project subgroup.
   Keep `release.namespaceConfirmed` false until that evidence exists.
3. Populate the existing `release.*` POM properties with approved values. Keep
   `release.metadataApproved` false until the maintainer approves those values.
   These approval flags are declarations; the Gradle gate cannot verify account
   ownership or delivery of a security report.
4. Prepare and verify the two consumer paths described above. A standalone
   Swift distribution needs versioned packaging, checksums, notices and consumer
   tests in addition to the existing source-checkout examples.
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

The final candidate needs fresh applicable tests, source/history scanning,
notice review, artifact inspection and isolated consumers. A successful snapshot
run does not attest different group/version metadata or different artifacts.
See [local publishing](local-publishing.md) and
[alpha readiness](alpha-readiness.md) for the existing evidence and open gates.
