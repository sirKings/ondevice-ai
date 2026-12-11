"""Consumer isolation checks using authored manifests, ZIPs, and header text only."""

import contextlib
import hashlib
import io
import json
from pathlib import Path
import stat
import tempfile
import unittest
from unittest import mock
import zipfile

import prepare


class PrepareTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.package = self.directory / "prepared"
        self.package.mkdir()
        self.manifest = "\n".join(
            ['let package = Package(name: "OnDeviceAIApple", products: ['] +
            [f'.library(name: "{name}", targets: ["{name}"]),' for name in sorted(prepare.SDK_PRODUCTS)] +
            ["], targets: ["] +
            [f'.binaryTarget(name: "{name}", path: "Artifacts/{name}.xcframework.zip"),' for name in sorted(prepare.SDK_TARGETS)] +
            ["])"]
        )
        (self.package / "Package.swift").write_text(self.manifest)
        for name in prepare.SDK_PRODUCTS:
            (self.package / "Sources" / name).mkdir(parents=True)
        root = self.package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin"
        (root / "objects").mkdir(parents=True)
        (root / "index.md").write_bytes(b"Authored runtime notice index\n")
        text = b"Authored runtime attribution\r\n"
        digest = hashlib.sha256(text).hexdigest()
        (root / "objects" / (digest + ".txt")).write_bytes(text)
        (root / "manifest.json").write_text(json.dumps({
            "schemaVersion": 1, "kind": "kotlin_native_runtime_attribution",
            "records": [{"objectPath": "objects/" + digest + ".txt", "sizeBytes": len(text), "sha256": digest}],
        }))
        native = root.parent / "Native"
        native.mkdir()
        (native / "source-information.md").write_bytes(b"Authored native source information\n")
        for name in prepare.SDK_TARGETS:
            self.archive(name)
        self.write_metadata()
        self.production_pins = dict(prepare.NATIVE_PINS)
        # Trust authored ZIP byte hashes only within these offline fixtures.
        # Production uses the immutable official pins asserted below.
        fixture_pins = {name: self.archive_identity(name) for name in prepare.NATIVE_PINS}
        patch = mock.patch.dict(prepare.NATIVE_PINS, fixture_pins, clear=True)
        patch.start()
        self.addCleanup(patch.stop)

    def archive_identity(self, name):
        path = self.package / "Artifacts" / (name + ".xcframework.zip")
        return path.stat().st_size, prepare.sha256(path)

    def write_metadata(self):
        files = [{"path": path.relative_to(self.package).as_posix(), "sizeBytes": path.stat().st_size,
                  "sha256": prepare.sha256(path)} for path in sorted(self.package.rglob("*"))
                 if path.is_file() and path != self.package / "distribution.json"]
        artifacts = [{"module": name, "path": "Artifacts/" + name + ".xcframework.zip",
                      "sizeBytes": self.archive_identity(name)[0], "sha256": self.archive_identity(name)[1]}
                     for name in sorted(prepare.SDK_TARGETS)]
        (self.package / "distribution.json").write_text(json.dumps({
            "schemaVersion": 1, "kind": "standalone", "version": "0.1.0-alpha1",
            "runtimeNoticeManifestSha256": prepare.sha256(
                self.package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin/manifest.json"
            ),
            "nativeSourceInformationSha256": prepare.sha256(
                self.package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Native/source-information.md"
            ),
            "artifacts": artifacts, "files": files,
        }))

    def archive(self, name, missing_symbol=None, extra=None, symlink=None):
        path = self.package / "Artifacts" / (name + ".xcframework.zip")
        path.parent.mkdir(exist_ok=True)
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr(name + ".xcframework/Info.plist", "authored plist-shaped fixture")
            if name == "OnDeviceAI":
                header = "\n".join('swift_name("' + symbol + '")' for symbol in sorted(prepare.REQUIRED_SYMBOLS)
                                   if symbol != missing_symbol)
                for platform in ("ios-arm64", "ios-arm64-simulator"):
                    archive.writestr("OnDeviceAI.xcframework/" + platform + "/OnDeviceAI.framework/Headers/OnDeviceAI.h", header)
            if extra:
                archive.writestr(extra, "authored fixture")
            if symlink:
                entry = zipfile.ZipInfo(name + ".xcframework/" + symlink)
                entry.create_system = 3
                entry.external_attr = (stat.S_IFLNK | 0o777) << 16
                archive.writestr(entry, "A")
        if (self.package / "distribution.json").exists():
            self.write_metadata()

    def test_prepared_local_archives_copy_only_consumer_and_record_hashes(self):
        output = self.directory / "consumer"
        result = prepare.prepare(self.package, output)
        self.assertEqual("prepared", result["status"])
        self.assertEqual(3, result["binaryTargetCount"])
        report = json.loads((output / "artifact-consumer-input.json").read_text())
        self.assertEqual(3, len(report["binaryTargets"]))
        self.assertTrue(all(len(item["sha256"]) == 64 for item in report["binaryTargets"]))
        self.assertEqual({"Package.swift", "Tests", "artifact-consumer-input.json"}, {item.name for item in output.iterdir()})
        self.assertNotIn("gradle", (output / "Package.swift").read_text().lower())
        self.assertEqual(1, report["runtimeNotices"]["objectCount"])

    def test_alpha2_candidate_uses_the_same_pinned_local_artifacts_and_notices(self):
        path = self.package / "distribution.json"
        metadata = json.loads(path.read_text())
        metadata["version"] = "0.1.0-alpha2"
        path.write_text(json.dumps(metadata))
        result = prepare.prepare(self.package, self.directory / "consumer-alpha2")
        self.assertEqual("prepared", result["status"])
        self.assertEqual(3, result["binaryTargetCount"])

    def test_unapproved_candidate_versions_cannot_inherit_alpha_checks(self):
        path = self.package / "distribution.json"
        metadata = json.loads(path.read_text())
        for version in ("0.1.0-alpha3", "0.2.0", None, []):
            metadata["version"] = version
            path.write_text(json.dumps(metadata))
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "not_expected_standalone_release"):
                prepare.inspect_package(self.package)

    def test_missing_runtime_notice_resource_is_not_hidden_by_complete_inventory(self):
        (self.package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin/index.md").unlink()
        self.write_metadata()
        with self.assertRaisesRegex(ValueError, "missing_runtime_notices"):
            prepare.inspect_package(self.package)

    def test_runtime_object_tamper_is_rejected_even_with_refreshed_file_inventory(self):
        path = next((self.package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin/objects").iterdir())
        path.write_bytes(b"changed runtime attribution")
        self.write_metadata()
        with self.assertRaisesRegex(ValueError, "runtime_notice_object_mismatch"):
            prepare.inspect_package(self.package)

    def test_identical_original_runtime_text_may_have_multiple_provenance_records(self):
        path = self.package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin/manifest.json"
        value = json.loads(path.read_text())
        value["records"].append(dict(value["records"][0]))
        path.write_text(json.dumps(value))
        self.write_metadata()
        _, report = prepare.inspect_package(self.package)
        self.assertEqual(1, report["runtimeNotices"]["objectCount"])

    def test_runtime_manifest_cannot_reference_a_file_outside_its_object_inventory(self):
        path = self.package / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin/manifest.json"
        value = json.loads(path.read_text())
        value["records"][0]["objectPath"] = "../FirstPartyLICENSE"
        path.write_text(json.dumps(value))
        self.write_metadata()
        with self.assertRaisesRegex(ValueError, "invalid_runtime_notice_record"):
            prepare.inspect_package(self.package)

    def test_remote_binary_cannot_fall_back_to_a_public_download(self):
        (self.package / "Package.swift").write_text(self.manifest.replace(
            'path: "Artifacts/CLiteRTLM.xcframework.zip"',
            'url: "https://example.invalid/CLiteRTLM.xcframework.zip", checksum: "fixture"'
        ))
        with self.assertRaisesRegex(ValueError, "three_local_binary_targets"):
            prepare.inspect_package(self.package)

    def test_source_package_dependency_is_rejected(self):
        (self.package / "Package.swift").write_text(self.manifest + '\n.package(path: "../../../apple")')
        with self.assertRaisesRegex(ValueError, "external_dependency"):
            prepare.inspect_package(self.package)

    def test_swift_target_cannot_import_source_from_outside_package(self):
        (self.package / "Package.swift").write_text(self.manifest + '\n.target(name: "Escaping", path: "../../../apple/Sources")')
        with self.assertRaisesRegex(ValueError, "manifest_path_escapes_package"):
            prepare.inspect_package(self.package)

    def test_nonobject_distribution_json_fails_with_a_safe_classification(self):
        (self.package / "distribution.json").write_text("[]")
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            status = prepare.main(["--package", str(self.package), "--output", str(self.directory / "consumer")])
        self.assertEqual(2, status)
        self.assertEqual("prepared_package_invalid_distribution_metadata", json.loads(output.getvalue())["classification"])

    def test_aggregate_missing_session_or_structured_exports_fails_preflight(self):
        for symbol in ("SessionSnapshot", "StructuredGenerationOptions"):
            with self.subTest(symbol=symbol):
                self.archive("OnDeviceAI", missing_symbol=symbol)
                with self.assertRaisesRegex(ValueError, "missing_public_swift_contract"):
                    prepare.inspect_package(self.package)

    def test_distribution_metadata_cannot_be_omitted_or_replaced_by_kmp_companion(self):
        metadata = self.package / "distribution.json"
        metadata.write_text(json.dumps({"schemaVersion": 1, "kind": "companion", "version": "0.1.0-alpha1"}))
        with self.assertRaisesRegex(ValueError, "expected_standalone_release"):
            prepare.inspect_package(self.package)
        metadata.unlink()
        with self.assertRaisesRegex(ValueError, "missing_distribution_metadata"):
            prepare.inspect_package(self.package)

    def test_output_cannot_overwrite_a_directory_or_modify_artifacts(self):
        with self.assertRaisesRegex(ValueError, "must_not_exist"):
            prepare.prepare(self.package, self.package)
        with self.assertRaisesRegex(ValueError, "separate_from_artifacts"):
            prepare.prepare(self.package, self.package / "consumer")
        self.assertFalse((self.package / "consumer").exists())

    def test_archive_traversal_is_rejected_without_extraction(self):
        self.archive("OnDeviceAI", extra="../escape")
        with self.assertRaisesRegex(ValueError, "unsafe_archive_entry"):
            prepare.inspect_package(self.package)
        self.assertFalse((self.directory / "escape").exists())

    def test_native_production_pins_match_reviewed_unchanged_archives(self):
        self.assertEqual((50209008, "c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142"),
                         self.production_pins["onnxruntime"])
        self.assertEqual((94534683, "ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7"),
                         self.production_pins["CLiteRTLM"])

    def test_exact_pinned_onnx_archive_can_retain_upstream_framework_symlinks(self):
        self.archive("onnxruntime", symlink="ios-catalyst/onnxruntime.framework/Versions/Current")
        prepare.NATIVE_PINS["onnxruntime"] = self.archive_identity("onnxruntime")
        _, report = prepare.inspect_package(self.package)
        self.assertEqual("prepared", report["status"])

    def test_metadata_cannot_authorize_an_unpinned_onnx_symlink_archive(self):
        self.archive("onnxruntime", symlink="ios-catalyst/onnxruntime.framework/Versions/Current")
        with self.assertRaisesRegex(ValueError, "native_archive_pin_mismatch"):
            prepare.inspect_package(self.package)

    def test_first_party_symlinks_remain_rejected_even_with_matching_inventory(self):
        self.archive("OnDeviceAI", symlink="ios-arm64/OnDeviceAI.framework/Versions/Current")
        with self.assertRaisesRegex(ValueError, "unsafe_archive_entry"):
            prepare.inspect_package(self.package)

    def test_stale_validation_record_rejects_archive_byte_tampering(self):
        path = self.package / "Artifacts/OnDeviceAI.xcframework.zip"
        with path.open("ab") as archive:
            archive.write(b"authored tampering after validation")
        with self.assertRaisesRegex(ValueError, "artifact_inventory_mismatch"):
            prepare.inspect_package(self.package)

    def test_relabelled_artifact_metadata_or_local_manifest_paths_cannot_pass(self):
        metadata_path = self.package / "distribution.json"
        metadata = json.loads(metadata_path.read_text())
        metadata["artifacts"][0]["path"] = "Artifacts/mislabeled.xcframework.zip"
        metadata_path.write_text(json.dumps(metadata))
        with self.assertRaisesRegex(ValueError, "invalid_artifact_inventory"):
            prepare.inspect_package(self.package)
        self.write_metadata()
        (self.package / "Package.swift").write_text(self.manifest.replace(
            'path: "Artifacts/onnxruntime.xcframework.zip"', 'path: "Artifacts/CLiteRTLM.xcframework.zip"'
        ))
        with self.assertRaisesRegex(ValueError, "binary_path_not_expected_local_archive"):
            prepare.inspect_package(self.package)

    def test_stale_manifest_source_or_added_payload_fails_complete_file_inventory(self):
        manifest = self.package / "Package.swift"
        manifest.write_text(self.manifest + "\n// changed after validation\n")
        with self.assertRaisesRegex(ValueError, "file_inventory_mismatch"):
            prepare.inspect_package(self.package)
        manifest.write_text(self.manifest)
        (self.package / "unexpected.txt").write_text("unlisted payload")
        with self.assertRaisesRegex(ValueError, "file_inventory_mismatch"):
            prepare.inspect_package(self.package)

    def test_cli_failure_does_not_print_private_paths(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            status = prepare.main(["--package", str(self.directory / "private-missing-path"),
                                   "--output", str(self.directory / "consumer")])
        self.assertEqual(2, status)
        self.assertEqual("failed", json.loads(output.getvalue())["status"])
        self.assertNotIn(str(self.directory), output.getvalue())


if __name__ == "__main__":
    unittest.main()
