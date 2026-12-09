# Apple native dependencies and optional model provenance

This is a scoped engineering review for release preparation. It distinguishes
redistributed runtime code, optional model downloads, and Apple platform services.
It is not legal clearance, a complete repository SBOM, or confirmation that a
future application archive preserves every required notice.

The [machine-readable inventory](../../validation/dependencies/native-components.json)
records inspected source digests, exact artifact pins, notice hashes, and all
**355 embedded CLiteRT notice entries** across two slices. Repeated filenames are
preserved with occurrence numbers. The recorded source baseline identifies the
checkout; it does not attest a clean or reproducible binary build. No build,
device operation, cloud request, or model download was performed for this review.

Source-input digests and Git-blob records in that inventory are historical.
Since commit `1782c49`, narrow Git attributes retain the original ONNX CRLF bytes,
and preparation verifies the resources without rewriting source. The later
[byte review](../../validation/releases/results/2026-12-09/native-maven-attribution.json)
rehashed both vendor archives and confirmed that the two current ONNX resources
match their upstream members and current Git blobs exactly. It also rechecked
the older standalone candidate's 147 file records, including 129 native evidence
files. That candidate retains its original producer revision; these checks do
not claim a new framework build or final signed application.

## What the Apple package distributes

[Package.swift](../../apple/Package.swift) exposes three products:

- `OnDeviceAIApple` links the locally generated first-party `OnDeviceAI`
  aggregate and the Swift constraints target. Its Foundation Models backend
  invokes Apple's OS frameworks and OS-managed models.
- `OnDeviceAILiteRT` additionally links the official **LiteRT-LM 0.20.0**
  `CLiteRTLM` binary. The inspected device binary is a dynamic framework.
- `OnDeviceAIOnnx` additionally links the official **ONNX Runtime 1.24.3**
  framework through the C bridge, and copies its license resources. The inspected
  device framework contains a static archive, so its notices must accompany the
  resulting consumer application even when no separate ONNX dynamic framework
  appears in the app.

The product dependency graphs are separate. This review does not establish which
artifacts SwiftPM resolves or downloads when a consumer selects only one product.
The manifest also contains local framework paths, so it describes a source-checkout
workflow rather than a complete standalone hosted Swift binary release.

[apple-bindings](../../apple-bindings/build.gradle.kts) builds the first-party
`OnDeviceAI` static XCFramework from eleven exported project modules plus its
runtime dependencies. The historical inventory's nine-module description
predates the `sessions` and `structured-output` exports; it is not a current
aggregate SBOM. The root [Apache-2.0 license](../../LICENSE) covers the
project's source; it does not replace licenses of Kotlin/runtime code or native
dependencies incorporated into generated artifacts. Reconcile that aggregate
with the candidate dependency inventory before distributing the binary.

## LiteRT-LM: artifact notices are broader than its top-level license

