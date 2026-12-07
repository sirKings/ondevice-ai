#!/usr/bin/env python3
"""Explicitly prepare the fixed larger LiteRT model; standard library, no ZIP or inference."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request


HERE = Path(__file__).resolve().parent
LOCK = HERE / "qwen2.5-1.5b-int8.lock.json"
MODEL_ID = "qwen2.5-1.5b-int8"
CHUNK_BYTES = 1024 * 1024
MAX_LOCK_BYTES = 32_768
MAX_MODEL_BYTES = 2 * 1024 * 1024 * 1024
MAX_METADATA_BYTES = 128 * 1024
PROFILE = {
    "schemaVersion": 1,
    "id": MODEL_ID,
    "displayName": "Qwen2.5-1.5B-Instruct (LiteRT-LM INT8)",
    "license": "Apache-2.0",
    "parameterCount": 1_540_000_000,
    "format": "litertlm",
}
RUNTIME = {
    "name": "LiteRT-LM", "version": "0.20.0", "backend": "CPU",
    "contextWindowTokens": 2048, "artifactContextWindowTokens": 4096,
    "maxOutputTokens": 64, "estimatedResidentBytes": 4_294_967_296,
    "resourceBudgetBytes": 4_294_967_296,
}
CONVERSION = ("litert-community/Qwen2.5-1.5B-Instruct", "60257f9f1d00ca1f24cc5ce3b829b4139be1ca2b")
UPSTREAM = ("Qwen/Qwen2.5-1.5B-Instruct", "989aa7980e4cf806f80c7fef2b1adb7bc71aa306")
SOURCES = {
    "model.litertlm": ("model", *CONVERSION, "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm"),
    "conversion-card.md": ("conversion_model_card", *CONVERSION, "README.md"),
    "upstream-card.md": ("upstream_model_card", *UPSTREAM, "README.md"),
    "LICENSE": ("license", *UPSTREAM, "LICENSE"),
}


class PreparationError(ValueError):
    """Safe failure without model contents, credentials, or local paths."""


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise PreparationError("Duplicate lock key")
        result[key] = value
    return result


def _invalid_constant(_):
    raise PreparationError("Non-finite lock value")


def _no_symlinks(path):
    for entry in [path, *path.parents]:
        if entry.is_symlink():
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


def load_lock(path=LOCK):
    """Read the closed model/profile schema. CLI callers cannot supply another lock."""
    try:
        path = Path(os.path.abspath(path))
        _no_symlinks(path)
        with path.open("rb") as source:
            raw = source.read(MAX_LOCK_BYTES + 1)
        if len(raw) > MAX_LOCK_BYTES:
            raise PreparationError("Model lock exceeds its supported size")
        lock = json.loads(raw, object_pairs_hook=_unique_object, parse_constant=_invalid_constant)
    except (OSError, UnicodeError, json.JSONDecodeError, RecursionError):
        raise PreparationError("Could not read model lock") from None
    if not isinstance(lock, dict) or set(lock) != {*PROFILE, "runtime", "assets"}:
        raise PreparationError("Unsupported model lock schema")
    if any(type(lock[key]) is not type(value) or lock[key] != value for key, value in PROFILE.items()):
        raise PreparationError("Unsupported larger-model profile")
    runtime = lock["runtime"]
    if (not isinstance(runtime, dict) or set(runtime) != set(RUNTIME)
            or any(type(runtime[key]) is not type(value) or runtime[key] != value for key, value in RUNTIME.items())):
        raise PreparationError("Unsupported larger-model runtime")
    assets = lock["assets"]
    if not isinstance(assets, list) or len(assets) != len(SOURCES):
        raise PreparationError("Unsupported larger-model inventory")
    seen = set()
    for asset in assets:
        if not isinstance(asset, dict) or set(asset) != {"path", "role", "repository", "revision", "sourcePath", "sizeBytes", "sha256"}:
            raise PreparationError("Unsupported larger-model asset")
        name = asset["path"]
        if not isinstance(name, str) or name not in SOURCES or name in seen:
            raise PreparationError("Unsupported model path or duplicate asset")
        seen.add(name)
        if tuple(asset[key] for key in ("role", "repository", "revision", "sourcePath")) != SOURCES[name]:
            raise PreparationError("Unsupported pinned model source")
        size = asset["sizeBytes"]
        maximum = MAX_MODEL_BYTES if name == "model.litertlm" else MAX_METADATA_BYTES
        if type(size) is not int or not 1 <= size <= maximum:
            raise PreparationError("Unsupported pinned model size")
        if not isinstance(asset["sha256"], str) or not re.fullmatch(r"[0-9a-f]{64}", asset["sha256"]):
            raise PreparationError("Invalid model checksum")
    return lock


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


def _require_https(url):
    try:
        parsed = urllib.parse.urlsplit(url)
    except ValueError:
        raise PreparationError("Model source must use HTTPS") from None
    if parsed.scheme != "https" or not parsed.netloc:
        raise PreparationError("Model source must use HTTPS")


class _HttpsRedirects(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        _require_https(new_url)
        return super().redirect_request(request, response, code, message, headers, new_url)


def _open_https(url, timeout):
    _require_https(url)
    return urllib.request.build_opener(_HttpsRedirects()).open(url, timeout=timeout)


def prepare(lock_path=LOCK, output=HERE / "build/assets", source_dir=None, opener=_open_https):
    """Reverify cached files; explicitly fetch/copy missing files and publish atomically per asset.

    The Python lock_path seam permits offline test fixtures with the same closed schema.
    Production CLI use always reads the fixed checked-in lock. No graph is executed.
    """
    lock = load_lock(lock_path)
    try:
        cache = _root(output, create=True)
        destination = _root(cache / lock["id"], create=True)
        source = _root(source_dir) if source_dir is not None else None
        for asset in lock["assets"]:
            path = destination / asset["path"]
            _no_symlinks(path)
            if _cached(path, asset):
                continue
            temporary = None
            try:
                with tempfile.NamedTemporaryFile(mode="wb", dir=destination, prefix=".verified-", delete=False) as target:
                    temporary = Path(target.name)
                    if source is not None:
                        candidate = source / asset["path"]
                        _no_symlinks(candidate)
                        if not candidate.is_file():
                            raise PreparationError("Source model asset must be a regular file")
                        with candidate.open("rb") as reader:
                            _verified(reader, asset, target)
                    else:
                        url = f"https://huggingface.co/{asset['repository']}/resolve/{asset['revision']}/{asset['sourcePath']}"
                        with opener(url, timeout=120) as response:
                            _require_https(response.geturl())
                            if response.getcode() != 200:
                                raise PreparationError("Model response must be a complete HTTPS download")
                            _verified(response, asset, target)
                    target.flush()
                    os.fsync(target.fileno())
                _no_symlinks(path)
                temporary.replace(path)
            finally:
                if temporary is not None:
                    temporary.unlink(missing_ok=True)
    except (OSError, urllib.error.URLError):
        raise PreparationError("Could not prepare the pinned larger model") from None
    return destination


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source-dir", type=Path, help="Verify and copy local files instead of downloading")
    parser.add_argument("--output", type=Path, default=HERE / "build/assets", help="Cache root; the fixed model ID is appended")
    args = parser.parse_args(argv)
    try:
        prepare(output=args.output, source_dir=args.source_dir)
    except PreparationError as failure:
        sys.exit(str(failure))
    print("Prepared four verified larger-model assets; no inference was executed")


if __name__ == "__main__":
    main()
