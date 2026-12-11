#!/usr/bin/env python3
"""Prepare the pinned native CPU bundle for maintainers/CI, never app consumers."""

import argparse
import ctypes
import errno
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import struct
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile


HERE = Path(__file__).resolve().parent
REPOSITORY = HERE.parents[1]
IDENTITY = "litertlm-0.20.0-ios-cpu1"
URL = "https://github.com/sirKings/ondevice-ai/releases/download/native-" + IDENTITY + "/" + IDENTITY + ".zip"
DEFAULT_LOCK = HERE / "native-bundle.lock.json"
DEFAULT_DESTINATION = REPOSITORY / "build/native-ios-cache" / IDENTITY
SOURCE_COMMIT = "95df4c2a932b4917ace66fcfef6c154e8d2a6699"
MAX_ARCHIVE = 128 * 1024 * 1024
MAX_EXPANDED = 128 * 1024 * 1024
MAX_MEMBER = 64 * 1024 * 1024
MAX_MEMBERS = 256
MAX_METADATA = 2 * 1024 * 1024
TIMESTAMP = (1980, 1, 1, 0, 0, 0)
MODE = stat.S_IFREG | 0o644
PUBLIC_HEADERS = {"api_export.h", "conversation.h", "embedding_engine.h", "engine.h",
                  "error_reporter.h", "experimental.h", "model_info.h", "model_sync.h"}


class PreparationError(ValueError):
    """A bounded, content-free preparation failure."""


def require(value, message):
    if not value:
        raise PreparationError(message)


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "Duplicate metadata field")
        result[key] = value
    return result


def parse_json(raw):
    require(len(raw) <= MAX_METADATA, "Metadata exceeds its size bound")
    def invalid_number(_):
        raise PreparationError("Unsupported metadata number")
    try:
        return json.loads(raw, object_pairs_hook=unique_object, parse_constant=invalid_number)
    except (UnicodeError, json.JSONDecodeError, RecursionError):
        raise PreparationError("Invalid bundle metadata") from None


def safe_name(value):
    require(isinstance(value, str) and 0 < len(value) <= 240
            and re.fullmatch(r"[A-Za-z0-9_./-]+", value) is not None, "Unsafe bundle member path")
    path = PurePosixPath(value)
    require(not path.is_absolute() and path.as_posix() == value
            and len(path.parts) <= 16
            and all(part not in {".", "..", ""} for part in value.split("/")), "Unsafe bundle member path")
    return value


