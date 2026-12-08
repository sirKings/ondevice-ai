# Offline notice evidence

These collectors retain candidate license and notice material from exact cached
dependency archives. They use Python's standard library and make no network,
Gradle, SDK-execution, inference or device calls. They do not enable publication,
change dependencies, render HTML, or decide license compatibility.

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
one content-addressed object. ONNX CRLF bytes are preserved independently from
the normalized source-control copies.

`manifest.json` records the source pins and occurrence identities; `index.md`
links to the exact `objects/` bytes. SDK binaries and complete SDK archives are
excluded from the output. HTML notices remain their supplied bytes. The tools
do not execute, modify or automatically display them.

The resulting evidence does not identify every linked component or corresponding
source revision, cover the Kotlin aggregate's complete native runtime, or prove
final app/archive packaging and notice accessibility. Tool-only licenses, OS
frameworks, optional model weights and hosted-service terms remain separate.
See the [native review](../../docs/releases/native-dependency-review.md).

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