The repository pins
[`CLiteRTLM.xcframework.zip` at v0.20.0](https://github.com/google-ai-edge/LiteRT-LM/releases/download/v0.20.0/CLiteRTLM.xcframework.zip)
to SHA-256
`ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7`.
The [official v0.20.0 manifest](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/Package.swift)
corroborates that pin. On **8 December 2026**, the offline notice-evidence review
independently rehashed the existing **94,534,683-byte** compressed ZIP in the
local SwiftPM artifact cache. Its digest matches that pin, and its two supplied
`LICENSE` files and two OSS ZIPs match the extracted-cache inventory below.
No new download or SDK execution was involved.

The upstream project [declares Apache-2.0](https://raw.githubusercontent.com/google-ai-edge/LiteRT-LM/v0.20.0/LICENSE).
Both cached framework slices contain a 16,086-byte `LICENSE`, including additional
MIT/BSD attribution material, and a `third_party_licenses.bundle/oss_licenses.zip`:

- Device: **178 entries / 167 distinct entry names**, archive SHA-256
  `d5be26a384ca447c61e95e2437a71ab3e8fe2945dd9d6466ea541fa6cf5d8d7f`.
- Simulator: **177 entries / 166 distinct entry names**, archive SHA-256
  `13146a630879c6b3527474c819b57d7d0dcf37ddde4ce7c824744d80cea1a58e`.
  The device bundle additionally contains `rules_swift.html`.

These are actual artifact notice inventories, rather than a list inferred from
Maven metadata. They include Abseil, BoringSSL, Eigen, FlatBuffers, ICU4C,
KleidiAI, llguidance, MediaPipe, Protocol Buffers, SentencePiece, TensorFlow,
tokenizers, XNNPACK and many Rust crates. Presence in an upstream notice bundle
is **not** proof that every listed component is linked into each slice; the full
source versions and build configuration remain unestablished.

`Eigen3.html` labels its source **Eigen 3.3.90**, describes primarily MPL-2.0
licensing, provides a source location, and contains additional license texts and
file lists. Resolve the exact included code, revision, build switches and source
availability before concluding its obligations are met. Mozilla's
[MPL FAQ](https://www.mozilla.org/en-US/MPL/2.0/FAQ/) explains the file-level scope
and source-information obligations for executable/library distribution. The
presence of GPL-related text in a broad upstream notice does not establish that
the application contains GPL-licensed code or determine its overall license.

Retain the complete supplied `LICENSE` and OSS bundle when embedding the dynamic
framework. Cached debug simulator/device build products preserve these files;
the inventory records their matching hashes. Inspect the **final consumer
app/archive** as a separate gate and provide recipients with readable notices.
An embedded ZIP's presence alone does not establish that recipients can find and
read its contents.

## ONNX Runtime: exact notice retention is verified

[prepare-onnx.py](../../apple/scripts/prepare-onnx.py) pins the official
[`Microsoft.ML.OnnxRuntime` 1.24.3 NuGet package](https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/1.24.3/microsoft.ml.onnxruntime.1.24.3.nupkg):

- Outer archive: **125,168,387 bytes**, SHA-256
  `e4ab3b236c1b803e1e7167fe9a75caa1b82a2fd4ae82abbd130937c07517bcdb`.
- Inner `runtimes/ios/native/onnxruntime.xcframework.zip`: **50,209,008 bytes**,
  SHA-256 `c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142`.

Both digests were recomputed from an existing cached package. The prepared
device binary matches the verified inner archive. That inner ZIP contains no
license/notice files; the preparation script separately retains the outer
package's [MIT LICENSE](../../apple/Sources/OnDeviceAIOnnx/Resources/LICENSE) and
[ThirdPartyNotices.txt](../../apple/Sources/OnDeviceAIOnnx/Resources/ThirdPartyNotices.txt).
Their tracked bytes exactly match the verified outer members. Package.swift's
resource declaration and cached debug build products retain both resources.
The [upstream v1.24.3 license](https://raw.githubusercontent.com/microsoft/onnxruntime/v1.24.3/LICENSE)
also identifies the main project as MIT.

Keep the MIT copyright/permission text and the complete supplied third-party
notice file. The latter is an omnibus NuGet notice covering multiple platforms:
it includes Eigen, Protocol Buffers and an Intel MKL license, among many others.
It does not establish that Intel MKL or every mentioned component is present in
the iOS archive. A target-specific component/source mapping is still needed;
neither deleting unfamiliar notice sections nor attributing every section to
the iOS binary is justified by this evidence.

## Tagged native source recipes

The later byte review also records source candidates from immutable upstream
recipes. LiteRT-LM's `v0.20.0` source resolves to
`95df4c2a932b4917ace66fcfef6c154e8d2a6699`; its TensorFlow dependency leads to an
[Eigen recipe](https://raw.githubusercontent.com/tensorflow/tensorflow/faa06da43657488c1f7479289d11d15e03a15ba1/third_party/xla/third_party/eigen3/workspace.bzl)
declaring revision `ea13a98decd497a8c5588fb5de71b57bcf10d864`.
ONNX's `v1.24.3` resolves to `3a728b75062256951b6e19ce718907cf1a1d4cf0`; its
[dependency recipe](https://raw.githubusercontent.com/microsoft/onnxruntime/3a728b75062256951b6e19ce718907cf1a1d4cf0/cmake/deps.txt)
declares Eigen revision `1d8b82b0740839c0de7f1242a3585e3390ff5f33`.
These are tagged recipe declarations. They do not attest which source files,
patches or build flags produced the released binaries. In particular, the
supplied LiteRT Eigen notice's `3.3.90` label and moving repository URL do not
establish that correspondence.

The cached Kotlin/Native 2.4.21 license README separately identifies source
ancestry used by parts of the standard library. Its compiler-distribution
NOTICE is explicitly scoped to the compiler. Copying every toolchain notice
would not establish which runtime code is incorporated into the aggregate;
that linked-runtime mapping remains open.

## Optional model artifacts have separate provenance

These trained weights are optional, ignored local downloads, rather than default
weights in the SDK's source or Maven/Swift products. Model-license declarations
do not establish complete training-data provenance or grant rights to every
possible generated output. The inventory preserves closed-lock URLs, revisions,
sizes and weight digests; this audit rehashed cached small metadata files, not
the multi-gigabyte weights.

- **SmolLM2-135M-Instruct:** the
  [sample catalog](../../samples/android/app/src/main/assets/model-catalog.json)
  pins conversion repository `litert-community/SmolLM2-135M-Instruct` at
  `f7e76881373410af03873a1d92e939495ba98f7b`. The verified conversion card declares
  Apache-2.0 and names `HuggingFaceTB/SmolLM2-135M-Instruct` as its base. The pack
  retains only weights and that card: no full license text, upstream base-model
  card or pinned base revision. Add those provenance/license records before
  treating the prepared pack as ready for redistribution.
- **all-MiniLM-L6-v2:** the [embedding lock](../../validation/embeddings/assets.lock.json)
  and sample catalog pin revision `1110a243fdf4706b3f48f1d95db1a4f5529b4d41`.
  Its [pinned upstream card](https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/blob/1110a243fdf4706b3f48f1d95db1a4f5529b4d41/README.md)
  declares Apache-2.0. The lock retains that card and tokenizer/configuration
  metadata; the sample pack retains the card, graph and vocabulary. Neither pins
  a standalone license text, and the inspected
  [pinned root file listing](https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/tree/1110a243fdf4706b3f48f1d95db1a4f5529b4d41)
  does not list a LICENSE. Record and retain the applicable full terms and
  attribution alongside the chosen artifacts before redistributing a pack.
- **Qwen2.5-1.5B-Instruct INT8:** the
  [separate larger-model lock](../../validation/text-models/qwen2.5-1.5b-int8.lock.json)
  pins conversion revision `60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b`, upstream
  revision `989aa7980e4cf806f80c7fef2b1adb7bc71aa306`, both cards, and the full
  [upstream Apache-2.0 LICENSE](https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct/blob/989aa7980e4cf806f80c7fef2b1adb7bc71aa306/LICENSE).
  All three cached metadata files match their lock digests. This is stronger
  retention evidence, not complete model redistribution clearance.

For artifacts actually redistributed under Apache-2.0, prepare recipients' full
license text, retain applicable attribution/NOTICE material and identify changes
where required by [section 4](https://www.apache.org/licenses/LICENSE-2.0).
A metadata license tag alone is not the full license text. Do not invent a
blanket NOTICE or assume that every upstream has an additional NOTICE file;
derive the contents from the exact distributed works.

## Apple frameworks and Private Cloud Compute

The Foundation Models bridge imports Apple's `FoundationModels` framework;
the ONNX C bridge also links system Foundation, CoreML, Accelerate and libc++.
These are platform dependencies, rather than open-source native archives
relicensed by this repository. No Apple model-weight download is pinned or
bundled here. See Apple's [Foundation Models documentation](https://developer.apple.com/documentation/foundationmodels).

Private Cloud Compute is an optional remote OS service. The implementation
checks a managed-entitlement flag, OS availability, device eligibility and quota.
That flag is application configuration, not evidence that Apple granted access.
Record platform/service terms, permitted use and actual entitlement eligibility
separately. This review makes no cloud-access or licensing-clearance claim.

## Remaining release work

1. Verify full notice retention and recipient accessibility in each final
   consumer app/archive, including the static ONNX resources.
2. Resolve target-specific native component revisions, applicable terms and
   corresponding source information, prioritizing the Eigen material. Keep the
   upstream notice bundles intact while resolving that mapping.
3. Complete SmolLM2/MiniLM pack license/provenance retention and review the Qwen
   conversion/upstream terms for the proposed distribution.
4. Reconcile the generated Kotlin aggregate with the candidate runtime inventory;
   bind final artifacts and revalidate the compressed CLiteRT pin during their
   preparation.
5. Keep Apple platform/PCC service terms and entitlement gates separate from the
   project's Apache source license.

This inventory does not cover Android/JVM transitive artifacts, build tools,
vulnerability status, export controls or every possible downstream application.
