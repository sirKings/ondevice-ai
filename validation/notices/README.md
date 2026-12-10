# Offline notice evidence

These tools retain candidate license and notice material from exact cached
dependency archives and verify its delivery in documentation JARs. They use
Python's standard library and make no network, Gradle, SDK-execution, inference
or device calls. They do not enable publication,
change dependencies or decide license compatibility. They never execute HTML,
JavaScript or fonts.

Run commands from the repository root. Prepare a parent directory, then choose
new output directories; existing outputs are never overwritten:

```sh
mkdir -p validation/notices/build
```

Generated material stays under ignored `build/` directories. Keep the original
inputs and reports together for review. Do not copy an evidence bundle into an
SDK and describe it as complete attribution without reviewing the actual shipping
contents, applicable upstream terms and recipient accessibility.

## Maven archives

First prepare the frozen production inventory and matching direct-license
summary using the [dependency workflow](../dependencies/README.md). All selected
artifacts and POM evidence must be available locally.

```sh
python3 validation/notices/maven.py \
  --inventory build/release-dependencies/inventory.json \
  --summary validation/releases/results/2026-12-08/dependencies/summary.json \
  --cache-root /path/to/gradle/caches/modules-2/files-2.1 \
  --output validation/notices/build/maven-review-1
```

The summary argument is optional, but supplying the frozen summary checks exact
agreement with its graph/POM evidence. Select a summary for the same inventory;
the dated example does not attest future dependencies.

The collector verifies inventory/POM evidence, uniquely matches each selected
artifact by its coordinate and expected bytes, and checks bounded ZIP contents.
It inspects JAR/AAR/KLIB archives and the explicitly supported nested
`classes.jar` and `libs/*.jar` paths. Other nested archives are reported as
uninspected. It preserves duplicate member positions, coordinate and graph
membership, exact candidate bytes, encoding status and content hashes. Candidate filenames are
recognizers, not conclusions about which license applies.

Outputs include `report.json`, content-addressed `texts/` files and a final
`receipt.json` binding their hashes. Coordinate statuses distinguish:

- `CANDIDATES_FOUND`: nonempty named candidate text was retained.
- `INDEX_ONLY`: a nonempty candidate index was found without nonempty text.
- `EMPTY_BUNDLE`: only empty candidate bundles were found.
- `NO_CANDIDATE`: no recognized nonempty candidate was found.
- `METADATA_ONLY`: the inventory selected no artifact for that coordinate.

These statuses are not compliance results. Parent-license inheritance, separately
cached source/javadoc archives, exact embedded-component source mapping and
service eligibility need separate review. In particular, a doclet license in a
javadoc JAR is not evidence of the component's own license. The direct-only SBOM
license declarations and their recorded gaps remain unchanged.

### Inspect recorded auxiliary AAR archives

The optional [supplemental collector](maven_nested.py) inspects the exact
`annotations.zip`, `lint.jar` and `inspector.jar` members left uninspected by a
frozen baseline report. It first reproduces that report from the same inventory
and selected archives, then checks its expected member count. Choose a new
output directory; the baseline report stays unchanged:

```sh
python3 validation/notices/maven_nested.py \
  --inventory build/release-dependencies/inventory.json \
  --summary validation/releases/results/2026-12-08/dependencies/summary.json \
  --baseline-report validation/notices/build/maven-01/report.json \
  --baseline-report-sha256 a3df05b5c3fdab3ec206335ade276a6079a134361bbd7c1de2c5086503633530 \
  --expected-member-count 26 \
  --cache-root /path/to/gradle/caches/modules-2/files-2.1 \
  --output validation/notices/build/maven-nested-review-1
```

This dated input inspected all 26 recorded members across 22 AARs: 15 annotation
ZIPs, ten lint JARs and one inspector JAR. No named notice candidates or deeper
archives were found. Their auxiliary roles do not establish exclusion from
delivery of the whole AAR, and a filename scan does not establish its license.
The [review receipt](../releases/results/2026-12-09/native-maven-attribution.json)
preserves this scope and the unchanged baseline.

Separately retained [exact-version project terms](supplemental/manifest.json)
cover Reactive Streams 1.0.3 and 1.0.4, using immutable upstream commits and
matching source-JAR header evidence. These are supplementary review inputs;
they are not an aggregate SDK NOTICE or a new concluded license in the SBOM.

## Apple native archives

Supply the original pinned SDK archives explicitly. The collector does not
search caches or download an archive on your behalf:

```sh
python3 validation/notices/native.py \
  --litert-archive /path/to/CLiteRTLM.xcframework.zip \
  --onnx-archive /path/to/Microsoft.ML.OnnxRuntime.1.24.3.nupkg \
  --inventory validation/dependencies/native-components.json \
  --output validation/notices/build/native-review-1
```

