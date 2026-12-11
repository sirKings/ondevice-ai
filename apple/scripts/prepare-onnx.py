#!/usr/bin/env python3
"""Prepare the unchanged, checksum-pinned official Microsoft iOS runtime."""
import argparse
import hashlib
import os
from pathlib import Path, PurePosixPath
import secrets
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
INNER_BYTES = 50209008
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


def cache_inner_archive(inner, output, repository):
    """Atomically retain pinned bytes below build/, without replacing any file.

    Directory-relative no-follow operations keep symlink ancestors and special
    files out of the cache path. Publishing with a hard link is atomic and cannot
    overwrite a file created by another preparation process.
    """
    output = Path(output).absolute()
    build = Path(repository).absolute() / "build"
    if ".." in output.parts or not output.is_relative_to(build) or output == build:
        sys.exit("ONNX inner archive cache must be a file below the repository build directory")
    directory = None
    temporary = None
    try:
        directory = os.open(output.anchor, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        current = Path(output.anchor)
        for part in output.parent.parts[1:]:
            current /= part
            try:
                child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=directory)
            except FileNotFoundError:
                if current != build and not current.is_relative_to(build):
                    raise OSError("Cache ancestor outside build does not exist")
                try:
                    os.mkdir(part, mode=0o755, dir_fd=directory)
                except FileExistsError:
                    pass
                child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=directory)
            os.close(directory)
            directory = child

        def existing_matches():
            try:
                descriptor = os.open(output.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
            except FileNotFoundError:
                return False
            with os.fdopen(descriptor, "rb") as existing:
                metadata = os.fstat(existing.fileno())
                if not stat.S_ISREG(metadata.st_mode) or metadata.st_size != INNER_BYTES:
                    sys.exit("Existing ONNX inner archive cache is not the pinned regular file; refusing to replace it")
                checksum = hashlib.sha256()
                total = 0
                for chunk in iter(lambda: existing.read(1024 * 1024), b""):
                    total += len(chunk)
                    if total > INNER_BYTES:
                        sys.exit("Existing ONNX inner archive cache changed; refusing to replace it")
                    checksum.update(chunk)
                if total != INNER_BYTES or checksum.hexdigest() != INNER:
                    sys.exit("Existing ONNX inner archive cache differs; refusing to replace it")
            return True

        if existing_matches():
            return
        candidate = ".onnx-inner-" + secrets.token_hex(16) + ".tmp"
        descriptor = os.open(candidate, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                             0o644, dir_fd=directory)
        temporary = candidate
        with os.fdopen(descriptor, "wb") as retained:
            source_descriptor = os.open(inner, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            with os.fdopen(source_descriptor, "rb") as source:
                metadata = os.fstat(source.fileno())
                if not stat.S_ISREG(metadata.st_mode) or metadata.st_size != INNER_BYTES:
                    sys.exit("ONNX inner archive cache input is not the pinned regular file")
                checksum = hashlib.sha256()
                total = 0
                for chunk in iter(lambda: source.read(1024 * 1024), b""):
                    total += len(chunk)
                    if total > INNER_BYTES:
                        sys.exit("ONNX inner archive changed beyond its pinned size")
                    checksum.update(chunk)
                    retained.write(chunk)
                if total != INNER_BYTES or checksum.hexdigest() != INNER:
                    sys.exit("ONNX inner archive changed before cache publication")
            retained.flush()
            os.fsync(retained.fileno())
        try:
            os.link(temporary, output.name, src_dir_fd=directory, dst_dir_fd=directory, follow_symlinks=False)
        except FileExistsError:
            if not existing_matches():
                sys.exit("ONNX inner archive cache changed before publication")
    except OSError:
        sys.exit("Could not retain ONNX inner archive without following symlinks or replacing files")
    finally:
        if directory is not None:
            if temporary is not None:
                try:
                    os.unlink(temporary, dir_fd=directory)
                except FileNotFoundError:
                    pass
            os.close(directory)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--archive", type=Path, help="Use an already downloaded official NuGet archive")
    parser.add_argument("--cache-inner-archive", type=Path, metavar="OUTPUT",
                        help="Atomically retain the verified XCFramework ZIP at a new file below repository build/")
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
            if source.getinfo("runtimes/ios/native/onnxruntime.xcframework.zip").file_size != INNER_BYTES:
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
        if args.cache_inner_archive is not None:
            cache_inner_archive(inner, args.cache_inner_archive, package.parent)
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
