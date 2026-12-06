#!/usr/bin/env python3
"""Independent, opt-in Rust-tokenizer/Python-ORT compatibility reference."""
import argparse
import hashlib
import importlib.metadata
import json
import math
import os
from pathlib import Path
import platform
import re

VERSIONS = {"onnxruntime": "1.24.3", "tokenizers": "0.23.3", "numpy": "2.2.6"}
POOLING = "masked-mean-double-l2-v1"
TOLERANCE = 1e-4


def sha256(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def read_corpus(path):
    corpus = json.loads(path.read_text(encoding="utf-8"))
    if corpus.get("schemaVersion") != 1 or not isinstance(corpus.get("cases"), list):
        raise ValueError("Unsupported corpus schema")
    cases = corpus["cases"]
    if not 1 <= len(cases) <= 64:
        raise ValueError("Corpus size is outside the validation envelope")
    identifiers = set()
    for case in cases:
        identifier = case.get("id", "")
        text = case.get("text")
        if not isinstance(identifier, str) or not re.fullmatch(r"[a-z0-9-]{1,64}", identifier) or identifier in identifiers:
            raise ValueError("Corpus identifiers must be unique safe names")
        identifiers.add(identifier)
        if case.get("role") not in {"document", "query", "probe"}:
            raise ValueError("Unsupported corpus role")
        if not isinstance(text, str) or not text.strip() or len(text) > 8192:
            raise ValueError("Corpus text exceeds the validation envelope")
        if any(char not in "\t\r\n" and not " " <= char <= "~" for char in text):
            raise ValueError("Corpus exceeds the ASCII profile")
        if any(token in text for token in ("[PAD]", "[UNK]", "[CLS]", "[SEP]", "[MASK]")):
            raise ValueError("Upstream AddedToken recognition is outside this parity profile")
    documents = {case["id"] for case in cases if case["role"] == "document"}
    queries = [case for case in cases if case["role"] == "query"]
    if not documents or not queries:
        raise ValueError("Corpus requires documents and retrieval queries")
    for case in cases:
        if case["role"] == "query":
            if case.get("expectedDocumentId") not in documents:
                raise ValueError("Query target must identify a corpus document")
        elif "expectedDocumentId" in case:
            raise ValueError("Only queries may specify a retrieval target")
    return cases


def compare_vectors(actual, expected, tolerance=TOLERANCE):
    if len(actual) != 384 or len(expected) != 384:
        raise ValueError("Unexpected reference dimension")
    if not all(math.isfinite(value) for value in actual + expected):
        raise ValueError("Reference vector contains nonfinite values")
    error = max(abs(a - b) for a, b in zip(actual, expected))
    left = math.sqrt(sum(value * value for value in actual))
    right = math.sqrt(sum(value * value for value in expected))
    if abs(left - 1) > 1e-5 or abs(right - 1) > 1e-5:
        raise ValueError("Reference vectors must have unit norm")
    cosine = sum(a * b for a, b in zip(actual, expected)) / (left * right)
    if error > tolerance or cosine < 0.99999:
        raise ValueError("Reference numerical tolerance exceeded")
    return error


def validate_retrieval(cases):
    documents = [case for case in cases if case["role"] == "document"]
    count = 0
    for query in (case for case in cases if case["role"] == "query"):
        ranked = sorted(documents, key=lambda doc: (-sum(a * b for a, b in zip(query["embedding"], doc["embedding"])), doc["id"]))
        if ranked[0]["id"] != query["expectedDocumentId"]:
            raise ValueError("Synthetic retrieval regression: " + query["id"])
        count += 1
    return count


def generate(root, assets):
    # No Hub clients, remote code, automatic model acquisition, or cloud inference.
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["HF_HUB_DISABLE_TELEMETRY"] = "1"
    for package, version in VERSIONS.items():
        if importlib.metadata.version(package) != version:
            raise ValueError("Reference package version mismatch: " + package)
    import numpy as np
    import onnxruntime as ort
    from tokenizers import Tokenizer
    from prepare import load_lock

    lock = load_lock(root / "assets.lock.json")
    for entry in lock["files"]:
        path = assets / entry["path"]
        if path.stat().st_size != entry["sizeBytes"] or sha256(path) != entry["sha256"]:
            raise ValueError("Pinned asset mismatch: " + entry["path"])
    config = json.loads((assets / "sentence_bert_config.json").read_text())
    pooling = json.loads((assets / "1_Pooling/config.json").read_text())
    if config["max_seq_length"] != 256 or not pooling["pooling_mode_mean_tokens"] or pooling["pooling_mode_cls_token"] or pooling["pooling_mode_max_tokens"]:
        raise ValueError("Unexpected upstream pooling or sequence profile")
    entries = {item["path"]: item for item in lock["files"]}
    tokenizer = Tokenizer.from_file(str(assets / "tokenizer.json"))
    tokenizer.no_truncation()
    tokenizer.no_padding()
    ort.disable_telemetry_events()
    options = ort.SessionOptions()
    options.log_severity_level = 4
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
    session = ort.InferenceSession(str(assets / "onnx/model.onnx"), options, providers=["CPUExecutionProvider"])
    if session.get_providers() != ["CPUExecutionProvider"]:
        raise ValueError("Reference must execute on the CPU provider only")
    if {item.name for item in session.get_inputs()} != {"input_ids", "attention_mask", "token_type_ids"}:
        raise ValueError("Unexpected native input contract")
    output = next(item for item in session.get_outputs() if item.name == "last_hidden_state")
    if output.type != "tensor(float)" or len(output.shape) != 3 or output.shape[-1] != 384:
        raise ValueError("Unexpected native output contract")

    def embed(ids, padded):
        active = len(ids)
        mask = [1] * active
        if padded:
            ids = ids + [0] * (256 - active)
            mask += [0] * (256 - active)
        inputs = {"input_ids": np.asarray([ids], dtype=np.int64),
                  "attention_mask": np.asarray([mask], dtype=np.int64),
                  "token_type_ids": np.zeros((1, len(ids)), dtype=np.int64)}
        tokens = session.run(["last_hidden_state"], inputs)[0]
        if tokens.shape != (1, len(ids), 384) or not np.isfinite(tokens).all():
            raise ValueError("Invalid native reference tensor")
        mean = (tokens[0].astype(np.float64) * np.asarray(mask)[:, None]).sum(axis=0) / active
        norm = np.linalg.norm(mean)
        if not np.isfinite(norm) or norm == 0:
            raise ValueError("Invalid reference pooled vector")
        return (mean / norm).astype(np.float32).tolist()

    cases = []
    padding_error = 0.0
    for case in read_corpus(root / "corpus.json"):
        encoded = tokenizer.encode(case["text"])
        ids = encoded.ids
        if len(ids) > 256 or ids[0] != 101 or ids[-1] != 102 or any(encoded.type_ids) or not all(encoded.attention_mask):
            raise ValueError("Case exceeds the single-sentence profile: " + case["id"])
        vector = embed(ids, False)
        padding_error = max(padding_error, compare_vectors(embed(ids, True), vector))
        cases.append({**case, "inputIds": ids, "embedding": vector})
    retrieval_count = validate_retrieval(cases)
    result = {"schemaVersion": 1,
              "model": {"repository": lock["repository"], "revision": lock["revision"],
                        "graphSha256": entries["onnx/model.onnx"]["sha256"],
                        "vocabularySha256": entries["vocab.txt"]["sha256"],
                        "dimensions": 384, "maxSequenceTokens": 256},
              "reference": {"onnxRuntime": VERSIONS["onnxruntime"], "tokenizers": VERSIONS["tokenizers"],
                            "numpy": VERSIONS["numpy"], "pooling": POOLING,
                            "executionProvider": "CPUExecutionProvider", "intraOpThreads": 1, "interOpThreads": 1,
                            "platform": {"system": platform.system(), "release": platform.release(), "architecture": platform.machine()},
                            "maximumPaddingAbsoluteError": padding_error},
              "corpusSha256": sha256(root / "corpus.json"), "cases": cases}
    print(f"Reference generated: {len(cases)} cases; {retrieval_count} synthetic retrieval checks; padding error {padding_error:.3g}")
    return result


def compare_reference(actual, expected):
    if expected.get("schemaVersion") != 1 or actual["model"] != expected.get("model") or actual["corpusSha256"] != expected.get("corpusSha256"):
        raise ValueError("Reference provenance mismatch")
    for key in ("onnxRuntime", "tokenizers", "numpy", "pooling", "executionProvider", "intraOpThreads", "interOpThreads"):
        if actual["reference"][key] != expected.get("reference", {}).get(key):
            raise ValueError("Reference execution profile mismatch")
    if len(actual["cases"]) != len(expected.get("cases", [])):
        raise ValueError("Reference case count mismatch")
    error = 0.0
    for left, right in zip(actual["cases"], expected["cases"]):
        if {key: value for key, value in left.items() if key != "embedding"} != {key: value for key, value in right.items() if key != "embedding"}:
            raise ValueError("Reference token or corpus mismatch")
        error = max(error, compare_vectors(left["embedding"], right["embedding"]))
    return error


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--assets", type=Path)
    parser.add_argument("--write", action="store_true", help="Explicitly replace the checked-in reference fixture")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent
    result = generate(root, args.assets or root / "build/assets")
    target = root / "reference.json"
    if args.write:
        target.write_text(json.dumps(result, indent=2, allow_nan=False) + "\n", encoding="utf-8")
        print("Wrote reference.json")
    else:
        error = compare_reference(result, json.loads(target.read_text(encoding="utf-8")))
        print(f"Checked reference.json; maximum absolute error {error:.3g}")


if __name__ == "__main__":
    main()