The pinned LiteRT-LM 0.20.0 and ONNX Runtime 1.24.3 outer archives and selected
notice members must match their sizes and SHA-256 values. The bundle retains
both complete supplied LiteRT OSS ZIPs, the framework license text, every nested
notice occurrence, and the two exact ONNX license/notice resources. Repeated
filenames remain separate provenance records even when identical bytes share
one content-addressed object. Current ONNX source-control resources retain the
same original CRLF bytes; the native inventory's older Git-blob records remain
historical evidence.

`manifest.json` records the source pins and occurrence identities; `index.md`
links to the exact `objects/` bytes. SDK binaries and complete SDK archives are
excluded from the output. HTML notices remain their supplied bytes. The tools
do not execute, modify or automatically display them.

The resulting evidence does not identify every linked component or corresponding
source revision, cover the Kotlin aggregate's complete native runtime, or prove
final app/archive packaging and notice accessibility. Tool-only licenses, OS
frameworks, optional model weights and hosted-service terms remain separate.
See the [native review](../../docs/releases/native-dependency-review.md).

The [recipient source information](native-source-information.md) supplies pinned
vendor release/patch recipe links and immutable Eigen source archives. Both
archives were publicly downloaded and matched their recipe digests; their
original `COPYING.MPL2` members were inspected. Include this document with the
retained native notice resources in each package. This is source-access information,
not an independently reproduced vendor build or per-symbol license conclusion.

## Kotlin/native runtime attribution

The [runtime inputs](runtime/manifest.json) retain original version-bound terms
for Kotlin/Native 2.4.21 and the native dependencies selected by the aggregate:
coroutines 1.10.2, serialization core/JSON 1.13.0, atomicfu 0.26.1 and Okio 3.18.2.
The original coroutines, serialization and atomicfu NOTICE texts are included.
The cached native standard-library source archive identifies GWT, Guava,
ThreeTenBP and Harmony ancestry; its Unicode data and selected iOS runtime
bitcode inputs also motivate retaining the supplied Unicode/libbacktrace terms.
The compiler-only NOTICE and host-only libffi/LLVM attribution are not labelled
as iOS runtime components. Broader source-index entries remain context, not a
claim that compiler/test data ships.

After resolving the release inventory and compiling the aggregate, collect a
new offline bundle:

```sh
python3 validation/notices/runtime.py \
  --inventory build/release-dependencies/inventory.json \
  --klib-manifest apple-bindings/build/classes/kotlin/iosArm64/main/klib/apple-bindings/default/manifest \
  --klib-manifest apple-bindings/build/classes/kotlin/iosSimulatorArm64/main/klib/apple-bindings/default/manifest \
  --output validation/notices/build/runtime-review-1
```

The collector verifies both selected native dependency graphs, artifact pins and
aggregate KLIB dependency identities. It rejects changed catalog versions,
unreviewed dependencies, missing targets, changed original texts, symlinks and
unexpected files. The bundle contains 21 original-text records in 17 distinct
objects, plus its manifest, readable index and input receipt. Package tooling
copies the 19 notice resources, verifies their exact bytes and keeps the receipt
as producer evidence. Original text paths and generated Apple notice mirrors
disable Git text conversion so their upstream line endings remain intact.

This establishes selected input coverage and notice delivery, not exact
dead-code elimination, a reproduced vendor build, legal clearance or a statement
that every retained source ancestry survives in each final binary. Separate
LiteRT/ONNX source obligations and final application notice presentation remain
distinct from the Kotlin input bundle.

## Dokka documentation notices

The tracked [documentation bundle](documentation/index.md) retains **96 original
license/notice texts** for **91 component or candidate records**, with original
bytes and whitespace intact. JS package notices, Dokka root/Prism terms and font
package/project license variants are retained together. Git attributes disable
text normalization and whitespace diagnostics for original licence paths.
Narrow whitespace-only rules also preserve the generated index layout and the
readable page's mirrored text.

The [offline verifier](dokka.py) pins **52 static assets** and validates two
generated metadata files. After an explicit alpha documentation build, inspect
the generated assets or the actual packaged archive:

```sh
python3 validation/notices/dokka.py \
  --documentation core/build/dokka/html --module core

python3 validation/notices/dokka.py \
  --archive core/build/libs/core-0.1.0-alpha1-javadoc.jar --module core
```

