# Public package delivery

The selected first alpha is `io.github.sirkings.ondeviceai:*:0.1.0-alpha1`,
maintained as `sirKings` without a personal POM email. The release is available
from Maven Central and the root SwiftPM feed in `sirKings/ondevice-ai`. The source
became public on 10 December 2026. The
[source-launch record](../../validation/releases/results/2026-12-10/public-source-launch.json)
is separate from the 11 December package publication. The immutable tag
`0.1.0-alpha1` points to `b61a3a27fd22a889ca1f7d9c0eab4b9da6af780a`.
The public SwiftPM package passed six consumer tests with the resolved commit
checked before and after execution. All 88 public Maven POMs and selected runtime
payloads, metadata and detached signatures match the signed candidate. The
[publication receipt](../../validation/releases/results/2026-12-11/public-package-release.json)
binds the final producer, protected signer, uploaded archive and public consumers.
Earlier preparation records below retain their dated local-only scope.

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
repository was still private during that 8 December check. The empty verification repository is retained;
no source or release artifact was uploaded to it.

This permits an explicit local candidate to declare
`release.namespaceConfirmed=true`; defaults remain unset. It does not establish
that Central has accepted a package. That namespace-verification operation
created no publisher token or signing key, and accepted no terms. Never put portal tokens,
private keys or passphrases in this repository or a chat reply.

The metadata gate checks syntax and approval declarations; it cannot verify
account ownership. The later source-launch and release requests separately
authorized publication and the release tag.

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

## Historical notice delivery and unsigned review — 8 December

The earlier local notice stage, `build/maven-staging-alpha-notices-02`, passed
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
Actions run or account change; the library was private then and its namespace
was verified. Earlier receipts and counts retain their original scope.
The [10 December frontend stage](../../validation/releases/results/2026-12-10/documentation-frontend-stage.json)
records the later notice correction and byte delivery; the 100-resource counts
above do not describe the updated 103-resource documentation bundle.

## Swift root-manifest candidate

The fresh [Apple distribution candidate](apple-distribution.md),
`standalone-release-01`, passed six local Swift consumer tests with zero failures
on 10 December. It contains 167 file records and 152 resource records, including
the verified Kotlin/runtime attribution bundle and native source-access
information. This consumer uses packaged SDK archives with no source-checkout
fallback; it does not establish public download availability or final app signing.

The generated root `Package.swift` now uses `apple/Sources`, including the
notice resources, and binds its three versioned ZIP targets to the candidate's
exact checksums. The refreshed first-party ZIP is 6,996,482 bytes with SHA-256
`5eba9da85409fa148a1d6153bb7be21dbe2acab408de3783521b0ec7d6b8e2b4`;
the unchanged vendor ZIPs retain their official pins.
[Apple documents this binary-package format](https://developer.apple.com/documentation/xcode/distributing-binary-frameworks-as-swift-packages).

The `monorepo-release-01` overlay has 164 bound files and three remote asset
references. It has been applied: 152 files were added and 12 existing files
were already byte-identical. The tool's delivery plan records its initial
unapplied state; applying the overlay does not upload the three binary assets.
Native Swift apps use this standalone feed. Existing KMP apps continue to own
their single Kotlin framework and use the separate app-owned companion described
in the [distribution guide](apple-distribution.md#app-owned-kmp-core).

For another preparation, inspect an overlay in a new ignored directory. It includes
source/notice resources, a remote manifest and a delivery plan; it does not copy
the three SDK binaries into Git, apply files to the checkout, tag a commit or
upload an asset. Upstream notice/source-evidence archives remain notice
resources; they are distinct from the SDK XCFramework ZIPs.

```sh
python3 apple/scripts/prepare_swift_feed.py \
  --candidate build/apple-distribution/standalone-release-01 \
  --release-base-url https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1 \
  --layout monorepo --output build/swift-feed/monorepo-review-1

swift package --package-path build/swift-feed/monorepo-review-1 dump-package
```

The selected release-asset prefix is
`https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1`.
Its three assets are public and their GitHub-reported sizes and SHA-256 digests
match the tested candidate. The
[hosted SwiftPM consumer](../../validation/consumers/apple-swift/README.md#hosted-swiftpm-acceptance)
resolved the public repository at the exact version and commit and passed all
six simulator tests without an SDK checkout or local binary fallback. These
checks do not establish real-model inference or downstream app signing.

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
binary, POM and documentation bytes after the remaining changes. The approved
public source/history transition and private-reporting setting checks are now
recorded in the [source-launch receipt](../../validation/releases/results/2026-12-10/public-source-launch.json);
notification delivery remains unverified. The current Swift candidate retains
the original Kotlin/runtime attribution and reviewed native source-access
information, while final app notice presentation/signing and broader platform
qualification remain separate checks. The final
[producer](https://github.com/sirKings/ondevice-ai/actions/runs/48664251154/attempts/2)
passed on the frozen tag source. The
[protected signer](https://github.com/sirKings/ondevice-ai/actions/runs/48719555936)
created all 581 detached signatures, also verified locally before the signed
archive was submitted to Central. Central validated all 140 reported components.
Publication identity and actual consumer results belong to the 11 December
receipt, rather than retroactively changing the earlier local receipts.

The later frontend review records mapped source correspondence and the three
missing notice corrections. It does not claim universal optimized-module
survival or complete native/Maven legal compliance. The earlier
[asset inventory](../../validation/releases/results/2026-12-08/documentation-assets.json)
retains its historical exact resource hashes and review gaps; the new
notice-delivery receipt records the later retained-text delivery. Enable remote publishing
only for a reviewed candidate with the declared gates satisfied; do not infer
approval from a successful local build or checksum.

## Central usage for later releases

The account displayed monthly thresholds of 80 MB, 1,000 files and seven release
events before publication. This release's upload contains 3,486 files including
checksums and signatures. Sonatype's
[current limits guidance](https://central.sonatype.org/publish/maven-central-publishing-limits/)
describes a 30-day grace period after a first threshold exceedance and a route
for community projects to request higher limits. Review actual usage and that
route before another full multiplatform release. No paid plan was selected,
support message sent or spending cap changed during this release.
