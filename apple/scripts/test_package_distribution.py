"""Offline distribution tests with tiny authored framework/SDK fixtures."""

import argparse
import copy
import io
import json
from pathlib import Path
import plistlib
import struct
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import package_distribution as distribution


REAL_REPO = distribution.REPO
COLLECTOR = distribution.notice_collector()
RUNTIME_EVIDENCE = distribution.runtime_evidence


def zipped(entries):
    result = io.BytesIO()
    with zipfile.ZipFile(result, "w", compression=zipfile.ZIP_STORED) as archive:
        for name, data in entries:
            archive.writestr(name, data)
    return result.getvalue()


def binding(data):
    return {"sizeBytes": len(data), "sha256": distribution.sha256(data)}


def static_archive(platform=2, cpu=0x0100000c):
    command = struct.pack("<IIIIII", 0x32, 24, platform, 0x110000, 0x110000, 0)
    macho = struct.pack("<IiiIIIII", 0xfeedfacf, cpu, 0, 1, 1, len(command), 0, 0) + command
    header = ("%-16s%-12s%-6s%-6s%-8s%-10s`\n" % ("object.o/", "0", "0", "0", "100644", str(len(macho)))).encode()
    return b"!<arch>\n" + header + macho + (b"\n" if len(macho) % 2 else b"")


class DistributionTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.repo = self.root / "repository"
        self.repo.mkdir()
        self.framework = self.root / "OnDeviceAI.xcframework"
        self.framework.mkdir()
        libraries = []
        for identifier in distribution.PLATFORMS:
            simulator = identifier.endswith("simulator")
            library = {"LibraryIdentifier": identifier, "LibraryPath": "OnDeviceAI.framework",
                       "BinaryPath": "OnDeviceAI.framework/OnDeviceAI", "SupportedArchitectures": ["arm64"],
                       "SupportedPlatform": "ios"}
            if simulator:
                library["SupportedPlatformVariant"] = "simulator"
            libraries.append(library)
            base = self.framework / identifier / "OnDeviceAI.framework"
            (base / "Headers").mkdir(parents=True)
            (base / "Modules").mkdir()
            (base / "OnDeviceAI").write_bytes(static_archive(7 if simulator else 2))
            info = {"CFBundleExecutable": "OnDeviceAI", "CFBundleName": "OnDeviceAI", "CFBundlePackageType": "FMWK",
                    "CFBundleIdentifier": "example.OnDeviceAI", "CFBundleVersion": "1", "CFBundleShortVersionString": "1.0",
                    "MinimumOSVersion": "17.0", "CFBundleSupportedPlatforms": ["iPhoneSimulator" if simulator else "iPhoneOS"]}
            (base / "Info.plist").write_bytes(plistlib.dumps(info))
            header = '\n'.join('__attribute__((swift_name("' + name + '")))' for name in
                               ["OnDeviceAi", "AppleBackend", "JsonOutputConstraint"])
            (base / "Headers/OnDeviceAI.h").write_text(header)
            (base / "Modules/module.modulemap").write_text('framework module "OnDeviceAI" { umbrella header "OnDeviceAI.h" export * }')
        (self.framework / "Info.plist").write_bytes(plistlib.dumps({"CFBundlePackageType": "XFWK", "XCFrameworkFormatVersion": "1.0",
                                                                  "AvailableLibraries": libraries}))
        for target in ["OnDeviceAIApple", "OnDeviceAIConstraints", "OnDeviceAILiteRT", "OnDeviceAIOnnx"]:
            path = self.repo / "apple/Sources" / target
            path.mkdir(parents=True)
            (path / "Backend.swift").write_text("import Foundation\n")
        bridge = self.repo / "apple/Sources/COnnxBridge/include"
        bridge.mkdir(parents=True)
        (bridge / "Bridge.h").write_text("void bridge(void);\n")
        (bridge.parent / "Bridge.c").write_text("void bridge(void) {}\n")
        resources = self.repo / "apple/Sources/OnDeviceAIOnnx/Resources"
        resources.mkdir()
        (resources / "LICENSE").write_text("stale normalized notice\n")
        (resources / "ThirdPartyNotices.txt").write_text("stale normalized third parties\n")
        (self.repo / "LICENSE").write_text("First-party test license\n")
        (self.repo / "validation/notices").mkdir(parents=True)
        (self.repo / "validation/notices/native-source-information.md").write_bytes(b"Authored native source information\n")
        repository_patch = patch.object(distribution, "REPO", self.repo)
        repository_patch.start()
        self.addCleanup(repository_patch.stop)
        self.provenance_path = self.root / "provenance.json"
        self.args = argparse.Namespace(kind="kmp-companion", framework=self.framework, provenance=self.provenance_path,
                                       version=distribution.VERSION, output=self.root / "candidate", backends="apple",
                                       release_base_url=None, kotlin_notices=self.root / "kotlin-notices")
        runtime_text = b"Authored runtime attribution fixture\r\n"
        self.runtime_resources = {
            "manifest.json": b'{"schemaVersion":1,"fixture":true}\n',
            "index.md": b"Authored runtime notice index\n",
            "objects/" + distribution.sha256(runtime_text) + ".txt": runtime_text,
        }
        runtime_patch = patch.object(distribution, "runtime_evidence", return_value=self.runtime_resources)
        self.runtime_verifier = runtime_patch.start()
        self.addCleanup(runtime_patch.stop)
        self.provenance = {"schemaVersion": 1, "buildType": "RELEASE", "role": "app-owned", "sourceRevision": "a" * 40,
                           "frameworkTreeSha256": distribution.framework_tree(self.framework)[1],
                           "producerTask": ":consumer:assembleOnDeviceAIReleaseXCFramework", "group": "example.application",
                           "version": distribution.VERSION, "kotlinVersion": "2.4.21", "xcodeBuild": "18C54",
                           "targetPlatforms": distribution.PLATFORMS, "sourceState": "worktree_candidate_over_revision",
                           "sourceInputsSha256": "b" * 64, "buildLogSha256": "c" * 64, "buildLogSizeBytes": 32,
                           "sdkCoordinates": {"group": distribution.GROUP, "version": distribution.VERSION}}
        self.write_provenance()

    def write_provenance(self):
        self.provenance_path.write_text(json.dumps(self.provenance))

    def refresh_provenance(self):
        self.provenance["frameworkTreeSha256"] = distribution.framework_tree(self.framework)[1]
        self.write_provenance()

    def test_alpha2_requires_matching_producer_version_without_relabeling_alpha1(self):
        self.args.version = "0.1.0-alpha2"
        with self.assertRaisesRegex(distribution.DistributionError, "coordinate mismatch"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())
        self.provenance["version"] = "0.1.0-alpha2"
        self.provenance["sdkCoordinates"]["version"] = "0.1.0-alpha2"
        self.write_provenance()
        report = distribution.package(self.args)
        self.assertEqual("0.1.0-alpha2", report["version"])
        self.assertEqual("0.1.0-alpha2", report["provenance"]["version"])

    def test_unapproved_package_version_is_rejected_before_reading_inputs(self):
        self.args.version = "0.1.0-alpha3"
        self.args.provenance = self.root / "missing"
        with self.assertRaisesRegex(distribution.DistributionError, "unsupported distribution kind or version"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def sdk_inputs(self, extra_lite=()):
        inventory = copy.deepcopy(json.loads((REAL_REPO / "validation/dependencies/native-components.json").read_bytes()))
        lite = COLLECTOR.component(inventory, "litert-lm-apple")
        onnx = COLLECTOR.component(inventory, "onnxruntime-apple")
        lite_entries = []
        for selected in lite["slices"]:
            entries = [("notice-%03d.html" % i, ("notice %d\r\n" % i).encode())
                       for i in range(COLLECTOR.SLICE_COUNTS[selected["id"]])]
            selected["noticeEntries"] = [{"name": name, "occurrence": 1, **binding(data)} for name, data in entries]
            selected["uniqueEntryNameCount"] = len(entries)
            notices = zipped(entries)
            license_data = b"Exact supplied LiteRT license\r\n"
            selected["license"].update(binding(license_data))
            selected["noticesArchive"].update(binding(notices))
            prefix = "CLiteRTLM.xcframework/" + selected["id"] + "/CLiteRTLM.framework/"
            lite_entries += [(prefix + "LICENSE", license_data), (prefix + "third_party_licenses.bundle/oss_licenses.zip", notices)]
        lite_data = zipped(lite_entries + list(extra_lite))
        self.onnx_inner = zipped([("onnxruntime.xcframework/Info.plist", b"pinned fixture")])
        onnx_entries = [("LICENSE", b"Exact MIT notice\r\n"), ("ThirdPartyNotices.txt", b"Exact third-party notice\r\n"),
                        (distribution.ONNX_MEMBER, self.onnx_inner)]
        self.onnx_notices = dict(onnx_entries)
        onnx_data = zipped(onnx_entries)
        for selected in onnx["retainedNotices"]:
            selected.update(binding(self.onnx_notices[selected["outerArchiveMember"]]))
        self.lite_path, self.onnx_path = self.root / "lite.zip", self.root / "onnx.nupkg"
        self.lite_path.write_bytes(lite_data)
        self.onnx_path.write_bytes(onnx_data)
        lite_pin, onnx_pin = (len(lite_data), distribution.sha256(lite_data)), (len(onnx_data), distribution.sha256(onnx_data))
        lite["archiveSha256Pin"], lite["compressedArchiveSizeBytes"] = lite_pin[1], lite_pin[0]
        onnx["outerArchive"].update(binding(onnx_data))
        inventory_path = self.repo / "validation/dependencies/native-components.json"
        inventory_path.parent.mkdir(parents=True)
        inventory_path.write_text(json.dumps(inventory))
        for target, name, value in [(distribution, "LITERT_PIN", lite_pin), (distribution, "ONNX_PIN", onnx_pin),
                                    (distribution, "ONNX_INNER", (len(self.onnx_inner), distribution.sha256(self.onnx_inner))),
                                    (COLLECTOR, "LITERT", lite_pin), (COLLECTOR, "ONNX", onnx_pin),
                                    (distribution, "notice_collector", lambda: COLLECTOR)]:
            replacement = patch.object(target, name, value)
            replacement.start()
            self.addCleanup(replacement.stop)
        self.evidence = self.root / "native-evidence"
        self.args.kind = "standalone"
        self.args.litert_archive, self.args.onnx_archive, self.args.native_notices = self.lite_path, self.onnx_path, self.evidence
        self.provenance.update(role="standalone", group=distribution.GROUP)
        self.write_provenance()
        return inventory_path

    def collect_notices(self, inventory_path):
        COLLECTOR.collect(self.lite_path, self.onnx_path, inventory_path, self.evidence)

    def test_kmp_candidate_is_isolated_deterministic_and_has_readable_first_party_resource(self):
        # An unrelated prepared cache must never be used as an SDK binary source.
        cache = self.repo / "apple/Frameworks"
        cache.mkdir()
        (cache / "stale.onnx").write_bytes(b"do not distribute")
        report = distribution.package(self.args)
        output = self.args.output
        manifest = (output / "Package.swift").read_text()
        self.assertIn('path: "Artifacts/OnDeviceAI.xcframework.zip"', manifest)
        self.assertNotIn("onnxruntime", manifest)
        self.assertNotIn("CLiteRTLM", manifest)
        self.assertNotIn("https://", manifest)
        self.assertFalse((output / "Sources/OnDeviceAILiteRT").exists())
        self.assertEqual((output / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/FirstPartyLICENSE").read_bytes(),
                         (self.repo / "LICENSE").read_bytes())
        self.assertIn("directoryURL", (output / "Sources/OnDeviceAINotices/OnDeviceAINotices.swift").read_text())
        for item in report["files"]:
            self.assertEqual(binding((output / item["path"]).read_bytes()), {k: item[k] for k in ["sizeBytes", "sha256"]})
        raw_report = (output / "distribution.json").read_bytes()
        self.assertNotIn(str(self.root).encode(), raw_report)
        self.assertNotIn(b"@", raw_report)
        self.assertFalse(report["controls"]["intrinsicReleaseAttested"])
        self.assertFalse(report["controls"]["publicationAuthorized"])
        kotlin_root = output / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin"
        for name, data in self.runtime_resources.items():
            self.assertEqual(data, (kotlin_root / name).read_bytes())
        self.assertEqual(distribution.sha256(self.runtime_resources["manifest.json"]), report["runtimeNoticeManifestSha256"])
        artifact = (output / report["artifacts"][0]["path"]).read_bytes()
        with zipfile.ZipFile(io.BytesIO(artifact)) as archive:
            self.assertTrue(all(x.startswith("OnDeviceAI.xcframework/") for x in archive.namelist()))
            self.assertTrue(all(x.date_time == (1980, 1, 1, 0, 0, 0) for x in archive.infolist()))
        self.args.output = self.root / "second-candidate"
        second = distribution.package(self.args)
        self.assertEqual(report["artifacts"], second["artifacts"])

    def test_standalone_preserves_pinned_archives_exact_resources_and_native_objects(self):
        inventory = self.sdk_inputs()
        self.collect_notices(inventory)
        report = distribution.package(self.args)
        output = self.args.output
        self.assertEqual((output / "Artifacts/CLiteRTLM.xcframework.zip").read_bytes(), self.lite_path.read_bytes())
        self.assertEqual((output / "Artifacts/onnxruntime.xcframework.zip").read_bytes(), self.onnx_inner)
        for name in ["LICENSE", "ThirdPartyNotices.txt"]:
            self.assertEqual((output / "Sources/OnDeviceAIOnnx/Resources" / name).read_bytes(), self.onnx_notices[name])
        copied = output / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Native"
        self.assertEqual((copied / "manifest.json").read_bytes(), (self.evidence / "manifest.json").read_bytes())
        self.assertEqual({p.name for p in (copied / "objects").iterdir()}, {p.name for p in (self.evidence / "objects").iterdir()})
        self.assertEqual(len(report["artifacts"]), 3)
        self.assertEqual((self.repo / "validation/notices/native-source-information.md").read_bytes(),
                         (output / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Native/source-information.md").read_bytes())
        self.assertEqual(self.runtime_resources["manifest.json"],
                         (output / "Sources/OnDeviceAINotices/Resources/NoticeEvidence/Kotlin/manifest.json").read_bytes())

    def test_runtime_evidence_change_during_packaging_leaves_no_candidate(self):
        self.runtime_verifier.side_effect = [self.runtime_resources, {**self.runtime_resources, "index.md": b"changed"}]
        with self.assertRaisesRegex(distribution.DistributionError, "runtime notice evidence changed"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_runtime_verification_uses_current_repo_and_sanitizes_rejections(self):
        class Collector:
            def verify_bundle(inner, directory, *, repo):
                self.assertEqual(self.args.kotlin_notices, directory)
                self.assertEqual(self.repo, repo)
                return self.runtime_resources

        with patch.object(distribution, "runtime_notice_collector", return_value=Collector()):
            self.assertEqual(self.runtime_resources, RUNTIME_EVIDENCE(self.args.kotlin_notices))
        with patch.object(distribution, "runtime_notice_collector") as collector:
            collector.return_value.verify_bundle.side_effect = ValueError("private-fixture-rejection-detail")
            with self.assertRaises(distribution.DistributionError) as caught:
                RUNTIME_EVIDENCE(self.args.kotlin_notices)
            self.assertEqual("Kotlin runtime notice evidence validation failed", str(caught.exception))

    def test_tampered_framework_is_rejected_before_output(self):
        (self.framework / "ios-arm64/OnDeviceAI.framework/Headers/OnDeviceAI.h").write_text("changed API")
        with self.assertRaises(distribution.DistributionError):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_wrong_provenance_build_role_source_and_coordinates_are_rejected(self):
        for key, value in [("buildType", "DEBUG"), ("role", "standalone"), ("sourceRevision", "not-a-commit"),
                           ("sourceInputsSha256", "bad"), ("sourceState", "clean_commit"), ("version", "0.2.0"),
                           ("frameworkTreeSha256", "f" * 64), ("buildLogSizeBytes", True),
                           ("sdkCoordinates", {"group": "other.group", "version": distribution.VERSION})]:
            with self.subTest(key=key):
                modified = {**self.provenance, key: value}
                self.provenance_path.write_text(json.dumps(modified))
                with self.assertRaises(distribution.DistributionError):
                    distribution.package(self.args)
                self.assertFalse(self.args.output.exists())

    def test_duplicate_provenance_json_keys_are_rejected(self):
        self.provenance_path.write_text(json.dumps(self.provenance)[:-1] + ', "buildType": "RELEASE"}')
        with self.assertRaisesRegex(distribution.DistributionError, "duplicate JSON"):
            distribution.package(self.args)

    def test_existing_output_is_never_overwritten(self):
        self.args.output.mkdir()
        marker = self.args.output / "marker"
        marker.write_bytes(b"retain")
        with self.assertRaisesRegex(distribution.DistributionError, "must be new"):
            distribution.package(self.args)
        self.assertEqual(marker.read_bytes(), b"retain")

    def test_output_symlink_ancestors_are_rejected_before_staging(self):
        actual = self.root / "actual-output-parent"
        (actual / "nested").mkdir(parents=True)
        linked = self.root / "linked-output-parent"
        linked.symlink_to(actual, target_is_directory=True)
        for parent in [linked, linked / "nested"]:
            with self.subTest(parent=parent.name):
                self.args.output = parent / "new-candidate"
                with patch.object(distribution.tempfile, "TemporaryDirectory") as staging:
                    with self.assertRaisesRegex(distribution.DistributionError, "ancestors must not be symlinks"):
                        distribution.package(self.args)
                    staging.assert_not_called()
                self.assertFalse((actual / "new-candidate").exists())
                self.assertFalse((actual / "nested/new-candidate").exists())
                self.assertEqual(list(actual.rglob(".apple-package-*")), [])

    def test_zip_binds_bytes_read_even_when_source_tree_does_not_change(self):
        records, before = distribution.framework_tree(self.framework)
        selected = self.framework / records[0]["path"]
        original_read = distribution.regular_bytes
        for change in [lambda data: data[:-1] + b"!", lambda data: data + b"!"]:
            def changed_read(path, maximum=distribution.MAX_FILE):
                data = original_read(path, maximum)
                return change(data) if Path(path) == selected else data
            with self.subTest(size_change=change(b"data") != b"dat!"):
                with patch.object(distribution, "regular_bytes", side_effect=changed_read):
                    with self.assertRaisesRegex(distribution.DistributionError, "framework changed during packaging"):
                        distribution.write_framework_zip(self.framework, records, self.root / "tampered.zip")
                self.assertEqual(distribution.framework_tree(self.framework)[1], before)

    def test_framework_symlink_and_case_collisions_are_rejected(self):
        link = self.framework / "linked"
        link.symlink_to(self.repo / "LICENSE")
        with self.assertRaisesRegex(distribution.DistributionError, "link or special"):
            distribution.framework_tree(self.framework)
        link.unlink()
        # A case-sensitive filesystem is needed for an actual case-collision pair.
        one, two = self.framework / "COLLIDE", self.framework / "collide"
        one.write_text("one")
        if not two.exists():
            two.write_text("two")
            with self.assertRaisesRegex(distribution.DistributionError, "colliding"):
                distribution.framework_tree(self.framework)

    def test_intrinsic_platform_and_cpu_cannot_be_laundered_by_plist_or_receipt(self):
        binary = self.framework / "ios-arm64/OnDeviceAI.framework/OnDeviceAI"
        for data in [static_archive(7), static_archive(2, 0x01000007), b"not a library"]:
            with self.subTest(prefix=data[:8]):
                binary.write_bytes(data)
                self.refresh_provenance()
                with self.assertRaises(distribution.DistributionError):
                    distribution.package(self.args)
                self.assertFalse(self.args.output.exists())

    def test_module_header_and_slice_identity_are_checked(self):
        module = self.framework / "ios-arm64/OnDeviceAI.framework/Modules/module.modulemap"
        module.write_text('framework module Wrong { umbrella header "OnDeviceAI.h" }')
        self.refresh_provenance()
        with self.assertRaisesRegex(distribution.DistributionError, "module/header"):
            distribution.package(self.args)

    def test_private_paths_in_framework_or_metadata_prevent_candidate(self):
        target = self.framework / "ios-arm64/OnDeviceAI.framework/Headers/OnDeviceAI.h"
        target.write_bytes(target.read_bytes() + b"\n// /Users/private-person/source\n")
        self.refresh_provenance()
        with self.assertRaisesRegex(distribution.DistributionError, "home/workspace"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_unsafe_relative_paths_are_rejected(self):
        for name in ["../outside", "/absolute", "a/./b", "a//b", "a\\b", "a:b", "a\nfile", "a@b", "a\x00b"]:
            with self.subTest(name=name), self.assertRaises(distribution.DistributionError):
                distribution.safe_path(name)

    def test_native_notice_tamper_is_not_hidden_by_valid_archive_pins(self):
        inventory = self.sdk_inputs()
        self.collect_notices(inventory)
        selected = next((self.evidence / "objects").iterdir())
        selected.write_bytes(b"altered notice")
        with self.assertRaisesRegex(distribution.DistributionError, "altered native notice"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_unexpected_native_evidence_files_are_rejected(self):
        inventory = self.sdk_inputs()
        self.collect_notices(inventory)
        (self.evidence / "extra-contact.txt").write_bytes(b"unexpected candidate content")
        with self.assertRaisesRegex(distribution.DistributionError, "unexpected or altered"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_native_archive_hash_tamper_is_rejected_before_notices(self):
        inventory = self.sdk_inputs()
        self.collect_notices(inventory)
        data = bytearray(self.lite_path.read_bytes())
        data[40] ^= 1
        self.lite_path.write_bytes(data)
        with self.assertRaisesRegex(distribution.DistributionError, "archive checksum"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_pinned_archive_with_unsafe_unselected_zip_entry_is_rejected(self):
        self.sdk_inputs(extra_lite=[("../escape", b"unsafe")])
        # No notice directory is needed: the collector rejects this before reading evidence.
        with self.assertRaisesRegex(ValueError, "unsafe ZIP member"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_remote_manifest_is_draft_and_uses_final_zip_checksums(self):
        self.args.release_base_url = "https://downloads.example.org/0.1.0-alpha1"
        report = distribution.package(self.args)
        remote = (self.args.output / "Package.remote.swift").read_text()
        self.assertIn("DRAFT", remote)
        self.assertIn(report["artifacts"][0]["sha256"], remote)
        self.assertIn('url: "https://downloads.example.org/0.1.0-alpha1/OnDeviceAI.xcframework.zip"', remote)
        self.assertFalse(report["controls"]["publicationAuthorized"])
        for invalid in ["http://example.org", "https://person@example.org", "https://example.org/a?token=secret",
                        "https://example.org/a#fragment", "https://example.org/../escape", "https://example.org/%2e%2e"]:
            with self.subTest(invalid=invalid), self.assertRaises(distribution.DistributionError):
                distribution.release_base(invalid)

    def test_unexpected_model_payload_is_rejected(self):
        extra = self.framework / "ios-arm64/OnDeviceAI.framework/optional-model.onnx"
        extra.write_bytes(b"not an SDK file")
        self.refresh_provenance()
        with self.assertRaisesRegex(distribution.DistributionError, "unexpected or missing"):
            distribution.package(self.args)
        self.assertFalse(self.args.output.exists())
        self.assertEqual(list(self.root.glob(".apple-package-*")), [])

    def test_write_failure_leaves_no_partial_candidate(self):
        with patch.object(distribution, "write_framework_zip", side_effect=OSError("full temporary volume")):
            with self.assertRaisesRegex(OSError, "full temporary volume"):
                distribution.package(self.args)
        self.assertFalse(self.args.output.exists())
        self.assertEqual(list(self.root.glob(".apple-package-*")), [])


if __name__ == "__main__":
    unittest.main()
