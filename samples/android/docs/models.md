# Android model setup and local workflows

All commands below run from the repository root. This is the SDK source example;
for installation in your own application, use the [published Android quick start](../../../docs/getting-started/android.md).

## Explore the advanced examples

Choose **Advanced examples** from the basic screen to open
[AdvancedExamplesActivity](../app/src/main/kotlin/dev/ondevice/ai/sample/AdvancedExamplesActivity.kt).
This screen keeps the three-tab lab and its app controller. Its SDK workflows
remain instance-owned and demonstrate the more configurable `HybridAi`, sessions,
structured generation, and retrieval APIs alongside the simple global entry point.

**Chat** starts in **Scripted demo**. Send a short message, stop a stream, create
a typed study card, or compress older turns after building a conversation. Demo
responses are fixed and explicitly labelled; they are useful for learning the
flow and checking UI behavior. Each text backend has its own saved conversation.

For real text generation, choose **Android system model** or **Imported LiteRT
model**. Only the selected provider is registered for each operation. Requests
use the SDK's `localOnly()` policy; a failed real provider does not switch to the
scripted provider. These advanced workflows register no cloud provider and do
not share the launcher's Gemini registration. No Apple Private Cloud Compute
route is configured in this sample.

**Knowledge** saves local notes and offers four idempotent example notes. Import
the model pack, load the search model, add examples, and select **Index notes**.
Try searching for `How can I repair a flat bicycle tire with a pump?`. Search
runs local MiniLM embeddings and SQLite cosine ranking. **Answer from notes**
also needs a loaded real text model or an available system model to generate a
real answer. The scripted backend keeps its fixed response when selected.
Listed passages show context supplied to generation; they do not certify every
claim in the answer.

**Models** exposes system availability, the explicit system download action,
verified model import, individual text/search loads, and unloading. Availability
is reported from the actual system API and may be unavailable on a supported
Android version. Checking status does not request a model download. The system
download button explicitly asks the OS-managed service to download a model;
eligibility and completion remain controlled by that service.

The imported search profile currently accepts ASCII text only. The example
limits notes to 32 entries, 100-character titles, and 4,096-character bodies,
with a 512 KiB serialized notebook cap. Rejected saves preserve existing notes.
The small-model profile uses a 2,048-token context, requests at most 128 output
tokens, and uses conservative 128-code-point retrieval chunks with 16-code-point
overlap. LiteRT currently uses a conservative rendered UTF-8 byte estimate for
token admission, so usable prompt space can be smaller than the nominal context.
Keep prompts short. A successful structured response or completed RAG
stream establishes format and lifecycle behavior; model factual accuracy needs
separate evaluation.


## Optional verified model pack

Ordinary app builds, unit tests, and scripted UI tests do not download or bundle
model weights. The main APK contains a trusted
[model catalog](../app/src/main/assets/model-catalog.json). Run the host preparation
tool explicitly to download the pinned files and produce an approximately
223 MiB pack (233,467,647 bytes of assets):

```sh
python3 samples/android/prepare_demo_pack.py
```

The standard-library-only tool follows HTTPS redirects, uses full immutable
repository revisions, bounds file reads, and checks every size and SHA-256.
Verified files are cached under `samples/android/build/assets`; repeated runs
verify and reuse the cache. It atomically writes a deterministic, uncompressed
ZIP at `samples/android/build/demo-models-v1.zip`. Both directories are ignored
by Git. The ZIP contains exactly:

```text
text/model.litertlm
text/MODEL_CARD.md
search/model.onnx
search/vocab.txt
search/MODEL_CARD.md
```

To prepare without network access, supply an existing directory with those same
relative names. Files still undergo the full pinned checks:

```sh
python3 samples/android/prepare_demo_pack.py \
  --source-dir /absolute/path/to/model-pack-files
```

The catalog pins these upstream Apache-2.0 model profiles and preserves their
model cards:

- [SmolLM2-135M-Instruct LiteRT conversion](https://huggingface.co/litert-community/SmolLM2-135M-Instruct/tree/f7e76881373410af03873a1d92e939495ba98f7b),
  revision `f7e76881373410af03873a1d92e939495ba98f7b`, for LiteRT-LM 0.20.0.
  Model card: 1,095 bytes, SHA-256
  `d6ea9850215b2af2856c65050c5bb37dba69d98f21f4a64e6e66c1586345d35c`.
- [all-MiniLM-L6-v2](https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/tree/1110a243fdf4706b3f48f1d95db1a4f5529b4d41),
  revision `1110a243fdf4706b3f48f1d95db1a4f5529b4d41`, for ONNX Runtime 1.24.3.
  The search profile has 384 dimensions, a 30,522-entry WordPiece vocabulary,
  and a maximum sequence of 256 tokens. Model card: 10,502 bytes, SHA-256
  `dcd602d2fd35c203a247304a06fec6654a12f7941b739f9221a064fe8dc3b7f0`.

Complete model/vocabulary checksums and source paths are in the catalog. Review
the included model cards and upstream terms when redistributing weights.

Transfer the ZIP to a location available in the phone's document picker. In
**Models**, choose **Import demo pack** and select it. Import unloads existing
native models, validates the archive's bounded closed inventory, and stages and
hashes every file before publication. The imported ZIP cannot change the trusted
catalog or execution profile. File verification runs again before native model
loading. Invalid archives leave previously verified installed files intact.

Import needs temporary room for the archive and extracted files, approximately
467 MB, in addition to any previously installed pack. A privately staged inbox
archive adds another approximately 233 MB until import succeeds. Imported files
remain private to that app ID. Load the text/search models explicitly after
import; importing alone does not start inference.

For a development device, the helper can instead install/update the demo and
stage the verified ZIP in its private import inbox:

```sh
python3 samples/android/sample_device.py --serial DEVICE_SERIAL install \
  --model-pack samples/android/build/demo-models-v1.zip
```

The helper verifies the pinned ZIP before transfer and its SHA-256 after staging.
Choose **Import prepared inbox pack** in **Models**, then load the desired model. The ZIP
is removed from the inbox only after successful import. This route uses `run-as`
against the debug application, so no broad external-storage access is needed.
