#!/usr/bin/env python3
"""Prepare the unchanged, checksum-pinned official Microsoft iOS runtime."""
import argparse
import hashlib
import os
from pathlib import Path, PurePosixPath
import shutil
import stat
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

VERSION = "1.24.3"
URL = "https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/1.24.3/microsoft.ml.onnxruntime.1.24.3.nupkg"
OUTER = "e4ab3b236c1b803e1e7167fe9a75caa1b82a2fd4ae82abbd130937c07517bcdb"
INNER = "c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142"
ARCHIVE_BYTES = 125168387
NOTICE_PINS = {
    "LICENSE": (1094, "c250d6278f0b47a6439fb7592b08b58a55eb9f535aa49a1db63211c3f982b674"),
    "ThirdPartyNotices.txt": (331175, "fb0af774b4d7cffc5b9d046f2aaeade2f37df2f80abf8033c95dfffcc77a8866"),
}


def digest(path):
    with path.open("rb") as handle:
        result = hashlib.sha256()
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            result.update(chunk)
        return result.hexdigest()


def verify_retained_notices(notices, archive_zip):
    """Require retained original notice bytes without creating or rewriting source."""
    try:
        directory = os.open(notices, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    except OSError:
        sys.exit("Retained ONNX Runtime notice directory must exist without symlinks")
    try:
        for name, (size, checksum) in NOTICE_PINS.items():
            if archive_zip.getinfo(name).file_size != size:
                sys.exit("ONNX Runtime archive notice size mismatch")
            original = archive_zip.read(name)
            if len(original) != size or hashlib.sha256(original).hexdigest() != checksum:
                sys.exit("ONNX Runtime archive notice checksum mismatch")
            descriptor = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
            with os.fdopen(descriptor, "rb") as retained:
                metadata = os.fstat(retained.fileno())
                if not stat.S_ISREG(metadata.st_mode) or metadata.st_size != size:
                    sys.exit("Retained ONNX Runtime notice must be a regular file of its pinned size")
                if retained.read(size + 1) != original:
                    sys.exit("Retained ONNX Runtime notice differs from its pinned original bytes")
    except (OSError, KeyError, RuntimeError, zipfile.BadZipFile):
        sys.exit("Could not verify retained ONNX Runtime notices without following symlinks")
    finally:
        os.close(directory)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--archive", type=Path, help="Use an already downloaded official NuGet archive")
    args = parser.parse_args()
    if sys.platform != "darwin":
        sys.exit("The iOS runtime preparation requires macOS")
    package = Path(__file__).resolve().parent.parent
    frameworks = package / "Frameworks"
    if frameworks.is_symlink():
        sys.exit("Framework directory must not be a symlink")
    frameworks.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="onnx-prepare-", dir=frameworks) as scratch:
        scratch = Path(scratch)
        archive = args.archive
        if archive is None:
            archive = scratch / "runtime.nupkg"
            with urllib.request.urlopen(URL, timeout=120) as response, archive.open("wb") as output:
                total = 0
                while chunk := response.read(1024 * 1024):
                    total += len(chunk)
                    if total > ARCHIVE_BYTES:
                        sys.exit("ONNX Runtime archive exceeds its pinned size")
                    output.write(chunk)
        if archive.stat().st_size != ARCHIVE_BYTES or digest(archive) != OUTER:
            sys.exit("ONNX Runtime archive checksum mismatch")
        inner = scratch / "runtime.zip"
        with zipfile.ZipFile(archive) as source:
            verify_retained_notices(package / "Sources/OnDeviceAIOnnx/Resources", source)
            if source.getinfo("runtimes/ios/native/onnxruntime.xcframework.zip").file_size != 50209008:
                sys.exit("Unexpected SDK framework size")
            with source.open("runtimes/ios/native/onnxruntime.xcframework.zip") as handle, inner.open("wb") as output:
                shutil.copyfileobj(handle, output)
        if digest(inner) != INNER:
            sys.exit("ONNX Runtime XCFramework checksum mismatch")
        with zipfile.ZipFile(inner) as source:
            for entry in source.infolist():
                path = PurePosixPath(entry.filename)
                if path.is_absolute() or ".." in path.parts or not path.parts or path.parts[0] != "onnxruntime.xcframework":
                    sys.exit("Unexpected SDK archive entry")
        extracted = scratch / "extracted"
        extracted.mkdir()
        subprocess.run(["/usr/bin/ditto", "-x", "-k", str(inner), str(extracted)], check=True)
        prepared = extracted / "onnxruntime.xcframework"
        if not (prepared / "Info.plist").is_file():
            sys.exit("The SDK framework was not extracted")
        destination = frameworks / "onnxruntime.xcframework"
        if destination.is_symlink():
            sys.exit("SDK destination must not be a symlink")
        if destination.exists():
            shutil.rmtree(destination)
        prepared.rename(destination)
    print("Prepared official ONNX Runtime " + VERSION)


if __name__ == "__main__":
    main()
