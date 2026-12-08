# Preparing public package delivery

The selected first alpha is `io.github.sirkings.ondeviceai:*:0.1.0-alpha1`,
maintained as `sirKings` without a personal POM email. Native Swift installation
will use the existing `sirKings/ondevice-ai` repository. The repository remains
private; these preparation steps do not create a public package or release.

## Maven namespace and publisher access

The parent namespace is `io.github.sirkings`; the library uses its `ondeviceai`
subgroup. Sonatype documents automatic verification of personal GitHub
namespaces when signing up through the matching GitHub account. That rule is
not evidence that this maintainer's publisher account has access. Verify the
actual account and namespace in the
[Central Portal](https://central.sonatype.com/publishing/namespaces), following
[Sonatype's namespace guidance](https://central.sonatype.org/register/namespace/).

On 8 December 2026 the maintainer signed in, then authorized a temporary empty
public GitHub repository for the portal's ownership challenge. The namespace
request was registered, ownership verification submitted, and the signed-in
portal subsequently showed **`io.github.sirkings` — Verified**. The library
repository remains private. The empty verification repository is retained;
no source or release artifact was uploaded to it.

This permits the explicit local candidate to declare
`release.namespaceConfirmed=true`; defaults remain unset. It does not establish
that Central has accepted any package. No publisher token or signing key was
created, and no terms were accepted by the agent. Never put portal tokens,
private keys or passphrases in this repository or a chat reply.

The existing metadata gate checks syntax and approval declarations; it cannot
verify account ownership. Selecting public metadata does not authorize a
publication, release tag, public repository or exposure of historical authorship.

## Maven documentation candidate

[Central's requirements](https://central.sonatype.org/publish/requirements/)
include source/documentation archives, POM metadata, checksums and signatures.
The documentation build uses
[Dokka HTML](https://kotlinlang.org/docs/dokka-gradle.html#build-javadoc-jar)
inside the `javadoc` classifier. Dokka's Java-style Javadoc output does not
support KMP builds; Kotlin HTML retains the Kotlin API surface. This is generated
API reference, not an assertion that every declaration has complete KDoc.

Documentation generation is opt-in with `-Prelease.documentation=true`. It does
not add a documentation job to normal GitHub Actions or load Dokka in ordinary
builds. Build-tool dependencies need a first registry download; subsequent
generation uses cached dependencies and Dokka's offline mode.
The exact-notice verifier adds a Python 3.12 requirement only to this opt-in
documentation maintainer build; normal no-Dokka behavior is unchanged.

Stage into a new directory so the earlier audited candidates remain intact:

```sh
./gradlew --offline -Prelease.documentation=true \
  -Prelease.group=io.github.sirkings.ondeviceai \
  -Prelease.version=0.1.0-alpha1 \
  -Prelease.stagingDirectory=build/maven-staging-alpha-docs-review-1 \
  -Prelease.projectUrl=https://github.com/sirKings/ondevice-ai \
  -Prelease.scmUrl=https://github.com/sirKings/ondevice-ai \
  -Prelease.scmConnection=scm:git:https://github.com/sirKings/ondevice-ai.git \
  -Prelease.developerId=sirKings -Prelease.developerName=sirKings \
  -Prelease.developerUrl=https://github.com/sirKings \
  -Prelease.metadataApproved=true -Prelease.namespaceConfirmed=true \
  stageLibraries

python3 validation/consumers/audit_staging.py \
  --repository build/maven-staging-alpha-docs-review-1 \
  --group io.github.sirkings.ondeviceai --version 0.1.0-alpha1 \
  --require-documentation
```

These commands do not sign or upload. A documentation shape check must fail
when a required archive is missing or contains only a landing page. Inspect the
generated API reference before release; archive checks do not establish API
coverage, correctness, legal clearance or Central acceptance.

## Verified notice delivery and unsigned review

The final local notice stage, `build/maven-staging-alpha-notices-02`, passed
`stageLibraries`, `validateReleaseMetadata` and ktlint. The
[receipt](../../validation/releases/results/2026-12-08/documentation-notice-delivery.json)
records actual-byte verification of all **88 staged javadoc aliases**. Each
contains **100 notice resource files**, including **93 unchanged original
license/notice texts** and **88 component or candidate records**, under
`META-INF/documentation-notices`. The same self-contained
`third-party-notices.html` is present at the documentation root. **52 static
assets** are pinned; two generated metadata files are validated separately.
License-path Git attributes preserve upstream whitespace and bytes. JS package,
Dokka root/Prism and font package/project variants are retained together.

The [unsigned review workflow](unsigned-review.md) prepared and checked
`build/central-unsigned-review-02` locally with corrected code:
**581 payloads**, **2,324 checksum
sidecars** and **2,905 ZIP entries**, with a **76,932,357-byte ZIP**. The tool
records **581 missing signatures and zero present**. All readiness, signing,
upload and legal flags remain false. No credentials or keys were created and
no signing or upload occurred.

The corrected ZIP, plan and audit match prototype `review-01` byte for byte.
ZIP SHA-256 is
`193dc1ef6eab57c8e8375cb461e6f0dfe3365a487da665ff203314b80d5049ab`.
The corrected source passed **649 Python tests across twelve suites**, including
16 notice and 22 unsigned-bundle tests, with all three checker findings closed.
The initial 645-test run and prototype receipt remain historical.
No new model/cloud inference, device, simulator or ABI
test ran, and the SDK public API is unchanged. This stage made no GitHub push,
Actions run or account change; the library remains private and its namespace
remains verified. Earlier receipts and counts retain their original scope.

## Swift root-manifest candidate

The [local Apple distribution](apple-distribution.md) already has consumer proof.
Public SwiftPM delivery needs a root `Package.swift` whose source targets use
`apple/Sources`, including the generated notice resources. Its three binary
targets must identify versioned ZIP assets with the exact tested checksums.
[Apple documents this binary-package format](https://developer.apple.com/documentation/xcode/distributing-binary-frameworks-as-swift-packages).

Prepare and inspect an overlay in a new ignored build directory. It includes
source/notice resources, a remote manifest and a delivery plan; it does not copy
the three SDK binaries into Git, apply files to the checkout, tag a commit or
upload an asset. Upstream notice/source-evidence archives remain notice
resources; they are distinct from the SDK XCFramework ZIPs.

```sh
python3 apple/scripts/prepare_swift_feed.py \
  --candidate build/apple-distribution/standalone-02 \
  --release-base-url https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1 \
  --layout monorepo --output build/swift-feed/monorepo-review-1

swift package --package-path build/swift-feed/monorepo-review-1 dump-package
```

The proposed release-asset prefix is
`https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1`.
It is a plan, not a verified download location. Parsing the manifest locally
does not establish that assets are public, reachable or installable from a
remote SwiftPM URL. Keep the existing source-checkout package separate until
the public candidate is frozen and the actual hosted consumer passes.

## Final delivery gates

The earlier [8 December receipt](../../validation/releases/results/2026-12-08/public-delivery.json)
records successful staging to `build/maven-staging-alpha-docs-04`, public metadata
validation and full ktlint. The bounded audit passed **19 libraries / 88
publications / 581 payloads**, **2,324 checksum sidecars** and **2,905
manifest-bound files**. All 88 required documentation archives passed their
module/declaration identity checks; all POMs matched the selected public fields
without a personal email. The **611 Python checks** and local Swift manifest
parse are separate evidence from runtime inference or hosted installation.

All 19 default-coordinate ABI checks passed. The selected-alpha comparison also
matched all 52 API files after exactly 17 module-specific Kotlin/Native
unique-library-name header substitutions for the new group. Every declaration,
target and remaining byte matched; tracked ABI references were not edited.

Preserve the local candidate receipts and verify the exact final source,
binary, POM and documentation bytes after the remaining changes. Complete
notice/corresponding-source review, final signed-app checks, publisher credentials
and upload configuration, public authorship review and verified private
vulnerability reporting remain open. Selected JS package/root/Prism and font
package/project notices are now delivered and byte-verified, as recorded above.
The full surviving-module graph of compiled `main.js`/`main.css` and overall
native/Maven source and legal review remain open. The earlier
[asset inventory](../../validation/releases/results/2026-12-08/documentation-assets.json)
retains its historical exact resource hashes and review gaps; the new
notice-delivery receipt records the later retained-text delivery. Enable remote publishing
only for a reviewed candidate with those gates
satisfied; do not infer approval from a successful local build or checksum.