def pin(raw):
    return {"sizeBytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}


def checked_pin(row, maximum=MAX_MEMBER):
    require(isinstance(row, dict) and type(row.get("sizeBytes")) is int
            and 0 < row["sizeBytes"] <= maximum and isinstance(row.get("sha256"), str)
            and re.fullmatch(r"[0-9a-f]{64}", row["sha256"]) is not None, "Invalid bundle member pin")
    return {key: row[key] for key in ("sizeBytes", "sha256")}


def rows_by_name(rows):
    require(isinstance(rows, list) and 1 <= len(rows) <= MAX_MEMBERS, "Invalid bundle member count")
    result = {}
    for row in rows:
        name = safe_name(row.get("path") if isinstance(row, dict) else None)
        require(name not in result, "Duplicate bundle member")
        result[name] = checked_pin(row)
    require(sum(row["sizeBytes"] for row in result.values()) <= MAX_EXPANDED, "Expanded bundle exceeds its bound")
    for name in result:
        require(not any(parent.as_posix() in result for parent in PurePosixPath(name).parents
                        if parent.as_posix() != "."), "Bundle file/directory collision")
    return result


def manifest_members(raw):
    value = parse_json(raw)
    require(isinstance(value, dict) and type(value.get("schemaVersion")) is int
            and value["schemaVersion"] == 1 and value.get("kind") == "ondevice-ai-litert-static-bundle"
            and value.get("sdkVersion") == "0.20.0" and value.get("cApiVersion") == "1.1.0"
            and value.get("sourceCommit") == SOURCE_COMMIT and value.get("sourceBuiltDerivative") is True,
            "Unexpected native bundle identity")
    try:
        require(set(value["targets"]) == {"iosArm64", "iosSimulatorArm64"}, "Unexpected native bundle targets")
        rows = list(value["headers"])
        require({row["path"] for row in rows} == {"include/" + name for name in PUBLIC_HEADERS},
                "Unexpected native C headers")
        for target, item in value["targets"].items():
            require(item["minimumOs"] == "15.0" and item["archive"]["path"] == target + "/libLiteRTLMCPU.a",
                    "Unexpected native slice identity")
            rows.append(item["archive"])
        rows += value["notices"] + [value["sourceInformation"]]
        rows += value["provenance"]["staticArchiveInputParameters"] + value["provenance"]["dependencyRecipes"]
    except (KeyError, TypeError, AttributeError):
        raise PreparationError("Incomplete native bundle manifest") from None
    result = rows_by_name(rows)
    require("manifest.json" not in result, "Manifest must not declare itself")
    result["manifest.json"] = pin(raw)
    require(len(result) <= MAX_MEMBERS and sum(row["sizeBytes"] for row in result.values()) <= MAX_EXPANDED,
            "Expanded bundle exceeds its bound")
    return result


def no_symlinks(path):
    path = Path(os.path.abspath(path))
    for candidate in (path, *path.parents):
        require(not candidate.is_symlink(), "Symlink inputs or output parents are not supported")
    return path


def regular(path):
    path = no_symlinks(path)
    require(path.is_file() and stat.S_ISREG(path.stat().st_mode), "Input must be a regular file")
    return path


def read_metadata(path):
    with regular(path).open("rb") as source:
        raw = source.read(MAX_METADATA + 1)
    require(len(raw) <= MAX_METADATA, "Metadata exceeds its size bound")
    return raw


def load_lock(path=DEFAULT_LOCK):
    value = parse_json(read_metadata(path))
    require(isinstance(value, dict) and type(value.get("schemaVersion")) is int and value["schemaVersion"] == 1
            and value.get("kind") == "ondevice-ai-native-bundle-lock" and value.get("id") == IDENTITY
            and value.get("url") == URL, "Unexpected native bundle lock identity or HTTPS release URL")
    try:
        require(value["archive"]["fileName"] == IDENTITY + ".zip"
                and value["archive"]["compression"] == "stored", "Unexpected archive format")
        checked_pin(value["archive"], MAX_ARCHIVE)
        require(value["manifest"]["path"] == "manifest.json", "Unexpected manifest path")
        checked_pin(value["manifest"], MAX_METADATA)
        rows = rows_by_name(value["members"])
        require(rows.get("manifest.json") == checked_pin(value["manifest"])
                and value["memberCount"] == len(rows)
                and type(value["memberCount"]) is int
                and value["expandedSizeBytes"] == sum(row["sizeBytes"] for row in rows.values())
                and type(value["expandedSizeBytes"]) is int, "Lock inventory differs from its declared bounds")
    except (KeyError, TypeError):
        raise PreparationError("Incomplete native bundle lock") from None
    return value


def copy_checked(reader, writer, expected):
    checked_pin(expected, MAX_ARCHIVE)
    total, digest = 0, hashlib.sha256()
    while True:
        block = reader.read(min(256 * 1024, expected["sizeBytes"] - total + 1))
        if not block:
            break
        total += len(block)
        require(total <= expected["sizeBytes"], "Bundle bytes exceed their expected size")
        digest.update(block)
        if writer is not None:
            writer.write(block)
    require(total == expected["sizeBytes"] and digest.hexdigest() == expected["sha256"], "Bundle bytes differ from their pin")


def tree_members(directory):
    root = no_symlinks(directory)
    require(root.is_dir(), "Prepared bundle must be a directory")
    names, directory_count = [], 0
    for parent, children, files in os.walk(root, followlinks=False):
        for name in children:
            path = Path(parent) / name
            require(not path.is_symlink() and path.is_dir(), "Prepared bundle contains a symlink or special directory")
            directory_count += 1
            require(directory_count <= MAX_MEMBERS * 16, "Prepared bundle has too many directories")
        for name in files:
            path = regular(Path(parent) / name)
            names.append(safe_name(path.relative_to(root).as_posix()))
            require(len(names) <= MAX_MEMBERS, "Prepared bundle has too many files")
    return sorted(names)


def verify_tree(directory, expected):
    root = no_symlinks(directory)
    require(tree_members(root) == sorted(expected), "Prepared bundle has missing or unexpected files")
    expected_directories = {parent.as_posix() for name in expected for parent in PurePosixPath(name).parents
                            if parent.as_posix() != "."}
    actual_directories = {path.relative_to(root).as_posix() for path in root.rglob("*") if path.is_dir()}
    require(actual_directories == expected_directories, "Prepared bundle has unexpected directories")
    manifest = read_metadata(root / "manifest.json")
    require(pin(manifest) == expected["manifest.json"] and manifest_members(manifest) == expected,
            "Prepared manifest differs from the complete locked inventory")
    for name, item in expected.items():
        with regular(root / name).open("rb") as source:
            copy_checked(source, None, item)
    for target in ("iosArm64", "iosSimulatorArm64"):
        with (root / target / "libLiteRTLMCPU.a").open("rb") as source:
            require(source.read(8) == b"!<arch>\n", "Native slice is not a static archive")


def inspect_zip(path, expected):
    # zipfile accepts arbitrary prefixes/tails by design. This distribution
    # deliberately uses classic, stored ZIP entries and an exact empty EOCD.
    with regular(path).open("rb") as source:
        require(source.read(4) == b"PK\x03\x04", "Archive has a prefix or invalid signature")
        source.seek(0, os.SEEK_END)
        length = source.tell()
        require(22 <= length <= MAX_ARCHIVE, "Archive exceeds its size bound")
        source.seek(-22, os.SEEK_END)
        eocd = struct.unpack("<I4H2IH", source.read(22))
        signature, disk, central_disk, on_disk, count, central_size, central_offset, comment = eocd
        require(signature == 0x06054B50 and disk == central_disk == comment == 0
                and on_disk == count == len(expected) and central_offset + central_size == length - 22,
                "Archive has tails, comments, unsupported volumes or inconsistent directory bounds")
        try:
            with zipfile.ZipFile(path) as archive:
                infos = archive.infolist()
                names = [safe_name(info.orig_filename) for info in infos]
                require(len(set(names)) == len(names), "Archive contains duplicate members")
                require(names == sorted(expected), "Archive differs from its exact member inventory")
                next_offset = 0
                require(sum(46 + len(name.encode("ascii")) for name in names) == central_size,
                        "Unexpected central directory metadata")
                for info in infos:
                    item = expected[info.filename]
                    require(info.filename == info.orig_filename and not info.is_dir()
                            and info.create_system == 3 and info.external_attr >> 16 == MODE
                            and info.external_attr & 0xFFFF == 0 and info.flag_bits == 0
                            and info.create_version == info.extract_version == 20
                            and info.internal_attr == info.volume == 0
                            and info.compress_type == zipfile.ZIP_STORED
                            and info.file_size == info.compress_size == item["sizeBytes"]
                            and not info.extra and not info.comment and info.date_time == TIMESTAMP
                            and info.header_offset == next_offset, "Unsupported or inconsistent ZIP member metadata")
                    source.seek(info.header_offset)
                    fields = struct.unpack("<I5H3I2H", source.read(30))
                    sig, version, flags, method, timestamp, date, crc, compressed, size, name_size, extra_size = fields
                    require(sig == 0x04034B50 and version == 20 and flags == method == timestamp == extra_size == 0
                            and date == 33 and crc == info.CRC and compressed == size == item["sizeBytes"]
                            and source.read(name_size) == info.filename.encode("ascii"), "ZIP local header differs from its directory")
                    next_offset = info.header_offset + 30 + name_size + compressed
                require(next_offset == central_offset, "Archive contains gaps or overlapping members")
        except (zipfile.BadZipFile, struct.error, UnicodeError):
            raise PreparationError("Invalid ZIP structure") from None


def extract(path, destination, expected):
    inspect_zip(path, expected)
    destination.mkdir(mode=0o755)
    try:
        with zipfile.ZipFile(path) as archive:
            manifest = archive.read("manifest.json")
            require(pin(manifest) == expected["manifest.json"] and manifest_members(manifest) == expected,
                    "Archive manifest differs from the complete locked inventory")
            for name in sorted(expected):
                target = destination / name
                target.parent.mkdir(parents=True, exist_ok=True, mode=0o755)
                with archive.open(name) as reader, target.open("xb") as writer:
                    copy_checked(reader, writer, expected[name])
                    writer.flush()
                    os.fsync(writer.fileno())
                    os.fchmod(writer.fileno(), 0o644)
    except (zipfile.BadZipFile, RuntimeError):
        raise PreparationError("Could not extract verified ZIP entries") from None
    verify_tree(destination, expected)


def allowed_redirect(url):
    try:
        parts = urllib.parse.urlsplit(url)
        require(parts.scheme == "https" and parts.hostname in {"github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"}
                and parts.port in {None, 443} and parts.username is None and parts.password is None and not parts.fragment,
                "Download redirect left the allowed HTTPS release hosts")
        require(parts.hostname != "github.com" or url == URL, "Unexpected GitHub release redirect")
    except ValueError as failure:
        if isinstance(failure, PreparationError):
            raise
        raise PreparationError("Invalid HTTPS release redirect") from None


class ReleaseRedirect(urllib.request.HTTPRedirectHandler):
    max_redirections = 5

    def redirect_request(self, request, file, code, message, headers, new_url):
        allowed_redirect(new_url)
        return super().redirect_request(request, file, code, message, headers, new_url)


def download(url, writer, expected):
    require(url == URL, "Only the locked HTTPS release URL may be fetched")
    request = urllib.request.Request(url, headers={"User-Agent": "ondevice-ai-native-producer"})
    try:
        with urllib.request.build_opener(ReleaseRedirect()).open(request, timeout=30) as response:
            allowed_redirect(response.url)
            length = response.headers.get("Content-Length")
            require(length is None or length == str(expected["sizeBytes"]), "Download content length differs from its pin")
            copy_checked(response, writer, expected)
    except urllib.error.HTTPError as failure:
        raise PreparationError("Pinned release asset download failed (HTTP " + str(failure.code) + "); use --archive for a verified local distribution") from None
    except (urllib.error.URLError, TimeoutError):
        raise PreparationError("Pinned release asset download failed") from None


def install_no_replace(source, destination):
    """Atomic directory rename with the platform's explicit no-replace flag."""
    no_symlinks(source)
    no_symlinks(destination)
    libc = ctypes.CDLL(None, use_errno=True)
    if sys.platform == "darwin":
        function, flag = getattr(libc, "renameatx_np", None), 0x00000004  # RENAME_EXCL, sys/stdio.h
    elif sys.platform.startswith("linux"):
        function, flag = getattr(libc, "renameat2", None), 1  # RENAME_NOREPLACE
    else:
        function, flag = None, None
    require(function is not None, "Atomic no-clobber installation requires macOS or Linux rename support")
    function.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
    function.restype = ctypes.c_int
    flags = os.O_RDONLY | os.O_DIRECTORY | getattr(os, "O_NOFOLLOW", 0)
    source_fd = os.open(source.parent, flags)
    try:
        destination_fd = os.open(destination.parent, flags)
        try:
            code = function(source_fd, os.fsencode(source.name), destination_fd, os.fsencode(destination.name), flag)
            if code:
                error = ctypes.get_errno()
                if error in {errno.EEXIST, errno.ENOTEMPTY}:
                    raise FileExistsError(error, "Native bundle destination already exists")
                raise OSError(error, "Atomic native bundle installation failed")
        finally:
            os.close(destination_fd)
    finally:
        os.close(source_fd)


def prepare(archive=None, destination=DEFAULT_DESTINATION, lock_path=DEFAULT_LOCK):
    lock = load_lock(lock_path)
    expected = rows_by_name(lock["members"])
    destination = no_symlinks(destination)
    if destination.exists():
        verify_tree(destination, expected)
        return "already_prepared"
    destination.parent.mkdir(parents=True, exist_ok=True)
    no_symlinks(destination.parent)
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix=".native-bundle-") as temporary:
        temporary = Path(temporary)
        staged_archive = temporary / "download.zip"
        with staged_archive.open("xb") as writer:
            if archive is None:
                download(lock["url"], writer, lock["archive"])
            else:
                with regular(archive).open("rb") as reader:
                    copy_checked(reader, writer, lock["archive"])
            writer.flush()
            os.fsync(writer.fileno())
        staged_bundle = temporary / "bundle"
        extract(staged_archive, staged_bundle, expected)
        try:
            install_no_replace(staged_bundle, destination)
        except FileExistsError:
            verify_tree(destination, expected)
            return "already_prepared"
    return "prepared"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, help="Verified local distribution ZIP; performs no network request")
    arguments = parser.parse_args(argv)
    try:
        status = prepare(arguments.archive)
    except (PreparationError, OSError) as failure:
        parser.exit(1, str(failure) if isinstance(failure, PreparationError) else "Could not prepare native bundle")
    print(json.dumps({"status": status, "bundle": "build/native-ios-cache/" + IDENTITY}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
