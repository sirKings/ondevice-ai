#!/usr/bin/env python3
"""Prepare a Swift-only consumer of an explicitly selected public alpha; never resolve or build."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import sys


SOURCE = Path(__file__).resolve().parent
REPOSITORY = "https://github.com/sirKings/ondevice-ai.git"
VERSION = "0.1.0-alpha1"
APPROVED_VERSIONS = ("0.1.0-alpha1", "0.1.0-alpha2")
PRODUCTS = ("OnDeviceAIApple", "OnDeviceAILiteRT", "OnDeviceAIOnnx", "OnDeviceAINotices")


def validate_version(version):
    if version not in APPROVED_VERSIONS:
        raise ValueError("hosted_consumer_requires_approved_version")


def manifest(version=VERSION):
    validate_version(version)
    dependencies = "\n".join(
        '                .product(name: "' + name + '", package: "ondevice-ai"),' for name in PRODUCTS
    )
    return (
        '// swift-tools-version: 6.0\nimport PackageDescription\n\n'
        'let package = Package(\n'
        '    name: "OnDeviceAIHostedConsumer",\n'
        '    platforms: [.iOS(.v17)],\n'
        '    dependencies: [.package(url: "' + REPOSITORY + '", exact: "' + version + '")],\n'
        '    targets: [\n'
        '        .testTarget(\n'
        '            name: "OnDeviceAISwiftConsumerTests",\n'
        '            dependencies: [\n' + dependencies + '\n'
        '            ]\n'
        '        ),\n'
        '    ],\n'
        '    swiftLanguageModes: [.v5]\n'
        ')\n'
    ).encode()


def validate_revision(expected_revision):
    if not isinstance(expected_revision, str) or not re.fullmatch(r"[0-9a-f]{40}", expected_revision):
        raise ValueError("hosted_consumer_requires_exact_tag_revision")


def test_bindings(root):
    tests = root / "Tests"
    if not tests.is_dir() or tests.is_symlink():
        raise ValueError("hosted_consumer_invalid_test_sources")
    records = []
    for path in sorted(tests.rglob("*")):
        if path.is_symlink():
            raise ValueError("hosted_consumer_invalid_test_sources")
        if path.is_dir():
            continue
        if not path.is_file() or path.suffix != ".swift" or not 0 < path.stat().st_size <= 2 * 1024 * 1024:
            raise ValueError("hosted_consumer_invalid_test_sources")
        raw = path.read_bytes()
        records.append({"path": path.relative_to(root).as_posix(), "sizeBytes": len(raw),
                        "sha256": hashlib.sha256(raw).hexdigest()})
    if not 0 < len(records) <= 32:
        raise ValueError("hosted_consumer_invalid_test_sources")
    return records


def prepare(output, expected_revision, version=VERSION):
    validate_revision(expected_revision)
    validate_version(version)
    output = Path(output)
    if output.is_symlink() or any(p.is_symlink() for p in output.absolute().parents):
        raise ValueError("hosted_consumer_output_symlink")
    output = output.resolve()
    if output.exists():
        raise ValueError("hosted_consumer_output_must_be_new")
    if output == SOURCE or SOURCE in output.parents or output in SOURCE.parents:
        raise ValueError("hosted_consumer_must_be_separate_from_source")
    if not output.parent.is_dir():
        raise ValueError("hosted_consumer_parent_missing")
    tests = SOURCE / "Tests"
    if not tests.is_dir() or tests.is_symlink() or any(p.is_symlink() for p in tests.rglob("*")):
        raise ValueError("hosted_consumer_invalid_test_sources")
    output.mkdir(mode=0o700)
    try:
        (output / "Package.swift").write_bytes(manifest(version))
        shutil.copytree(tests, output / "Tests")
        report = {
            "schemaVersion": 1, "status": "prepared_not_resolved",
            "classification": "hosted_artifact_smoke_not_device",
            "repository": REPOSITORY, "exactVersion": version, "products": list(PRODUCTS),
            "expectedTagRevision": expected_revision,
            "testSourceBindings": test_bindings(output),
            "localSdkFallback": False, "downloadsPerformed": False, "testsExecuted": False,
        }
        (output / "hosted-consumer-input.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    except BaseException:
        shutil.rmtree(output)
        raise
    return report


def verify_resolved(output, expected_revision, version=VERSION):
    """Bind Xcode's resolved public package to the separately reviewed release tag."""
    validate_revision(expected_revision)
    validate_version(version)
    output = Path(output)
    if output.is_symlink() or any(p.is_symlink() for p in output.absolute().parents):
        raise ValueError("hosted_consumer_output_symlink")
    output = output.resolve(strict=True)
    if (output / "Package.swift").read_bytes() != manifest(version):
        raise ValueError("hosted_consumer_manifest_changed")
    prepared = json.loads((output / "hosted-consumer-input.json").read_bytes())
    if not isinstance(prepared, dict) or (prepared.get("repository"), prepared.get("exactVersion"), prepared.get("expectedTagRevision")) != (
            REPOSITORY, version, expected_revision):
        raise ValueError("hosted_consumer_expected_identity_changed")
    sources = test_bindings(output)
    if prepared.get("testSourceBindings") != sources:
        raise ValueError("hosted_consumer_test_sources_changed")
    paths = [output / "Package.resolved",
             output / ".swiftpm/xcode/package.xcworkspace/xcshareddata/swiftpm/Package.resolved"]
    bindings = []
    for path in paths:
        if not path.exists():
            continue
        if path.is_symlink() or any(parent.is_symlink() for parent in path.parents if parent != output.parent):
            raise ValueError("hosted_consumer_resolved_symlink")
        if not path.is_file() or not 0 < path.stat().st_size <= 512 * 1024:
            raise ValueError("hosted_consumer_invalid_resolved_file")
        raw = path.read_bytes()
        value = json.loads(raw)
        if not isinstance(value, dict) or value.get("version") not in (2, 3) or not isinstance(value.get("pins"), list):
            raise ValueError("hosted_consumer_invalid_resolved_file")
        pins = value["pins"]
        if len(pins) != 1:
            raise ValueError("hosted_consumer_unexpected_package_inventory")
        pin = pins[0]
        if (not isinstance(pin, dict) or pin.get("identity") != "ondevice-ai" or pin.get("kind") != "remoteSourceControl" or
                pin.get("location") != REPOSITORY or
                pin.get("state") != {"revision": expected_revision, "version": version}):
            raise ValueError("hosted_consumer_release_pin_mismatch")
        bindings.append({"path": path.relative_to(output).as_posix(), "sizeBytes": len(raw),
                         "sha256": hashlib.sha256(raw).hexdigest()})
    if not bindings:
        raise ValueError("hosted_consumer_missing_resolved_file")
    report = {"schemaVersion": 1, "status": "resolved_public_release_identity_verified",
              "repository": REPOSITORY, "version": version, "revision": expected_revision,
              "resolvedFiles": bindings, "testSourceBindings": sources,
              "consumerManifestSha256": hashlib.sha256(manifest(version)).hexdigest(), "testsExecutedByVerifier": False}
    proof = output / "resolved-package-proof.json"
    if proof.is_symlink():
        raise ValueError("hosted_consumer_proof_symlink")
    if proof.exists() and json.loads(proof.read_bytes()) != report:
        raise ValueError("hosted_consumer_resolution_changed_during_tests")
    proof.write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--expected-revision", required=True)
    parser.add_argument("--version", choices=APPROVED_VERSIONS, default=VERSION)
    parser.add_argument("--verify-resolved", action="store_true")
    args = parser.parse_args(argv)
    try:
        report = (verify_resolved(args.output, args.expected_revision, args.version) if args.verify_resolved
                  else prepare(args.output, args.expected_revision, args.version))
    except (OSError, ValueError):
        print(json.dumps({"status": "failed", "classification": "hosted_consumer_preparation_failed"}))
        return 2
    print(json.dumps({"status": report["status"], "exactVersion": args.version}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
