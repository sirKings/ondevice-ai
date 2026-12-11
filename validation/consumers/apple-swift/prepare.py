#!/usr/bin/env python3
"""Prepare an isolated Swift-only consumer of an already mirrored release package.

This does not build, download, unzip, or repack SDK artifacts. Release archive and
checksum verification belongs to the release packager; this checks that this
consumer cannot resolve an SDK binary from a source checkout or remote fallback.
"""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import stat
import sys
import zipfile


SDK_TARGETS = {"OnDeviceAI", "onnxruntime", "CLiteRTLM"}
SDK_PRODUCTS = {"OnDeviceAIApple", "OnDeviceAILiteRT", "OnDeviceAIOnnx", "OnDeviceAINotices"}
APPROVED_VERSIONS = ("0.1.0-alpha1", "0.1.0-alpha2")
# Exact unchanged upstream archives selected by the release packager. The ONNX
# archive contains legitimate Catalyst framework symlinks; their allowance is
# conditional on this immutable pin, never merely on a metadata assertion.
NATIVE_PINS = {
    "onnxruntime": (50209008, "c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142"),
    "CLiteRTLM": (94534683, "ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7"),
}
REQUIRED_SYMBOLS = {
    "OnDeviceAi", "AppleAiStream", "JsonOutputConstraint", "SessionSnapshot",
    "StructuredGenerationOptions", "CharacterTextChunker", "OnnxEmbeddingModel", "LiteRtModel",
}


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def metadata_artifacts(metadata):
    records = metadata.get("artifacts")
    if not isinstance(records, list) or len(records) != 3:
        raise ValueError("prepared_package_invalid_artifact_inventory")
    artifacts = {}
    for record in records:
        if (not isinstance(record, dict) or set(record) != {"module", "path", "sizeBytes", "sha256"} or
                not isinstance(record["module"], str) or record["module"] not in SDK_TARGETS or record["module"] in artifacts or
                record["path"] != "Artifacts/" + record["module"] + ".xcframework.zip" or
                type(record["sizeBytes"]) is not int or record["sizeBytes"] <= 0 or
                not isinstance(record["sha256"], str) or not re.fullmatch(r"[0-9a-f]{64}", record["sha256"])):
            raise ValueError("prepared_package_invalid_artifact_inventory")
        artifacts[record["module"]] = record
    return artifacts


def validate_file_inventory(package, metadata, verified):
    records = metadata.get("files")
    if not isinstance(records, list):
        raise ValueError("prepared_package_invalid_file_inventory")
    expected = {}
    for record in records:
        if not isinstance(record, dict) or set(record) != {"path", "sizeBytes", "sha256"}:
            raise ValueError("prepared_package_invalid_file_inventory")
        relative = record["path"]
        if (not isinstance(relative, str) or Path(relative).is_absolute() or ".." in Path(relative).parts or
                "\\" in relative or relative in expected or relative == "distribution.json" or
                type(record["sizeBytes"]) is not int or record["sizeBytes"] < 0 or
                not isinstance(record["sha256"], str) or not re.fullmatch(r"[0-9a-f]{64}", record["sha256"])):
            raise ValueError("prepared_package_invalid_file_inventory")
        expected[relative] = (record["sizeBytes"], record["sha256"])
    actual = set()
    for path in package.rglob("*"):
        if path.is_symlink():
            raise ValueError("prepared_package_contains_file_symlink")
        if path.is_file() and path != package / "distribution.json":
            relative = path.relative_to(package).as_posix()
            actual.add(relative)
            size_digest = verified.get(relative) or (path.stat().st_size, sha256(path))
            if expected.get(relative) != size_digest:
                raise ValueError("prepared_package_file_inventory_mismatch")
    if set(expected) != actual:
        raise ValueError("prepared_package_file_inventory_mismatch")


