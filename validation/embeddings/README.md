# Opt-in trained embedding compatibility

This harness pins the official `sentence-transformers/all-MiniLM-L6-v2` FP32 ONNX
export at commit `1110a243fdf4706b3f48f1d95db1a4f5529b4d41`. The upstream
[model card](https://huggingface.co/sentence-transformers/all-MiniLM-L6-v2/blob/1110a243fdf4706b3f48f1d95db1a4f5529b4d41/README.md)
declares Apache-2.0. Its exact card, graph, vocabulary, tokenizer, and configuration
files have size/SHA-256 pins in [assets.lock.json](assets.lock.json). The graph is
90,405,214 bytes; weights and the vocabulary remain ignored local build assets.
No model files are distributed in this repository or downloaded by normal tests.

The selected profile has 384 dimensions, empty query/document prefixes, masked
mean pooling including CLS/SEP, and L2 normalization. The **256 total-token**
limit comes from the sentence embedding configuration. The transformer's 512
position embeddings and tokenizer limit do not increase this profile's limit.
Overflow is rejected without truncation.

## Prepare verified local assets

From the repository root, with Python 3.12:

```sh
python3 validation/embeddings/prepare.py
```

This explicit command downloads only fixed full-commit HTTPS URLs, verifies all
nine assets, and installs each file atomically below `validation/embeddings/build/assets`.
Matching cached files are reverified and reused. To work offline, supply an
existing tree with the same relative filenames:

```sh
python3 validation/embeddings/prepare.py --source-dir /absolute/path/to/model-files
```

Custom paths must be real directories without symlink ancestors. On macOS, use
`/private/tmp` instead of its `/tmp` alias. Preparation performs no inference,
remote code loading, credential handling, or upload. Keep the exact model card
with any separately distributed model assets and review their license obligations.

## Independent reference

The checked-in [reference.json](reference.json) is generated from the authored
[corpus](corpus.json) with Rust Hugging Face Tokenizers 0.23.3, Python ONNX Runtime
1.24.3, and NumPy 2.2.6. The complete binary-wheel dependency graph is pinned by
version and SHA-256; no source package build is required.

```sh
python3 -m venv validation/embeddings/build/venv
validation/embeddings/build/venv/bin/python -m pip install \
  --require-hashes --only-binary=:all: \
  -r validation/embeddings/requirements-reference.txt
validation/embeddings/build/venv/bin/python validation/embeddings/reference.py
```

The reference executes the verified graph locally with only the CPU provider,
one intra-op thread, and one inter-op thread. It disables SDK telemetry and Hub
network access, explicitly disables tokenizer padding/truncation, and implements
Double masked-mean/L2 pooling outside Kotlin. Every case is also evaluated with
explicit padding to 256 tokens. The fixture records package versions, platform,
artifact identity, exact token IDs, normalized vectors, and corpus digest.

The default command checks the committed fixture. Replacing it requires an
explicit `--write` and review of the model, dependencies, tokenizer semantics,
and numerical changes. An upgrade must not simply regenerate away a regression.

There are 14 cases: four synthetic documents, four queries with fixed top results,
and six probes for casing, punctuation, supported whitespace, an unknown long
word, ASCII symbols, and the exact sequence boundary. Numerical acceptance uses
maximum component error `1e-4`, cosine similarity at least `0.99999`, and norm
error at most `1e-5`. These are compatibility regression checks, not a retrieval
quality benchmark or a measured mobile performance envelope.

## Scope and interpretation

The library's current tokenizer rejects non-ASCII input. Its literal special-token
spellings are ordinary punctuation, while the upstream tokenizer recognizes
AddedTokens such as `[CLS]`. These intentional differences are excluded from
reference parity; general Unicode or complete upstream tokenizer parity is not
claimed. Query/document formatting is explicitly empty for this model.

Using the same graph/runtime through independent language bindings establishes
preprocessing, tensor handoff, padding, and pooling compatibility. It does not
independently establish ONNX-versus-PyTorch export correctness, general model
quality, or support for other exports, quantizations, tokenizers, and models.
Physical-device memory, latency, energy, lifecycle, cancellation and sustained
inference remain production acceptance requirements.

The offline preparation/reference gates run without third-party Python packages:

```sh
python3 -m unittest discover -s validation/embeddings -p 'test_*.py'
```
