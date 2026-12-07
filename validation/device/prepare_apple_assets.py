#!/usr/bin/env python3
"""Reverify and copy cached Apple acceptance assets offline; never downloads files."""

import argparse
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import sys
import tempfile


HERE = Path(__file__).resolve().parent
REPOSITORY = HERE.parents[1]
DEFAULT_OUTPUT = HERE / "swift/Tests/OnDeviceAIDeviceAcceptanceTests/build/Assets"


def _helper(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


EMBEDDINGS = _helper("_device_embedding_assets", REPOSITORY / "validation/embeddings/prepare.py")
SAMPLE = _helper("_device_text_assets", REPOSITORY / "samples/android/prepare_demo_pack.py")


class PreparationError(ValueError):
    """Content-free local asset preparation failure."""


def _metadata(path, limit):
    path = Path(os.path.abspath(path))
    EMBEDDINGS._no_symlinks(path)
    if not path.is_file():
        raise PreparationError("Metadata must be a regular file")
    with path.open("rb") as source:
        raw = source.read(limit + 1)
    if len(raw) > limit:
        raise PreparationError("Metadata exceeds its supported size")
    return raw


def _json(raw):
    def invalid_constant(_):
        raise PreparationError("Metadata contains an unsupported number")
    return json.loads(raw, object_pairs_hook=EMBEDDINGS._unique_object, parse_constant=invalid_constant)


def _pin(raw):
    return {"sizeBytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}


def prepare(text_source=REPOSITORY / "samples/android/build/assets",
            embedding_source=REPOSITORY / "validation/embeddings/build/assets", output=DEFAULT_OUTPUT,
            catalog_path=REPOSITORY / "samples/android/app/src/main/assets/model-catalog.json",
            lock_path=REPOSITORY / "validation/embeddings/assets.lock.json",
            corpus_path=REPOSITORY / "validation/embeddings/corpus.json",
            reference_path=REPOSITORY / "validation/embeddings/reference.json"):
    """Stage all verified inputs before atomic per-file publication; no network operation exists."""
    try:
        sources = (EMBEDDINGS._root(text_source), EMBEDDINGS._root(embedding_source))
        metadata = {
            "model-catalog.json": _metadata(catalog_path, 16_384),
            "assets.lock.json": _metadata(lock_path, 65_536),
            "corpus.json": _metadata(corpus_path, 1_048_576),
            "reference.json": _metadata(reference_path, 1_048_576),
        }
        catalog = SAMPLE.load_catalog(catalog_path)
        lock = EMBEDDINGS.load_lock(lock_path)
        corpus, reference = _json(metadata["corpus.json"]), _json(metadata["reference.json"])
        assets = {item["path"]: item for item in lock["files"]}
        sample_assets = {item["entry"]: item for item in catalog["assets"]}
        model = reference.get("model", {}) if isinstance(reference, dict) else {}
        expected = {"repository": lock["repository"], "revision": lock["revision"],
                    "graphSha256": assets["onnx/model.onnx"]["sha256"],
                    "vocabularySha256": assets["vocab.txt"]["sha256"],
                    "dimensions": catalog["search"]["dimensions"],
                    "maxSequenceTokens": catalog["search"]["maxTokens"]}
        if (not isinstance(corpus, dict) or type(corpus.get("schemaVersion")) is not int
                or corpus["schemaVersion"] != 1 or not isinstance(reference, dict)
                or type(reference.get("schemaVersion")) is not int or reference["schemaVersion"] != 1
                or reference.get("corpusSha256") != hashlib.sha256(metadata["corpus.json"]).hexdigest()
                or any(type(model.get(key)) is not type(value) or model.get(key) != value for key, value in expected.items())
                or sample_assets["search/model.onnx"]["sha256"] != expected["graphSha256"]
                or sample_assets["search/vocab.txt"]["sha256"] != expected["vocabularySha256"]
                or sample_assets["search/model.onnx"]["revision"] != lock["revision"]):
            raise PreparationError("Model, corpus and reference identities differ")
        # Captured metadata must agree with the existing validators' parsed values.
        if _json(metadata["model-catalog.json"]) != catalog or _json(metadata["assets.lock.json"]) != lock:
            raise PreparationError("Metadata changed during verification")
        files = [(sources[0] / name, name, sample_assets[name])
                 for name in ("text/model.litertlm", "text/MODEL_CARD.md")]
        files += [(sources[1] / item["path"], item["path"], item) for item in lock["files"]]
        destination = Path(os.path.abspath(output))
        EMBEDDINGS._no_symlinks(destination)
        if destination.exists() and not destination.is_dir():
            raise PreparationError("Asset output must be a directory")
        names = [name for _, name, _ in files] + list(metadata)
        for source, _, _ in files:
            EMBEDDINGS._no_symlinks(source)
            if not source.is_file():
                raise PreparationError("Cached asset must be a regular file")
        for name in names:
            target = destination / name
            EMBEDDINGS._no_symlinks(target)
            if target.exists() and not target.is_file():
                raise PreparationError("Asset output must contain regular files")
        destination.parent.mkdir(parents=True, exist_ok=True)
        EMBEDDINGS._no_symlinks(destination.parent)
        with tempfile.TemporaryDirectory(dir=destination.parent, prefix=".apple-assets-") as temporary:
            staging = Path(temporary)
            for source, name, item in files:
                target = staging / name
                target.parent.mkdir(parents=True, exist_ok=True)
                with source.open("rb") as reader, target.open("wb") as writer:
                    EMBEDDINGS._verified(reader, item, writer)
                    writer.flush()
                    os.fsync(writer.fileno())
            for name, raw in metadata.items():
                with (staging / name).open("wb") as writer:
                    EMBEDDINGS._verified(io.BytesIO(raw), _pin(raw), writer)
                    writer.flush()
                    os.fsync(writer.fileno())
            # Invalid source bytes never reach the existing output, even for a later file.
            for name in names:
                EMBEDDINGS._no_symlinks(destination / name)
            destination.mkdir(parents=True, exist_ok=True)
            for name in names:
                target = destination / name
                target.parent.mkdir(parents=True, exist_ok=True)
                EMBEDDINGS._no_symlinks(target)
                (staging / name).replace(target)
        return names
    except (SAMPLE.PreparationError, EMBEDDINGS.PreparationError) as failure:
        raise PreparationError(str(failure)) from None
    except (OSError, UnicodeError, json.JSONDecodeError, KeyError, TypeError, AttributeError):
        raise PreparationError("Could not prepare local Apple acceptance assets") from None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--text-source", type=Path, default=REPOSITORY / "samples/android/build/assets")
    parser.add_argument("--embedding-source", type=Path, default=REPOSITORY / "validation/embeddings/build/assets")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    args = parser.parse_args(argv)
    try:
        names = prepare(args.text_source, args.embedding_source, args.output)
    except PreparationError as failure:
        parser.exit(1, str(failure) + "\n")
    print(f"Prepared {len(names)} reverified local Apple acceptance assets; no downloads")
    return 0


if __name__ == "__main__":
    sys.exit(main())
