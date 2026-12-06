#!/usr/bin/env python3
"""Explicitly prepare the sample's verified local model ZIP; standard library only."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile


HERE = Path(__file__).resolve().parent
CATALOG = HERE / "app/src/main/assets/model-catalog.json"
CHUNK_BYTES = 1024 * 1024
MAX_FILE_BYTES = 160 * 1024 * 1024
MAX_TOTAL_BYTES = 250 * 1024 * 1024
EXPECTED_SOURCES = {
    "text/model.litertlm": ("litert-community/SmolLM2-135M-Instruct", "f7e76881373410af03873a1d92e939495ba98f7b", "SmolLM2_135M_Instruct.litertlm"),
    "text/MODEL_CARD.md": ("litert-community/SmolLM2-135M-Instruct", "f7e76881373410af03873a1d92e939495ba98f7b", "README.md"),
    "search/model.onnx": ("sentence-transformers/all-MiniLM-L6-v2", "1110a243fdf4706b3f48f1d95db1a4f5529b4d41", "onnx/model.onnx"),
    "search/vocab.txt": ("sentence-transformers/all-MiniLM-L6-v2", "1110a243fdf4706b3f48f1d95db1a4f5529b4d41", "vocab.txt"),
    "search/MODEL_CARD.md": ("sentence-transformers/all-MiniLM-L6-v2", "1110a243fdf4706b3f48f1d95db1a4f5529b4d41", "README.md"),
}
TEXT_PROFILE = {
    "asset": "text/model.litertlm", "contextTokens": 2048, "maxOutputTokens": 128,
    "residentBytes": 536870912, "runtimeVersion": "0.20.0", "license": "Apache-2.0",
}
SEARCH_PROFILE = {
    "graph": "search/model.onnx", "vocabulary": "search/vocab.txt", "dimensions": 384,
    "vocabularySize": 30522, "maxTokens": 256, "residentBytes": 268435456,
    "runtimeVersion": "1.24.3", "license": "Apache-2.0",
}


class PreparationError(ValueError):
    """Safe preparation failure without model bytes, credentials, or local paths."""


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise PreparationError("Duplicate catalog key")
        result[key] = value
    return result


def _safe_relative(value):
    if not isinstance(value, str) or not 1 <= len(value) <= 128:
        raise PreparationError("Invalid model path")
    path = PurePosixPath(value)
    if str(path) != value or path.is_absolute() or any(
        part in {".", ".."} or not re.fullmatch(r"[A-Za-z0-9_.-]+", part)
        for part in path.parts
    ):
        raise PreparationError("Invalid model path")
    return value


def load_catalog(path=CATALOG):
    """Read the closed application catalog; the imported ZIP cannot replace this catalog."""
    try:
        with Path(path).open("rb") as source:
            raw = source.read(16_385)
        if len(raw) > 16_384:
            raise PreparationError("Catalog exceeds its supported size")
        value = json.loads(raw, object_pairs_hook=_unique_object)
    except (OSError, UnicodeError, json.JSONDecodeError):
        raise PreparationError("Could not read model catalog") from None
    if not isinstance(value, dict) or set(value) != {"formatVersion", "assets", "text", "search"}:
        raise PreparationError("Unsupported model catalog")
    if type(value["formatVersion"]) is not int or value["formatVersion"] != 1:
        raise PreparationError("Unsupported model catalog version")
    for name, expected in (("text", TEXT_PROFILE), ("search", SEARCH_PROFILE)):
        actual = value[name]
        if not isinstance(actual, dict) or set(actual) != set(expected) or any(
            type(actual[key]) is not type(item) or actual[key] != item
            for key, item in expected.items()
        ):
            raise PreparationError("Unsupported sample model profile")
    assets = value["assets"]
    if not isinstance(assets, list) or len(assets) != 5:
        raise PreparationError("Unsupported model inventory")
    seen = set()
    total = 0
    for asset in assets:
        if not isinstance(asset, dict) or set(asset) != {"entry", "sizeBytes", "sha256", "repository", "revision", "sourcePath"}:
            raise PreparationError("Unsupported model asset")
        name = _safe_relative(asset["entry"])
        source_path = _safe_relative(asset["sourcePath"])
        if name in seen or EXPECTED_SOURCES.get(name) != (asset["repository"], asset["revision"], source_path):
            raise PreparationError("Unsupported model source or duplicate entry")
        seen.add(name)
        size = asset["sizeBytes"]
        if type(size) is not int or not 1 <= size <= MAX_FILE_BYTES:
            raise PreparationError("Unsupported model size")
        total += size
        if not isinstance(asset["sha256"], str) or not re.fullmatch(r"[0-9a-f]{64}", asset["sha256"]):
            raise PreparationError("Invalid model checksum")
    if seen != set(EXPECTED_SOURCES) or total > MAX_TOTAL_BYTES:
        raise PreparationError("Unsupported model inventory")
    return value


def _no_symlinks(path):
    for part in [path, *path.parents]:
        if part.is_symlink():
            raise PreparationError("Model paths must not traverse symlinks")


def _root(path, create=False):
    result = Path(os.path.abspath(path))
    _no_symlinks(result)
    if create:
        result.mkdir(parents=True, exist_ok=True)
        _no_symlinks(result)
    if not result.is_dir():
        raise PreparationError("Model root must be a directory")
    return result


def _verified(source, asset, target=None):
    remaining = asset["sizeBytes"]
    digest = hashlib.sha256()
    while True:
        chunk = source.read(min(CHUNK_BYTES, remaining + 1))
        if not chunk:
            break
        if len(chunk) > remaining:
            raise PreparationError("Model asset exceeds its pinned size")
        remaining -= len(chunk)
        digest.update(chunk)
        if target is not None:
            target.write(chunk)
    if remaining or digest.hexdigest() != asset["sha256"]:
        raise PreparationError("Model size or checksum mismatch")


def _cached(path, asset):
    _no_symlinks(path)
    if not path.exists():
        return False
    if not path.is_file():
        raise PreparationError("Model destination must be a regular file")
    if path.stat().st_size != asset["sizeBytes"]:
        return False
    try:
        with path.open("rb") as source:
            _verified(source, asset)
        return True
    except PreparationError:
        return False


class _HttpsRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        if urllib.parse.urlsplit(new_url).scheme != "https":
            raise PreparationError("Model redirect must use HTTPS")
        return super().redirect_request(request, response, code, message, headers, new_url)


def _open_https(url, timeout):
    if urllib.parse.urlsplit(url).scheme != "https":
        raise PreparationError("Model source must use HTTPS")
    return urllib.request.build_opener(_HttpsRedirects()).open(url, timeout=timeout)


def _archive(catalog, cache, output):
    destination = output / "demo-models-v1.zip"
    _no_symlinks(destination)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(dir=output, prefix=".pack-", delete=False) as target:
            temporary = Path(target.name)
        with zipfile.ZipFile(temporary, "w", compression=zipfile.ZIP_STORED) as archive:
            # Sort entries and fix metadata so a verified cache produces identical ZIP bytes.
            for asset in sorted(catalog["assets"], key=lambda item: item["entry"]):
                source = cache / asset["entry"]
                _no_symlinks(source)
                info = zipfile.ZipInfo(asset["entry"], date_time=(1980, 1, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_STORED
                info.create_system = 3
                info.external_attr = 0o100644 << 16
                with source.open("rb") as reader, archive.open(info, "w") as writer:
                    _verified(reader, asset, writer)
        with temporary.open("rb") as ready:
            os.fsync(ready.fileno())
        _no_symlinks(destination)
        temporary.replace(destination)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    return destination


def prepare(catalog_path=CATALOG, output=HERE / "build", source_dir=None, opener=_open_https):
    """Download only on explicit invocation; reuse verified cache and publish ZIP atomically."""
    catalog = load_catalog(catalog_path)
    try:
        destination = _root(output, create=True)
        cache = _root(destination / "assets", create=True)
        source = _root(source_dir) if source_dir is not None else None
        for asset in catalog["assets"]:
            path = cache / asset["entry"]
            _no_symlinks(path)
            if _cached(path, asset):
                continue
            path.parent.mkdir(parents=True, exist_ok=True)
            _no_symlinks(path)
            temporary = None
            try:
                with tempfile.NamedTemporaryFile(mode="wb", dir=path.parent, prefix=".verified-", delete=False) as target:
                    temporary = Path(target.name)
                    if source is not None:
                        candidate = source / asset["entry"]
                        _no_symlinks(candidate)
                        if not candidate.is_file():
                            raise PreparationError("Source model must be a regular file")
                        with candidate.open("rb") as reader:
                            _verified(reader, asset, target)
                    else:
                        url = f"https://huggingface.co/{asset['repository']}/resolve/{asset['revision']}/{asset['sourcePath']}"
                        with opener(url, timeout=120) as response:
                            if urllib.parse.urlsplit(response.geturl()).scheme != "https" or response.getcode() != 200:
                                raise PreparationError("Model response must be a complete HTTPS download")
                            _verified(response, asset, target)
                    target.flush()
                    os.fsync(target.fileno())
                _no_symlinks(path)
                temporary.replace(path)
            finally:
                if temporary is not None:
                    temporary.unlink(missing_ok=True)
        return _archive(catalog, cache, destination)
    except (OSError, urllib.error.URLError, zipfile.BadZipFile):
        raise PreparationError("Could not prepare the pinned model pack") from None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-dir", type=Path, help="Verify an existing tree keyed by ZIP entry names instead of downloading")
    parser.add_argument("--output", type=Path, default=HERE / "build")
    args = parser.parse_args()
    try:
        output = prepare(output=args.output, source_dir=args.source_dir)
    except PreparationError as failure:
        sys.exit(str(failure))
    print(f"Prepared verified model pack: {output}")


if __name__ == "__main__":
    main()
