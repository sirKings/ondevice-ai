# Local staged artifact review

Reviewed **7 December 2026**, after the local `stageLibraries` run. This review
inspects actual files selected by Maven snapshot metadata, separately from the
configured publication inventory. It does not upload, sign or approve a public
release.

**Latest bounded artifact audit: PASS, with zero findings.** The clean restaged
output contains no recognized absolute home/workspace paths in its 34 KLIBs.
All 88 attached license texts and 176 embedded copies match the reviewed root
license, including every Android AAR's nested `classes.jar`. The
[sanitized audit receipt](../../validation/releases/results/2026-12-07/staging.json)
records the exact selected snapshot set and checks below. An independent rerun
matched that receipt in full. Earlier path and license findings are retained
below as resolved history. This is neither public-release approval nor an
attestation of a frozen release candidate.

## Reproduce the bounded review

From the repository root, after staging has finished:

```sh
python3 validation/consumers/audit_staging.py \
  --repository build/maven-staging \
  --inventory-log /private/tmp/ondevice-publication-inventory.log
python3 -m unittest discover -s validation/consumers -p test_audit_staging.py
```

The [scanner](../../validation/consumers/audit_staging.py) prints JSON with
relative artifact/entry paths and classifications, never matched credential or
absolute-path values. Exit `0` means its checks passed, `1` means findings need
review, and `2` means the input could not be audited. The
[24 offline tests](../../validation/consumers/test_audit_staging.py) passed with
authored temporary fixtures; no build, device, native inference or network is
used by these tests.

The scanner reads each version's `snapshotVersions` entries, rather than
selecting a timestamp by glob order or scanning stale files from earlier failed
runs. It checks metadata again before finishing to detect concurrent restaging.
The only additional metadata target accepted for a license is the exact pair
`classifier=license`, `extension=txt`. Every publication must provide it. Its
content is bounded to 16 KiB and must match the unchanged root license SHA-256
`cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30`.
`META-INF/LICENSE` copies are checked against the same bytes. Arbitrary text
classifiers, differently typed license attachments and placeholders are rejected.

Archive limits are 128 MiB per other selected artifact, 10,000 entries per container,
16 MiB per entry, 512 MiB total decompressed entry content and two nested archive
levels. Bounds or unsupported inputs produce findings rather than a partial
success claim. ZIP entries are never extracted or executed.

## Actual selected inventory

The [publication convention](../../gradle/publishing.gradle.kts) and the recorded
`libraryPublicationInventory` output list **19 library modules**. The actual
staging metadata selects **88 coordinate publications**:

- Sixteen modules have common metadata, Android, JVM, iOS ARM64 and iOS ARM64
  simulator publications: `core`, `routing`, `runtime`, `testkit`,
  `adapter-apple`, `adapter-gemini`, `model-management`, `local-resources`,
  `adapter-litert`, `structured-output`, `sessions`,
  `session-storage-sqldelight`, `retrieval`, `retrieval-storage-sqldelight`,
  `embedding-tokenizer` and `adapter-onnx`.
- `adapter-mlkit` and `adapter-gemini-firebase` each have common metadata and
  Android publications; they do not advertise JVM or native provider targets.
- `apple-bindings` has common metadata, JVM and the two iOS publications. It
  does not publish an Android variant.

No sample application, validation application, benchmark transport or manual
Qwen application coordinate is selected. The reusable `testkit` is an intended
library, not a packaged test application.

The latest selected set contains **493 files**: 88 POMs, 88 Gradle module
metadata files, 19 Kotlin tooling JSON files, 88 license text attachments,
158 JARs, 18 AARs and 34 KLIBs.
The archive walk inspected **210 top-level archives** and the **18 nested
`classes.jar` archives** in AARs, covering **4,442 entries** and **14,930,624
decompressed bytes**. No content exceeded the scan bounds.

All latest metadata-selected values are **`0.1.0-20261207.211158-2`**, after
cleaning the staging directory and completing the licensed, relative-path build.
Each publication's selected files are coherent. The fresh selection manifest
SHA-256 is **`f9a27ad1b780bb0c346e78df40d6deea1c6937affc792ccdfa2170c31ce11c85`**.
It covers sorted relative selected filenames and their SHA-256 values; no older
file was substituted for a latest target.

For history, the initial pre-fix set selected 405 files, 4,266 archive entries
and 12,865,676 decompressed bytes, with timestamp `20261207.201800` and a mix
of publication build numbers `-1`/`-2`. Its different manifest digest was
`9336e04d684cb2fdb206002dcd4d4b8debe98717766322c11167852efba8fbd4`.
That historical binding is not evidence for the rebuilt artifacts.

An intermediate licensed/relative-path set selected
`0.1.0-20261207.205244-1`, with 4,424 archive entries, 14,653,154 decompressed
bytes and selection digest
`0fc25e368fc925e486de736b092b0485b1fd9569affe72a2591ab6c9b7aa8d9a`.
Its path findings were resolved, but the Android embedded-license gap remained.
It is superseded by the passing selected set above.

## Checks that passed on this selected set

- **Coordinates and variants:** every selected POM uses provisional
  `dev.ondevice.ai` and `0.1.0-SNAPSHOT` with its expected artifact ID. All 88
  Gradle metadata components agree with their parent library. The metadata has
  **452 variants**, including documentation/source variants and redirects;
  this is not 452 independently supported platforms or providers.
- **Artifact references:** all **245 variant file references** have matching
  sizes and all **980 declared digests** match the selected files. All **207
  platform redirects** resolve to the expected local coordinate and version.
  All **1,972 checksum sidecars** match the 493 selected files. These checks
  establish local consistency, not a cryptographic signature or release
  provenance attestation.
