#!/usr/bin/env python3
"""Verify and prepare opt-in model-validation assets; no third-party dependencies."""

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


HERE = Path(__file__).resolve().parent
REPOSITORY = "sentence-transformers/all-MiniLM-L6-v2"
REQUIRED_FILES = {
    "onnx/model.onnx", "vocab.txt", "tokenizer.json", "tokenizer_config.json",
    "special_tokens_map.json", "config.json", "sentence_bert_config.json",
    "1_Pooling/config.json", "README.md",
}
MAX_FILE_BYTES = 100 * 1024 * 1024
MAX_TOTAL_BYTES = 110 * 1024 * 1024
CHUNK_BYTES = 1024 * 1024


class PreparationError(ValueError):
    """Safe, content-free preparation failure."""


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise PreparationError("Duplicate lock key")
        result[key] = value
    return result


def _safe_relative(value):
    if not isinstance(value, str) or not value or len(value) > 128:
        raise PreparationError("Invalid asset path")
    path = PurePosixPath(value)
    if path.is_absolute() or str(path) != value:
        raise PreparationError("Invalid asset path")
    if any(
        part in {".", ".."} or not re.fullmatch(r"[A-Za-z0-9_.-]+", part)
        for part in path.parts
    ):
        raise PreparationError("Invalid asset path")
    return value


def load_lock(path=HERE / "assets.lock.json"):
    """Read the bounded, closed lock schema without trusting asset URLs from JSON."""
    try:
        with Path(path).open("rb") as handle:
            raw = handle.read(65537)
        if len(raw) > 65536:
            raise PreparationError("Lock exceeds its supported size")
        value = json.loads(raw, object_pairs_hook=_unique_object)
    except (OSError, UnicodeError, json.JSONDecodeError):
        raise PreparationError("Could not read asset lock") from None
    fields = {"schemaVersion", "repository", "revision", "license", "files"}
    if not isinstance(value, dict) or set(value) != fields:
        raise PreparationError("Unsupported asset lock schema")
    if type(value["schemaVersion"]) is not int or value["schemaVersion"] != 1:
        raise PreparationError("Unsupported asset lock version")
    if value["repository"] != REPOSITORY or value["license"] != "Apache-2.0":
        raise PreparationError("Unsupported model repository or license")
    if not isinstance(value["revision"], str) or not re.fullmatch(
        r"[0-9a-f]{40}", value["revision"]
    ):
        raise PreparationError("Model revision must be an immutable commit")
    files = value["files"]
    if not isinstance(files, list) or len(files) != len(REQUIRED_FILES):
        raise PreparationError("Unsupported asset inventory")
    seen = set()
    total = 0
    for item in files:
        if not isinstance(item, dict) or set(item) != {"path", "sizeBytes", "sha256"}:
            raise PreparationError("Unsupported asset entry")
        name = _safe_relative(item["path"])
        if name in seen:
            raise PreparationError("Duplicate asset path")
        seen.add(name)
        size = item["sizeBytes"]
        if type(size) is not int or not 1 <= size <= MAX_FILE_BYTES:
            raise PreparationError("Unsupported asset size")
        total += size
        digest = item["sha256"]
        if not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest):
            raise PreparationError("Invalid asset digest")
    if seen != REQUIRED_FILES or total > MAX_TOTAL_BYTES:
        raise PreparationError("Unsupported asset inventory")
    return value


def _no_symlinks(path):
    for entry in [path, *path.parents]:
        if entry.is_symlink():
            raise PreparationError("Asset paths must not traverse symlinks")


def _root(path, create=False):
    result = Path(os.path.abspath(path))
    _no_symlinks(result)
    if create:
        result.mkdir(parents=True, exist_ok=True)
        _no_symlinks(result)
    if not result.is_dir():
        raise PreparationError("Asset root must be a directory")
    return result


def _verified(stream, item, destination=None):
    digest = hashlib.sha256()
    remaining = item["sizeBytes"]
    while True:
        chunk = stream.read(min(CHUNK_BYTES, remaining + 1))
        if not chunk:
            break
        if len(chunk) > remaining:
            raise PreparationError("Asset exceeds its pinned size")
        remaining -= len(chunk)
        digest.update(chunk)
        if destination is not None:
            destination.write(chunk)
    if remaining or digest.hexdigest() != item["sha256"]:
        raise PreparationError("Asset size or checksum mismatch")


def _cached(path, item):
    _no_symlinks(path)
    if not path.exists():
        return False
    if not path.is_file():
        raise PreparationError("Asset destination must be a regular file")
    if path.stat().st_size != item["sizeBytes"]:
        return False
    try:
        with path.open("rb") as handle:
            _verified(handle, item)
        return True
    except PreparationError:
        return False


class _HttpsRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        if urllib.parse.urlsplit(new_url).scheme != "https":
            raise PreparationError("Asset redirect must use HTTPS")
        return super().redirect_request(request, response, code, message, headers, new_url)


def _open_https(url, timeout):
    return urllib.request.build_opener(_HttpsRedirects()).open(url, timeout=timeout)


def prepare(
    lock_path=HERE / "assets.lock.json",
    output=HERE / "build/assets",
    source_dir=None,
    opener=_open_https,
):
    """Install only verified files, atomically per asset, and reuse verified cached files."""
    lock = load_lock(lock_path)
    try:
        destination = _root(output, create=True)
        source = _root(source_dir) if source_dir is not None else None
        for item in lock["files"]:
            path = destination.joinpath(*PurePosixPath(item["path"]).parts)
            _no_symlinks(path)
            if _cached(path, item):
                continue
            path.parent.mkdir(parents=True, exist_ok=True)
            _no_symlinks(path)
            temporary = None
            try:
                with tempfile.NamedTemporaryFile(
                    mode="wb", dir=path.parent, prefix=".verified-", delete=False
                ) as target:
                    temporary = Path(target.name)
                    if source is not None:
                        candidate = source.joinpath(*PurePosixPath(item["path"]).parts)
                        _no_symlinks(candidate)
                        if not candidate.is_file():
                            raise PreparationError("Source asset must be a regular file")
                        with candidate.open("rb") as handle:
                            _verified(handle, item, target)
                    else:
                        url = (
                            f"https://huggingface.co/{lock['repository']}/resolve/"
                            f"{lock['revision']}/{item['path']}"
                        )
                        with opener(url, timeout=120) as response:
                            if urllib.parse.urlsplit(response.geturl()).scheme != "https":
                                raise PreparationError("Asset response must use HTTPS")
                            _verified(response, item, target)
                    target.flush()
                    os.fsync(target.fileno())
                _no_symlinks(path)
                temporary.replace(path)
            finally:
                if temporary is not None:
                    temporary.unlink(missing_ok=True)
    except (OSError, urllib.error.URLError):
        raise PreparationError("Could not prepare pinned assets") from None
    return [item["path"] for item in lock["files"]]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--source-dir",
        type=Path,
        help="Verify and copy an existing tree instead of downloading",
    )
    parser.add_argument("--output", type=Path, default=HERE / "build/assets")
    args = parser.parse_args()
    try:
        names = prepare(output=args.output, source_dir=args.source_dir)
    except PreparationError as failure:
        sys.exit(str(failure))
    print(f"Prepared {len(names)} verified embedding-validation assets")


if __name__ == "__main__":
    main()