Directory mode checks asset bytes. Archive mode additionally verifies the exact
**103 resource files** under `META-INF/documentation-notices` and an identical,
self-contained `third-party-notices.html` at the documentation root. The readable
page contains escaped retained texts; it loads no scripts, bundled fonts or
remote assets. The opt-in Gradle documentation JAR task always runs this verifier,
including when generation is up to date, and publication depends on its success.
The new verifier requires Python 3.12 only for the opt-in documentation maintainer
build; ordinary no-Dokka behavior is unchanged.

Earlier `build/maven-staging-alpha-notices-02` passed staging, metadata validation
and ktlint; all **88 staged javadoc aliases** passed actual-byte notice delivery.
The [receipt](../releases/results/2026-12-08/documentation-notice-delivery.json)
records **649 Python tests across twelve suites** passing on the corrected source,
including 16 notice and 22 unsigned-bundle tests. All three checker findings are
closed. The [unsigned local review](../../docs/releases/unsigned-review.md) covers **581 payloads /
2,324 checksum sidecars / 2,905 ZIP entries**, **76,932,357 ZIP bytes**, with
**581 missing signatures / 0 present**. All readiness/signing/upload/legal flags
remain false. Corrected-code preparation/checking at
`build/central-unsigned-review-02` produced ZIP, plan and audit byte-identical to
prototype `review-01`; the initial 645-test result remains historical.
No credentials/keys, signing, GitHub push, Actions or account change
occurred in this stage; no new inference, device, simulator or ABI tests ran.

Those historical outputs contain the earlier 100-resource bundle. The later
frontend review below adds three notice texts. An old documentation archive is
rejected by the current verifier; earlier receipts retain their own scope and
counts. Overall source correspondence and legal controls remain false.

### Reconstructed frontend source-map evidence

A local build from the pinned Dokka source and npm lock reproduced the shipped
`main.js` and `main.css` byte for byte. Nine version-only lock rows needed
supplemental registry/integrity fields; the original lock, restricted overlay,
tool versions, asset bytes and source maps are bound by a reviewed operator
record. It is local operator-produced evidence, not independent build attestation.

The [offline analyzer](frontend.py) validates that record and decodes actual
source-map references. The [correspondence record](frontend-correspondence.json)
retains 555 mapped entries across 81 component/version records. Of the source
contents, 507 match original source files, 41 are transformed, and seven are
explicit generated webpack runtime entries. The review identified missing
notice records for `css-loader:6.11.0`, `style-loader:3.3.4` and `webpack:5.94.0`;
their three original LICENSE files are now retained without removing the older
conservative candidates. The 52 static asset bytes remain unchanged.

Supply explicit cached inputs and the reviewed operator-record digest; this
checker does not install npm packages or execute a frontend build:

```sh
python3 validation/notices/frontend.py \
  --archive /path/to/dokka-base-2.3.0.jar \
  --source-archive /path/to/pinned-dokka-source.zip \
  --rebuilt-directory /path/to/rebuilt-assets \
  --lock /path/to/reviewed-build-package-lock.json \
  --notice-manifest validation/notices/documentation/manifest.json \
  --package-cache /path/to/private-npm-cache \
  --build-proof /path/to/operator-build-proof.json \
  --expected-build-proof-sha256 REVIEWED_SHA256 \
  --output validation/notices/build/frontend-review-1.json
```

Exit 0 requires both asset matches and retained notice records for every
classified mapped component. Exit 1 records a mismatch or coverage gap; exit 2
rejects invalid evidence. Source-map references do not establish universal
optimized-module survival, legal applicability or complete native/Maven
attribution. See the
[review receipt](../releases/results/2026-12-09/documentation-frontend.json)
for the exact tooling and input scope.

The subsequent [exact-source stage](../releases/results/2026-12-10/documentation-frontend-stage.json)
passed from commit `c5e5eb6`, clean before and after the offline build. All 88
actual documentation publication archives contain the updated 103-resource
bundle. Only those archives and their 352 checksum sidecars changed; the other
493 selected payloads match the previously tested alpha byte for byte. The
earlier consumer checks retain their original execution scope. No paid hosted
run, real-key signing, device work or publication was performed.

## Verification and release use

```sh
python3 -m unittest discover -s validation/notices -p 'test_*.py'
```

CI runs these synthetic offline tests in the inexpensive validation job. It does
not collect real artifacts or prepare model assets. Source/workflow changes
still select full CI under the [scope policy](../ci/README.md).

Before release, regenerate evidence from the actual candidate inventory and
selected archives, review gaps and upstream materials, choose which notices
belong with each distributed artifact, and verify their delivery in isolated
consumers. A collection pass means the selected bytes were retained correctly;
`licenseReviewComplete`, source mapping and distribution clearance remain open.
