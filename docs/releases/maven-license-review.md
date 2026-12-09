# Resolved Maven license evidence — 8 December 2026

This review classifies declarations in the initial resolved SDK dependency input
with byte SHA-256 `8f3097d8628e3d64a339887b1db8358a70106dc3600d6d399be7679621273ea7`.
It does not approve redistribution, conclude license compatibility or complete
legal review. That initial snapshot records **301 direct POM license declarations
and nine absent direct declarations across 310 distinct Maven coordinates** in
123 production configuration contexts for 19 libraries. All 310 selected POMs
were available and hash-bound; an absent direct `<licenses>` element is a
different condition from a missing POM.

The initial coordinates, counts and hashes below are historical input evidence.
The [patched snapshot addendum](#patched-305-coordinate-snapshot-current-declaration-evidence)
records the later 305-coordinate set and rechecks the replacement Guava parent's
exact bytes. Future constraint/version changes still require regeneration and
review; do not transfer a nearby version's ancestor evidence without checking it.

The nine absent direct declarations have explicit, inspectable ancestor evidence:
six Guava coordinates lead to Apache-2.0 license declarations, and three SLF4J
coordinates lead through their parent to an MIT declaration in the matching BOM.
These are recorded below as **ancestor declarations found**, without changing
the direct-only SBOM's nine `NO_DIRECT_LICENSE_DECLARATION` statuses. Maven's
[POM inheritance reference](https://maven.apache.org/pom.html#Inheritance)
describes the parent model; this review inspects the chain rather than executing
Maven, build profiles or an effective-POM generator.

## Bound inputs and replay scope

The reviewed generated inputs remain under ignored `build/` directories:

- Raw inventory JSON: `build/release-dependencies/inventory.json`; byte SHA-256
  `8f3097d8628e3d64a339887b1db8358a70106dc3600d6d399be7679621273ea7`.
- Direct-license summary: `validation/dependencies/build/sbom-resolved-01/summary.json`; byte SHA-256
  `86e9bcefeb98dc1302d25342086af17984770ab7ed8c12b4d5686040f307d60f`.
- CycloneDX JSON: `validation/dependencies/build/sbom-resolved-01/bom.cdx.json`; byte SHA-256
  `495d2d3a4e60ca1973736f3391968e3cba86a6183255760f43ea5875d3b05c73`.
- Coordinate list: `validation/dependencies/build/sbom-resolved-01/maven-components.json`; byte SHA-256
  `4b6e428b2d9fd851cc26293fa71d99544becab30b6d96f01952921819156ec9a`.

The summary also records canonical inventory SHA-256
`a366f5c0d1bd67cea47ae7a82731db681acd984c729313f093d5a7bbb3dc2560` and canonical SBOM SHA-256
`2ec7d3f611062eb210908d29c646022bc10a97c8fac7fc8ddd0f05583472e91a`.
Byte hashes above cover the saved serialization; canonical hashes use the
converter's JSON normalization and are distinct checks.

Each selected child POM was rehashed against its inventory entry before reading
its license/parent fields. The eight ancestor POMs below were read from the local
Gradle metadata cache and hashed separately; they are additional metadata
evidence, not eight extra installed dependency coordinates. Public Maven Central
URLs identify their exact coordinate for replay. The browser could not retrieve
those POM endpoints during this review; their recorded bytes come from the
existing cache. Public upstream project and terms pages were checked separately.
No developer names, email addresses, private cache paths or raw POMs are copied
into this document.

## Six Guava coordinates: direct absence, ancestor declaration found

- `com.google.guava:failureaccess:1.0.1` → `com.google.guava:guava-parent:26.0-android`.
  Child POM SHA-256: `e96042ce78fecba0da2be964522947c87b40a291b5fd3cd672a434924103c4b9`.
- `com.google.guava:failureaccess:1.0.3` → `com.google.guava:guava-parent:33.4.0-android`.
  Child POM SHA-256: `c54beff37f6d42d43e14722d54a522c9ad51ef97fc5b79277e62a3ebf882f3bb`.
- `com.google.guava:guava:31.0.1-jre` → `com.google.guava:guava-parent:31.0.1-jre`.
  Child POM SHA-256: `2be566920c21c60c5ccaf2827867caff766646e2113b7fcc3ee9c24a40b2f396`.
- `com.google.guava:guava:33.5.0-android` → `com.google.guava:guava-parent:33.5.0-android`.
  Child POM SHA-256: `7d3d644b38bac031c615c3e8ba7e00dc2135bbadc11ea59a48dbcedc422a62a0`.
- `com.google.guava:listenablefuture:1.0` → `com.google.guava:guava-parent:26.0-android`.
  Child POM SHA-256: `53873caf26bc1ed8a567ea6c939ab2aaa3f47a5e32d5cade95ddf5080d23238a`.
- `com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava` → `com.google.guava:guava-parent:26.0-android`.
  Child POM SHA-256: `18d4b1db26153d4e55079ce1f76bb1fe05cdb862ef9954a88cbcc4ff38b8679b`.

Exact ancestor evidence:

- [com.google.guava:guava-parent:26.0-android](https://repo.maven.apache.org/maven2/com/google/guava/guava-parent/26.0-android/guava-parent-26.0-android.pom): `The Apache Software License, Version 2.0`; parent `org.sonatype.oss:oss-parent:9`.
  POM SHA-256: `f8698ab46ca996ce889c1afc8ca4f25eb8ac6b034dc898d4583742360016cc04`.
- [com.google.guava:guava-parent:31.0.1-jre](https://repo.maven.apache.org/maven2/com/google/guava/guava-parent/31.0.1-jre/guava-parent-31.0.1-jre.pom): `Apache License, Version 2.0`.
  POM SHA-256: `b3b6b6aa7099c11817acee85b322fd91f7ee32aea69fe083ee36c8735ec06788`.
- [com.google.guava:guava-parent:33.4.0-android](https://repo.maven.apache.org/maven2/com/google/guava/guava-parent/33.4.0-android/guava-parent-33.4.0-android.pom): `Apache License, Version 2.0`.
  POM SHA-256: `7220ede61026596fbc720ee4b93246fa2d14f328058532b59ef053de397c7d83`.
- [com.google.guava:guava-parent:33.5.0-android](https://repo.maven.apache.org/maven2/com/google/guava/guava-parent/33.5.0-android/guava-parent-33.5.0-android.pom): `Apache License, Version 2.0`.
  POM SHA-256: `bd77cc2dad91912f1a3bffa7bf7e576ecf57992f58f9afa132fd61ef250baadf`.

The `failureaccess:1.0.3` parent is specifically `33.4.0-android`, not the
`33.5.0-android` version of the separately selected Guava artifact. Preserve that
chain rather than selecting a nearby parent by name. The official
[Guava v33.5.0 parent source](https://github.com/google/guava/blob/v33.5.0/pom.xml)
independently contains an Apache license declaration; the exact cached
Android-parent POM hashes above are the version-specific metadata evidence.
Neither the empty listenablefuture compatibility artifact's name nor Guava's
project reputation substitutes for its POM ancestry and applicable notices.

## Three SLF4J coordinates: two-level ancestry to MIT

- `org.slf4j:slf4j-api:2.0.17` → `org.slf4j:slf4j-parent:2.0.17`.
  Child POM SHA-256: `150c40287f7cecdc21b9380caac98e928c4f33c023db6b348df1c5ac977026bf`.
- `org.slf4j:slf4j-api:2.0.20` → `org.slf4j:slf4j-parent:2.0.20`.
  Child POM SHA-256: `2e625c3f553cddd49f8554cea9926cbf70673b3d6833464f0c5a02f4d9130594`.
- `org.slf4j:slf4j-nop:2.0.17` → `org.slf4j:slf4j-parent:2.0.17`.
  Child POM SHA-256: `e5e548dce8c1c979138a7e96ca354510fa0ce103f0a6df53a1f5b25e9298b9b2`.

The immediate SLF4J parents also omit `<licenses>`. Their own parents, the
matching `slf4j-bom` versions, contain the declaration:

- [org.slf4j:slf4j-parent:2.0.17](https://repo.maven.apache.org/maven2/org/slf4j/slf4j-parent/2.0.17/slf4j-parent-2.0.17.pom): no direct license declaration; parent `org.slf4j:slf4j-bom:2.0.17`.
  POM SHA-256: `95cd71e852dfdb29126e58b7b939d57ec2b2e6024391852e0b545dee082bbf3b`.
- [org.slf4j:slf4j-parent:2.0.20](https://repo.maven.apache.org/maven2/org/slf4j/slf4j-parent/2.0.20/slf4j-parent-2.0.20.pom): no direct license declaration; parent `org.slf4j:slf4j-bom:2.0.20`.
  POM SHA-256: `d931cf99cfd3554d322809df03c43ef897082cd480d6ff91b44d8f067ca324c8`.
- [org.slf4j:slf4j-bom:2.0.17](https://repo.maven.apache.org/maven2/org/slf4j/slf4j-bom/2.0.17/slf4j-bom-2.0.17.pom): `MIT`.
  POM SHA-256: `f78d27b642b4b886eb839fc102b5cd9fe7f30f37599ffe68185be4e1609031e9`.
- [org.slf4j:slf4j-bom:2.0.20](https://repo.maven.apache.org/maven2/org/slf4j/slf4j-bom/2.0.20/slf4j-bom-2.0.20.pom): `MIT`.
  POM SHA-256: `351a3d34f0886942268efcf291708c48dfadce7f2643837efdb4a6954d4e6c62`.

The official [SLF4J license page](https://www.slf4j.org/license.html) identifies its
source and binaries as MIT-licensed. The tagged
[v2.0.20 license text](https://github.com/qos-ch/slf4j/blob/v_2.0.20/LICENSE.txt)
also supplies the upstream notice and permission text. Preserve the applicable
notice and license text for each redistributed artifact; this document does not
replace them or infer the licenses of logging implementations outside this graph.

## Google SDK and service terms remain distinct

The direct POM declarations include **15 coordinates under three named Google
terms categories**. These are actual declared names, not Apache license choices.
The SDK repository's Apache license does not relicense these dependencies or
accept their terms on a consumer's behalf. Counts are distinct coordinates in
this combined per-target inventory, not a claim that every version ships in one
application. The summary retains every coordinate's POM hash and graph membership.

**Android Software Development Kit License — nine initial coordinates.**
The declared URL is the
[Android SDK License Agreement](https://developer.android.com/studio/terms).
The affected coordinates are:

- `com.google.android.gms:play-services-base`: `18.5.0`, `18.9.0`.
- `com.google.android.gms:play-services-basement`: `18.4.0`, `18.8.0`, `18.9.0`.
- `com.google.android.gms:play-services-tasks`: `18.2.0`, `18.4.0`.
- `com.google.firebase:firebase-auth-interop:18.0.0`.
- `com.google.mlkit:genai-schema:1.0.0-alpha1`.

They occur in Android graphs for `adapter-gemini-firebase`, `adapter-litert`
and/or `adapter-mlkit`. The linked agreement distinguishes SDK restrictions from
components governed by their own open-source licenses. Review the actual
component, intended SDK/API use and distribution rights; the POM label alone
does not settle that boundary. Do not automatically classify every Google or
Firebase artifact under the same terms.

**Play Core Software Development Kit Terms of Service — three initial coordinates.**
`com.google.android.play:ai-delivery:0.1.1-alpha01`,
`com.google.android.play:asset-delivery:2.3.0` and
`com.google.android.play:core-common:2.0.4` occur in `adapter-litert` Android
graphs. Their declared [Play Core terms URL](https://developer.android.com/guide/playcore/license)
currently redirects to the overview page containing those terms. That section
incorporates Google API terms and limits redistribution of its defined code to
inclusion in an API client, with modification restrictions. Resolve how these
conditions apply to the intended distribution; an Apache notice alone cannot
answer that question.

**ML Kit Terms of Service — three initial coordinates.**
`com.google.mlkit:common:18.11.0`,
`com.google.mlkit:genai-common:1.0.0-beta4` and
`com.google.mlkit:genai-prompt:1.0.0-beta4` occur in `adapter-mlkit` Android
graphs. The [ML Kit terms](https://developers.google.com/ml-kit/terms) incorporate
Google API terms, impose use restrictions, describe metrics/disclosure obligations
and link additional GenAI conditions. The
[ML Kit GenAI additional terms](https://developers.google.com/ml-kit/genai-terms)
include age/client-audience eligibility, restrictions on Preview/Experimental
production use and further use/safety requirements. Those requirements remain
product and integration review items; adding an optional adapter does not grant
service access or make all client audiences eligible. The `genai-schema`
coordinate above has an Android SDK declaration instead; retain that difference.

## Patched 305-coordinate snapshot: current declaration evidence

The later outgoing-constraint snapshot supersedes the initial dependency set for
this scoped review. The saved current [summary](../../validation/releases/results/2026-12-08/dependencies/summary.json)
and [SBOM](../../validation/releases/results/2026-12-08/dependencies/bom.cdx.json)
cover **305 external Maven coordinates across 123 configuration contexts**, with
**2,164 component graph instances and 1,132 artifact instances**. All 305 selected
POMs are available. **298 contain direct declarations; seven omit them.** These
are per-coordinate declaration counts, not legal approvals or unique license
counts. The separately retained initial 310-coordinate findings above remain
historical; the original working inventory path has since been refreshed.

Current input bindings:

- Raw owner-resolved inventory: `build/release-dependencies/inventory.json`; byte SHA-256
  `2ade14f0e31bcf306d277825110e7307e962f560ee1e80d3587cbffb05b4f998`.
- Release summary: `validation/releases/results/2026-12-08/dependencies/summary.json`; byte SHA-256
  `ec5f0ee5d57613f6d6d236134fac0c04fc33fffb049e63bf8edd751612c2b750`.
- Release SBOM: `validation/releases/results/2026-12-08/dependencies/bom.cdx.json`; byte SHA-256
  `70b8623c043efbb68622092eb143fb17985b0c7b20d38a99ac1fd3e1ce86d96c`.
- Release coordinate list: `validation/releases/results/2026-12-08/dependencies/maven-components.json`; byte SHA-256
  `315210856571100821be0e2f837c86a66e43e87b8bf4c09020a9417495f8ac11`.

Canonical inventory SHA-256 is
`dde920d0b4249c5fc341aa6e748ee8bb65f5452d154566d6215475f196326541`; canonical SBOM SHA-256 is
`f61d7e66a84320d039ce3fa54988aaa7a484f820750783827bb9cae8231005da`.
These canonical values use the converter's normalized serialization. This
addendum independently checked the inventory canonical hash against the saved
summary and reverified each selected child POM against both inputs.

The seven current missing-direct rows and their exact ancestors are:

- `com.google.guava:failureaccess:1.0.3` → `com.google.guava:guava-parent:33.4.0-android`.
  Child POM SHA-256: `c54beff37f6d42d43e14722d54a522c9ad51ef97fc5b79277e62a3ebf882f3bb`.
  Terminal ancestor declaration: `Apache License, Version 2.0`.
- `com.google.guava:guava:33.7.2-android` → `com.google.guava:guava-parent:33.7.2-android`.
  Child POM SHA-256: `f7f6481d044bb0c3fd94f8be74a703c61dce54bc5d6c84bdcec9c1d9bfa27f1d`.
  Terminal ancestor declaration: `Apache License, Version 2.0`.
- `com.google.guava:listenablefuture:1.0` → `com.google.guava:guava-parent:26.0-android`.
  Child POM SHA-256: `53873caf26bc1ed8a567ea6c939ab2aaa3f47a5e32d5cade95ddf5080d23238a`.
  Terminal ancestor declaration: `The Apache Software License, Version 2.0`.
- `com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava` → `com.google.guava:guava-parent:26.0-android`.
  Child POM SHA-256: `18d4b1db26153d4e55079ce1f76bb1fe05cdb862ef9954a88cbcc4ff38b8679b`.
  Terminal ancestor declaration: `The Apache Software License, Version 2.0`.
- `org.slf4j:slf4j-api:2.0.17` → `org.slf4j:slf4j-parent:2.0.17` → `org.slf4j:slf4j-bom:2.0.17`.
  Child POM SHA-256: `150c40287f7cecdc21b9380caac98e928c4f33c023db6b348df1c5ac977026bf`.
  Terminal ancestor declaration: `MIT`.
- `org.slf4j:slf4j-api:2.0.20` → `org.slf4j:slf4j-parent:2.0.20` → `org.slf4j:slf4j-bom:2.0.20`.
  Child POM SHA-256: `2e625c3f553cddd49f8554cea9926cbf70673b3d6833464f0c5a02f4d9130594`.
  Terminal ancestor declaration: `MIT`.
- `org.slf4j:slf4j-nop:2.0.17` → `org.slf4j:slf4j-parent:2.0.17` → `org.slf4j:slf4j-bom:2.0.17`.
  Child POM SHA-256: `e5e548dce8c1c979138a7e96ca354510fa0ce103f0a6df53a1f5b25e9298b9b2`.
  Terminal ancestor declaration: `MIT`.

All seven now have **ancestor declaration evidence found**. The six unchanged
child POMs retain the same hashes and verified ancestor chains recorded in the
initial review. The replacement Guava coordinate was checked independently:

- `com.google.guava:guava:33.7.2-android` has child POM SHA-256
  `f7f6481d044bb0c3fd94f8be74a703c61dce54bc5d6c84bdcec9c1d9bfa27f1d`.
- Its exact cached parent is
  [com.google.guava:guava-parent:33.7.2-android](https://repo.maven.apache.org/maven2/com/google/guava/guava-parent/33.7.2-android/guava-parent-33.7.2-android.pom),
  30,330 bytes, SHA-256
  `336126e77147a7bb849750b972f53870577b7427e0ff37d68aca1d1a728a6eb2`.
  It directly declares `Apache License, Version 2.0` and the upstream URL
  `http://www.apache.org/licenses/LICENSE-2.0.txt`.

This is the new parent's actual cached declaration, not an inference from the
older 31.0.1/33.5.0 parent versions. `failureaccess:1.0.3` still points to
`guava-parent:33.4.0-android`; `listenablefuture:1.0` remains in the combined
contexts alongside its separate empty compatibility artifact. The SLF4J rows
still require two parent hops to the matching MIT-declaring BOMs. Ancestor POMs
are supplementary metadata, not additional installed coordinates or artifact
hashes.

The raw summary and external SBOM entries deliberately remain direct-only:
**seven `NO_DIRECT_LICENSE_DECLARATION` statuses are retained**, without guessed
SPDX identifiers, concluded licenses, `AND`/`OR` expressions or legal clearance.
Ancestor evidence closes the investigation of why those exact child POMs omit a
direct declaration; it does not complete notice/text retention, redistribution
rights, embedded-native review, Google terms review or compatibility review.
This addendum read local inventory/POM/cache bytes only and performed no new
network requests, inference calls, Gradle/device execution or dependency changes.

## Offline archive notice evidence — 8 December 2026

The [notice collector](../../validation/notices/README.md) now processes the
frozen patched inventory using existing cached artifacts only. Its
[local receipt](../../validation/releases/results/2026-12-08/notice-evidence.json)
binds the uncommitted tooling bytes over base `f4f0318`, real output hashes and
all **512 local tooling tests**, including **48 notice tests**. No Gradle, SDK,
device, service or network operation was used for this collection stage.

All **275 distinct selected archives** matched their expected sizes/hashes:
**120 JAR / 97 AAR / 58 KLIB**. The collector inspected **96 explicitly supported
nested archives**, retaining **84 candidate occurrences / 32 distinct contents /
9,079,577 bytes**. Coordinate statuses remain **40 CANDIDATES_FOUND,
10 EMPTY_BUNDLE, 214 NO_CANDIDATE and 41 METADATA_ONLY**. It records **26
uninspected nested archive paths** rather than treating them as covered.

Exact bytes, duplicate positions and graph membership are retained; candidate
filenames do not establish applicability or complete attribution. Dedicated
named texts were absent from selected ONNX, Reactive Streams and datastore
external-protobuf archives; supplementary source/javadoc and ancestor texts
are outside this collector's scope. OkHttp's publicsuffix notice needs its own
embedded-component review. Existing POM findings, Google terms and shipping
content decisions remain separate. Full candidate material stays under ignored
`validation/notices/build/maven-01`; no blanket root NOTICE was invented.

## Auxiliary and source evidence — 9 December 2026

The [supplemental review](../../validation/releases/results/2026-12-09/native-maven-attribution.json)
reproduced the original collector report without changing it, then inspected all
26 recorded auxiliary archives across 22 AARs: 15 `annotations.zip`, ten
`lint.jar` and one `inspector.jar`. No named notice candidates or further nested
archives were found. Seventeen supplemental tests passed, including changed
inputs, unsafe ZIP paths, duplicate occurrences and inspection limits. These
auxiliary roles do not establish exclusion from delivery of an entire AAR.

Exact source-JAR evidence distinguishes the Reactive Streams versions: all five
Java headers in 1.0.3 name CC0, while all five in 1.0.4 name MIT-0. The
[retained terms manifest](../../validation/notices/supplemental/manifest.json)
binds the official version-tag commits, original full texts and source-JAR
hashes. The 1.0.3 project LICENSE and CC0 legal code, and the 1.0.4 project
LICENSE, are retained unchanged. These supplementary texts do not change the
direct-only SBOM or establish notice delivery in a downstream app.

The ONNX Android 1.24.3 source JAR contains 37 MIT Java source headers; that does
not assess its embedded native code. The datastore external-protobuf 1.1.7 source
JAR is only 261 bytes, with no Java files or named terms, so it does not close
that evidence gap. OkHttp 4.12.0's binary and source JARs contain identical
publicsuffix notices and compiled data. Its
[official notice](https://raw.githubusercontent.com/square/okhttp/parent-4.12.0/okhttp/src/main/resources/okhttp3/internal/publicsuffix/NOTICE)
identifies MPL 2.0, but the exact original list snapshot remains unestablished.

A separate packaging-path check covered all 298 selected alpha archive payloads,
including 18 first-party AARs and 34 KLIBs. The AARs contain `classes.jar` without
additional nested archives. The 1,340 observed class entries are under the
project namespace; no native object paths were found. The 88 POMs contain 32
distinct directly declared external coordinates. These path and metadata checks
distinguish the inspected Maven containers from the linked Apple frameworks;
they do not detect copied, generated or inlined third-party code or replace the
305-coordinate transitive inventory.

## Notice and release work still required

- Preserve the selected child/ancestor POM hashes and retrieve applicable full
  license/notice texts with version provenance for the frozen candidate. If an
  automated ancestry overlay is added, record child and ancestor coordinates,
  hashes, depth and source separately. Keep the original direct-only findings.
- Inspect the actual redistributed archives for embedded third-party components,
  LICENSE/NOTICE files, copyright notices and changed-file requirements. A
  first-party `META-INF/LICENSE` and a POM name do not establish complete
  third-party attribution. Do not invent NOTICE authors or strip upstream notices.
- Define the distribution being approved: thin Maven variants, source archives,
  application examples and statically linked Native/framework outputs can carry
  different dependency contents. Obtain maintainer/legal review of the Google
  terms, intended client audience and redistribution route before public release;
  document any excluded optional adapters explicitly.
- Review the remaining direct declaration names against their actual texts before
  mapping to SPDX identifiers. The current external CycloneDX entries contain
  declared names/URLs only: this review adds no concluded license, `AND`/`OR`
  expression or automatic Apache/MIT mapping. Different licenses on unrelated
  components are not a dual-license choice for each component.
- Complete the separate [Native dependency review](native-dependency-review.md),
  including the separately acquired Apple runtime binaries and their transitive
  notices. This Maven graph does not assess all native third-party code, platform
  toolchains, models, remote-service terms, vulnerabilities or legal compatibility.

`licenseReviewComplete` and `securityComplete` remain **false**. Ancestor evidence for the
initial nine and current seven direct-metadata gaps does not clear the separately
recorded Google-terms coordinates, certify
the other declarations, approve publication or establish an all-Apache dependency
claim. This review made no inference/service-access calls, changed no dependency, accepted no terms,
and performed no Gradle/device execution or source upload.