def runtime_notice_resources(package, metadata):
    """Check delivered runtime resources without resolving the producer checkout."""
    root = package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin"
    manifest_path, index = root / "manifest.json", root / "index.md"
    digest = metadata.get("runtimeNoticeManifestSha256")
    if (not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest) or
            not manifest_path.is_file() or not index.is_file() or
            not 0 < manifest_path.stat().st_size <= 2 * 1024 * 1024 or
            not 0 < index.stat().st_size <= 2 * 1024 * 1024):
        raise ValueError("prepared_package_missing_runtime_notices")
    if sha256(manifest_path) != digest:
        raise ValueError("prepared_package_runtime_notice_manifest_mismatch")
    try:
        manifest = json.loads(manifest_path.read_bytes())
    except (ValueError, UnicodeError):
        raise ValueError("prepared_package_invalid_runtime_notice_manifest") from None
    if (not isinstance(manifest, dict) or type(manifest.get("schemaVersion")) is not int or
            manifest["schemaVersion"] != 1 or manifest.get("kind") != "kotlin_native_runtime_attribution" or
            not isinstance(manifest.get("records"), list) or not 0 < len(manifest["records"]) <= 512):
        raise ValueError("prepared_package_invalid_runtime_notice_manifest")
    expected = {}
    for record in manifest["records"]:
        if (not isinstance(record, dict) or not isinstance(record.get("objectPath"), str) or
                not re.fullmatch(r"objects/[0-9a-f]{64}\.(?:txt|md)", record["objectPath"]) or
                type(record.get("sizeBytes")) is not int or not 0 < record["sizeBytes"] <= 2 * 1024 * 1024 or
                not isinstance(record.get("sha256"), str) or record["sha256"] != Path(record["objectPath"]).stem):
            raise ValueError("prepared_package_invalid_runtime_notice_record")
        identity = (record["sizeBytes"], record["sha256"])
        if record["objectPath"] in expected and expected[record["objectPath"]] != identity:
            raise ValueError("prepared_package_conflicting_runtime_notice_records")
        expected[record["objectPath"]] = identity
    objects = root / "objects"
    if not objects.is_dir():
        raise ValueError("prepared_package_missing_runtime_notice_objects")
    names = list(objects.iterdir())
    if not 0 < len(names) <= 256:
        raise ValueError("prepared_package_invalid_runtime_notice_objects")
    for path in names:
        if (not path.is_file() or not re.fullmatch(r"[0-9a-f]{64}\.(?:txt|md)", path.name) or
                not 0 < path.stat().st_size <= 2 * 1024 * 1024 or
                expected.get("objects/" + path.name) != (path.stat().st_size, sha256(path))):
            raise ValueError("prepared_package_runtime_notice_object_mismatch")
    if {"objects/" + path.name for path in names} != set(expected):
        raise ValueError("prepared_package_runtime_notice_inventory_mismatch")
    return {"manifestSha256": digest, "objectCount": len(names)}