- **Sources:** all 88 publications have a source JAR. Eighty-six contain actual
  Kotlin sources, rather than a README placeholder. The common source JARs of
  the two Android-only adapters are intentionally empty of Kotlin files; their
  Android source JARs contain the real implementations. No synthetic Javadoc
  artifact is present. This does not establish a generated API-reference site.
- **Payload separation:** no selected archive entry was identified as trained
  weights, APK/AAB/IPA, Firebase configuration, service-account configuration,
  signing material or a raw test/device report. No authored ONNX fixture was
  bundled in this set. The scanner recognizes the repository's tiny authored
  ONNX fixtures by digest if they appear in another reviewed input, rather than
  calling every `.onnx` file a trained model.
- **Credential recognizers:** no private-key header, service-account marker,
  recognized cloud credential or literal refresh-token candidate was found in
  selected metadata or recursively scanned entries. No credential-bearing or
  nonpublic repository URL was identified in the reviewed publication metadata.
  Real license text is not classified as a credential.
- **Verified SDK license bytes:** all **88 license text attachments**, all
  **158 top-level JAR copies**, and the **18 nested Android `classes.jar`
  copies** match the fixed root license digest. Thus all 176 selected top-level
  JAR/AAR distributions carry a verified embedded copy; the AAR copies are
  inside their nested JARs. Native KLIBs have verified license attachments.

## Findings and remaining distribution gates

### Resolved: absolute source paths in native binaries

The initial scan reports **36 affected archive entries across all 34 iOS
KLIBs**:

- Each KLIB's `default/ir/strings.knt` contains the build machine's absolute
  repository-source prefix.
- `structured-output-iosarm64` and `structured-output-iossimulatorarm64` also
  contain that prefix in
  `default/ir_inlinable_functions/strings.knt`.

These are binary Kotlin IR string tables, not source JARs or credential files.
The matched home-directory/user values are deliberately omitted from this
document. The inspected findings refer to repository sources; no Gradle-cache,
Konan-cache or Linux-home prefix variant was observed in those entries.

The build convention now uses the installed Kotlin/Native compiler's
`-Xklib-relative-path-base` setting for native compilations. Both native targets
were rebuilt/restaged. The fresh bounded scan found **zero** recognized absolute
home/workspace paths in all 34 actual KLIBs, including both structured-output
inline IR tables. This confirms the disposition of the initial finding for the
fresh selection above; it is not merely an inference from configuration.
KLIB ZIP entries were not rewritten by this audit.

### License text and third-party terms

All 88 POMs declare **the SDK source's Apache-2.0 license**. The fresh artifacts
also provide **88 verified `license.txt` attachments**, one per publication.
Every one of the **158 top-level JARs**, including source and native metadata
JARs, contains an exact root-license copy at `META-INF/LICENSE`. Native KLIBs
use the attached license text rather than an archive rewrite.

The intermediate build still omitted the copy from all **18 Android AARs**.
The generated common-source resource reached Java-resource processing, but
AGP's default exact `/META-INF/LICENSE` exclusion removed it during merge.
That intermediate scan correctly reported 18
`archive_missing_verified_sdk_license` findings.

Removing only that exact packaging exclusion and restaging resolved the gap.
The passing fresh scan verified the unchanged license bytes in every AAR's
nested `classes.jar`, without rewriting KLIBs or inventing a NOTICE file. The
initial absence of license texts and the intermediate Android gap are resolved
for this selected set. This proves the inspected packaging behavior, not legal
clearance for all distributed components.

The optional `adapter-mlkit-android` POM references
`com.google.mlkit:genai-prompt:1.0.0-beta4`. Its upstream POM declares ML Kit
Terms of Service. The SDK POM's Apache declaration does **not** change those
terms or assert that all transitive dependencies are Apache-licensed. ONNX's
upstream MIT license and third-party notices are retained separately in the
[Apple companion resources](../../apple/Sources/OnDeviceAIOnnx/Resources/LICENSE).
The complete per-target resolved dependency/native-component license inventory,
SBOM and redistribution review remain separate work.

### Provisional metadata and consumers

These artifacts remain `0.1.0-SNAPSHOT` under a provisional namespace. The
reviewed POMs have no project URL, SCM block or developer block; owner-approved
release metadata has not been invented to make local staging succeed.
Namespace ownership, security reporting, chosen alpha version, signing and
remote repository approval remain public-release prerequisites described in
[local publishing](local-publishing.md) and
[alpha readiness](alpha-readiness.md).

Separate local consumer builds passed for the standalone JVM example, refreshed
Android consumer, and KMP common/JVM plus iOS ARM64/simulator library compilations
against the staged coordinates. These are source/artifact compilation checks,
not device inference or final release-candidate attestation. This archive audit
did not run those builds and does not establish iOS application linking/
embedding, Swift package distribution, API behavior or physical model performance.
See the [consumer validation projects](../../validation/consumers/README.md) and
retain their exact artifact/source bindings when selecting a release candidate.

## Scope of this review

This is a bounded consistency and payload review of the selected local files.
It is not a complete secret scanner, entropy/obfuscation detector, private-data
classifier, vulnerability database review, transitive dependency resolution,
legal clearance or public-release approval. No remote publication, tag, signing
operation, device execution or native/Gradle build was performed by this audit.
The initial native-path and license-packaging findings are resolved for the
fresh selected bytes. At audit execution the candidate commit was not frozen;
the later [source review](../../validation/releases/results/2026-12-07/source-security.json)
binds snapshot `e18bb629` independently of these Maven artifacts. Public metadata,
namespace ownership, signing and other release gates remain separate. Any
further restage requires a new selection digest and completed scan.
