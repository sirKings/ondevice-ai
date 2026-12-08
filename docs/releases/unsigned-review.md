# Local unsigned publication review

The release preparer creates a deterministic local review ZIP for the selected
Maven coordinates. It makes no network calls, reads no signing key or publisher
credential, and implements no signing or upload action. A successful check keeps
`uploadReady`, signature verification, publication and clearance flags false.

Start with a new documented staging directory prepared by the
[public-delivery workflow](public-delivery.md). The optional documentation build
now verifies exact notice delivery before a documentation artifact can be
published to the local stage. It requires Python 3.12 in addition to the documented
Gradle/JDK toolchain. Ordinary builds do not load that documentation path.

The maintained notice bundle retains original texts under
[documentation/licenses](../../validation/notices/documentation/licenses).
Its [manifest](../../validation/notices/documentation/manifest.json) pins 52
static resources, distinguishes generated search/source-set metadata, and links
the retained notices to their exact inputs. The readable page
`third-party-notices.html` is included at the documentation archive root; the
complete bundle also appears under `META-INF/documentation-notices/`.

Verify a documentation archive directly without rendering or executing it:

```sh
python3 validation/notices/dokka.py \
  --archive core/build/libs/core-0.1.0-alpha1-javadoc.jar --module core
```

Prepare a local review from a freshly audited stage, using a new output path:

```sh
python3 validation/releases/prepare_bundle.py prepare \
  --repository build/maven-staging-alpha-notices-02 \
  --group io.github.sirkings.ondeviceai --version 0.1.0-alpha1 \
  --output build/central-review-next

python3 validation/releases/prepare_bundle.py check \
  --directory build/central-review-next
```

Output contains `unsigned-review.zip`, `plan.json` and `audit.json`. ZIP entries
start at `io/github/sirkings/ondeviceai/`, following the
[Maven repository layout required by Central](https://central.sonatype.org/publish/publish-portal-upload/).
The source stage is unchanged. Unselected versions, repository-level metadata,
other coordinates, private keys and local configuration are excluded.

Preparation requires a successful bounded documentation/artifact audit and
complete public POM fields. It freezes selected bytes, verifies checksum sidecars
and rechecks metadata, files and inventories before completing the output. Check
mode verifies the local plan/ZIP and re-audits a bounded temporary staging copy.
It rejects changed digests, unsafe paths, duplicates, symlinks, malformed JSON
and signing/readiness claims. This is an unsigned consistency check, not a
cryptographic signature check or proof of namespace/legal ownership.

The [8 December evidence](../../validation/releases/results/2026-12-08/documentation-notice-delivery.json)
records 649 offline Python tests across 12 suites, successful documented staging,
notice-byte checks on all 88 publications and prepare/check passes. The actual
review ZIP has 2,905 entries: 581 payloads and 2,324 checksum sidecars. Its plan
lists **581 missing detached signatures** and zero present signatures. Central
requires detached signatures for the payloads; the
[signature requirements](https://central.sonatype.org/publish/requirements/)
remain a later stage.

The next [local signing workflow](signing.md) freezes this review into a separate
workspace and supports public-certificate and single-payload verification. The
preliminary workspace has no fingerprint pin or signatures. The unsigned review
itself remains unchanged; no key or signature belongs in this directory.

The 93 retained licence/notice files cover the recorded project, package and
conservative dependency candidates. Font package and project-attribution variants
remain together, unchanged. These files and their delivery do not establish a
complete surviving-module graph for compiled `main.js`/`main.css`, trademark
permission or legal sufficiency. Earlier native/Maven source and notice gates,
hosted SwiftPM installation, final signed-app checks and final candidate approval
remain separate. Keep private keys and passphrases local; these commands neither
create nor request them.