def inspect_package(package):
    package = Path(package).resolve(strict=True)
    manifest_path = package / "Package.swift"
    if not manifest_path.is_file() or manifest_path.is_symlink():
        raise ValueError("prepared_package_missing_manifest")
    manifest = manifest_path.read_text()
    metadata_path = package / "distribution.json"
    if not metadata_path.is_file() or metadata_path.is_symlink():
        raise ValueError("prepared_package_missing_distribution_metadata")
    try:
        metadata = json.loads(metadata_path.read_text())
    except (ValueError, UnicodeError):
        raise ValueError("prepared_package_invalid_distribution_metadata") from None
    if not isinstance(metadata, dict):
        raise ValueError("prepared_package_invalid_distribution_metadata")
    if ((metadata.get("schemaVersion"), metadata.get("kind")) != (1, "standalone") or
            metadata.get("version") not in APPROVED_VERSIONS):
        raise ValueError("prepared_package_not_expected_standalone_release")
    artifacts = metadata_artifacts(metadata)
    # The mirror must replace every binary URL with a package-local artifact.
    binary_targets = re.findall(
        r'\.binaryTarget\(\s*name:\s*"([^"]+)"\s*,\s*path:\s*"([^"]+)"\s*\)', manifest
    )
    if len(binary_targets) != 3 or {name for name, _ in binary_targets} != SDK_TARGETS:
        raise ValueError("prepared_package_requires_three_local_binary_targets")
    if len(re.findall(r"\.binaryTarget\s*\(", manifest)) != 3 or re.search(r"\.package\s*\(", manifest):
        raise ValueError("prepared_package_contains_external_dependency")
    for relative in re.findall(r'\bpath:\s*"([^"]+)"', manifest):
        path = Path(relative)
        if path.is_absolute() or ".." in path.parts:
            raise ValueError("prepared_package_manifest_path_escapes_package")
    for product in SDK_PRODUCTS:
        if not re.search(r'\.library\(\s*name:\s*"' + product + '"', manifest):
            raise ValueError("prepared_package_missing_sdk_product")
        if not (package / "Sources" / product).is_dir():
            raise ValueError("prepared_package_missing_swift_sources")
    if (package / "Sources").is_symlink() or any(item.is_symlink() for item in (package / "Sources").rglob("*")):
        raise ValueError("prepared_package_contains_source_symlink")
    binaries, verified = [], {}
    for name, relative in sorted(binary_targets):
        target = Path(relative)
        if (target.is_absolute() or ".." in target.parts or
                target.parts != ("Artifacts", name + ".xcframework.zip")):
            raise ValueError("prepared_package_binary_path_not_expected_local_archive")
        archive_path = package / target
        if not archive_path.is_file() or archive_path.is_symlink() or archive_path.parent.is_symlink():
            raise ValueError("prepared_package_missing_xcframework_archive")
        size_digest = (archive_path.stat().st_size, sha256(archive_path))
        record = artifacts[name]
        if size_digest != (record["sizeBytes"], record["sha256"]):
            raise ValueError("prepared_package_artifact_inventory_mismatch")
        if name in NATIVE_PINS and size_digest != NATIVE_PINS[name]:
            raise ValueError("prepared_package_native_archive_pin_mismatch")
        verified[target.as_posix()] = size_digest
        with zipfile.ZipFile(archive_path) as archive:
            members = archive.infolist()
            names = [member.filename for member in members]
            if len(names) != len(set(names)):
                raise ValueError("prepared_package_duplicate_archive_entry")
            for member in members:
                entry = Path(member.filename)
                if (entry.is_absolute() or ".." in entry.parts or "\\" in member.filename or
                        (stat.S_ISLNK(member.external_attr >> 16) and name != "onnxruntime")):
                    raise ValueError("prepared_package_unsafe_archive_entry")
            if name + ".xcframework/Info.plist" not in names:
                raise ValueError("prepared_package_missing_xcframework_info")
            if name == "OnDeviceAI":
                headers = [item for item in members if item.filename.endswith("/OnDeviceAI.framework/Headers/OnDeviceAI.h")]
                if len(headers) != 2:
                    raise ValueError("prepared_package_requires_device_and_simulator_headers")
                for header in headers:
                    if header.file_size > 2 * 1024 * 1024:
                        raise ValueError("prepared_package_header_exceeds_bound")
                    text = archive.read(header).decode("utf-8")
                    if any('swift_name("' + symbol + '")' not in text for symbol in REQUIRED_SYMBOLS):
                        raise ValueError("prepared_package_missing_public_swift_contract")
        binaries.append({"target": name, "path": target.as_posix(),
                         "sha256": size_digest[1], "bytes": size_digest[0]})
    validate_file_inventory(package, metadata, verified)
    runtime_notices = runtime_notice_resources(package, metadata)
    source_information = package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Native/source-information.md"
    if (not source_information.is_file() or not 0 < source_information.stat().st_size <= 128 * 1024 or
            sha256(source_information) != metadata.get("nativeSourceInformationSha256")):
        raise ValueError("prepared_package_native_source_information_mismatch")
    return package, {"classification": "artifact_smoke_not_device", "status": "prepared",
                     "packageManifestSha256": sha256(manifest_path),
                     "distributionMetadataSha256": sha256(metadata_path), "binaryTargets": binaries,
                     "runtimeNotices": runtime_notices,
                     "nativeSourceInformationSha256": metadata["nativeSourceInformationSha256"]}


def prepare(package, output):
    package, report = inspect_package(package)
    output = Path(output).resolve()
    if output.exists():
        raise ValueError("consumer_output_must_not_exist")
    # Never write the consumer into the artifact being assessed.
    if output == package or package in output.parents or output in package.parents:
        raise ValueError("consumer_output_must_be_separate_from_artifacts")
    source = Path(__file__).resolve().parent
    output.mkdir(parents=True)
    shutil.copy2(source / "Package.swift", output / "Package.swift")
    shutil.copytree(source / "Tests", output / "Tests")
    (output / "artifact-consumer-input.json").write_text(json.dumps(report, indent=2) + "\n")
    return {"classification": report["classification"], "status": "prepared",
            "binaryTargetCount": len(report["binaryTargets"])}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package", required=True, type=Path, help="already verified local release-package mirror")
    parser.add_argument("--output", required=True, type=Path, help="new isolated consumer directory")
    args = parser.parse_args(argv)
    try:
        result = prepare(args.package, args.output)
    except (OSError, ValueError, UnicodeError, zipfile.BadZipFile) as failure:
        # Do not dump private workspace paths or arbitrary manifest diagnostics.
        classification = str(failure) if isinstance(failure, ValueError) else "prepared_package_filesystem_error"
        print(json.dumps({"status": "failed", "classification": classification}))
        return 2
    print(json.dumps(result))
    return 0


if __name__ == "__main__":
    sys.exit(main())
