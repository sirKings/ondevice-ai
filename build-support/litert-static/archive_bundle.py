#!/usr/bin/env python3
"""Create the deterministic distribution for the frozen source-built CPU bundle."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile
import zipfile

import prepare_bundle as bundle


FROZEN_MANIFEST_SHA256 = "c3eed0b04cfdd25ae353b63c775b35f5516f9bc83207ee2ee48db0c1a7463c5c"


def archive_bundle(source, output, expected_manifest_sha256=FROZEN_MANIFEST_SHA256):
    source = bundle.no_symlinks(source)
    output = bundle.no_symlinks(output)
    bundle.require(not output.exists(), "Distribution output must be a new directory")
    manifest = bundle.read_metadata(source / "manifest.json")
    manifest_pin = bundle.pin(manifest)
    bundle.require(manifest_pin["sha256"] == expected_manifest_sha256, "Source is not the frozen bundle manifest")
    expected = bundle.manifest_members(manifest)
    bundle.verify_tree(source, expected)
    output.parent.mkdir(parents=True, exist_ok=True)
    bundle.no_symlinks(output.parent)
    with tempfile.TemporaryDirectory(dir=output.parent, prefix=".native-distribution-") as temporary:
        stage = Path(temporary) / "distribution"
        stage.mkdir()
        archive = stage / (bundle.IDENTITY + ".zip")
        # Stored entries avoid compressor-version differences. All file metadata
        # and ordering are fixed, including sources whose local mtimes differ.
        with zipfile.ZipFile(archive, "x", compression=zipfile.ZIP_STORED, allowZip64=False) as writer:
            for name in sorted(expected):
                info = zipfile.ZipInfo(name, bundle.TIMESTAMP)
                info.create_system = 3
                info.create_version = info.extract_version = 20
                info.external_attr = bundle.MODE << 16
                info.compress_type = zipfile.ZIP_STORED
                info.file_size = expected[name]["sizeBytes"]
                with bundle.regular(source / name).open("rb") as reader, writer.open(info, "w") as member:
                    bundle.copy_checked(reader, member, expected[name])
        with archive.open("rb") as reader:
            archive_pin = {"sizeBytes": archive.stat().st_size,
                           "sha256": hashlib.file_digest(reader, "sha256").hexdigest()}
        bundle.require(archive_pin["sizeBytes"] <= bundle.MAX_ARCHIVE, "Distribution archive exceeds its bound")
        bundle.inspect_zip(archive, expected)
        lock = {
            "schemaVersion": 1, "kind": "ondevice-ai-native-bundle-lock", "id": bundle.IDENTITY,
            "availability": "intended-release-asset-not-yet-published", "url": bundle.URL,
            "archive": {"fileName": archive.name, "compression": "stored", **archive_pin},
            "manifest": {"path": "manifest.json", **manifest_pin},
            "memberCount": len(expected), "expandedSizeBytes": sum(row["sizeBytes"] for row in expected.values()),
            "members": [{"path": name, **expected[name]} for name in sorted(expected)],
        }
        (stage / "native-bundle.lock.json").write_text(json.dumps(lock, indent=2, sort_keys=True) + "\n")
        bundle.load_lock(stage / "native-bundle.lock.json")
        # Verify the actual ZIP payload as well as all structural metadata.
        verification = Path(temporary) / "verified"
        bundle.extract(archive, verification, expected)
        bundle.install_no_replace(stage, output)
    return lock


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", type=Path, default=bundle.REPOSITORY / "build/litert-static/bundle-02")
    parser.add_argument("--output", type=Path, default=bundle.REPOSITORY / "build/litert-static/distribution-01")
    parser.add_argument("--lock-output", type=Path, default=bundle.DEFAULT_LOCK)
    arguments = parser.parse_args(argv)
    try:
        bundle.require(not bundle.no_symlinks(arguments.lock_output).exists(), "Lock output already exists; review a new destination explicitly")
        lock = archive_bundle(arguments.bundle, arguments.output)
        with arguments.lock_output.open("x") as writer:
            writer.write(json.dumps(lock, indent=2, sort_keys=True) + "\n")
        print(json.dumps({"archive": lock["archive"], "manifest": lock["manifest"], "memberCount": lock["memberCount"]}))
    except (bundle.PreparationError, OSError) as failure:
        parser.exit(1, str(failure) if isinstance(failure, bundle.PreparationError) else "Could not package native bundle")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
