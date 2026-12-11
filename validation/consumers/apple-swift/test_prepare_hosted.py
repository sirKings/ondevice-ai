"""Preparation-only tests; no package resolution, network, SDK build or simulator."""

import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import prepare_hosted


class HostedPrepareTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.output = self.root / "consumer"
        self.revision = "a" * 40

    def test_only_public_exact_alpha_and_test_sources_are_supplied(self):
        report = prepare_hosted.prepare(self.output, self.revision)
        text = (self.output / "Package.swift").read_text()
        self.assertIn('.package(url: "https://github.com/sirKings/ondevice-ai.git", exact: "0.1.0-alpha1")', text)
        self.assertNotIn('path:', text)
        self.assertNotIn('binaryTarget', text)
        self.assertNotIn('ProcessInfo', text)
        for name in prepare_hosted.PRODUCTS:
            self.assertIn('.product(name: "' + name + '", package: "ondevice-ai")', text)
        self.assertEqual({"Package.swift", "Tests", "hosted-consumer-input.json"}, {p.name for p in self.output.iterdir()})
        self.assertEqual("prepared_not_resolved", report["status"])
        self.assertFalse(report["localSdkFallback"])
        self.assertFalse(report["downloadsPerformed"])
        self.assertFalse(report["testsExecuted"])
        self.assertEqual(self.revision, report["expectedTagRevision"])
        self.assertEqual(report, json.loads((self.output / "hosted-consumer-input.json").read_text()))

    def test_existing_output_is_preserved(self):
        self.output.mkdir()
        marker = self.output / "marker"
        marker.write_bytes(b"preserve")
        with self.assertRaisesRegex(ValueError, "must_be_new"):
            prepare_hosted.prepare(self.output, self.revision)
        self.assertEqual(b"preserve", marker.read_bytes())

    def test_alpha2_exact_version_and_tag_revision_are_both_bound(self):
        report = prepare_hosted.prepare(self.output, self.revision, version="0.1.0-alpha2")
        self.assertEqual("0.1.0-alpha2", report["exactVersion"])
        self.assertIn('exact: "0.1.0-alpha2"', (self.output / "Package.swift").read_text())
        path = self.output / "Package.resolved"
        pin = {"identity": "ondevice-ai", "kind": "remoteSourceControl", "location": prepare_hosted.REPOSITORY,
               "state": {"version": "0.1.0-alpha1", "revision": self.revision}}
        path.write_text(json.dumps({"version": 3, "pins": [pin]}))
        with self.assertRaisesRegex(ValueError, "release_pin_mismatch"):
            prepare_hosted.verify_resolved(self.output, self.revision, version="0.1.0-alpha2")
        pin["state"]["version"] = "0.1.0-alpha2"
        path.write_text(json.dumps({"version": 3, "pins": [pin]}))
        self.assertEqual("0.1.0-alpha2", prepare_hosted.verify_resolved(
            self.output, self.revision, version="0.1.0-alpha2")["version"])
        with self.assertRaisesRegex(ValueError, "manifest_changed"):
            prepare_hosted.verify_resolved(self.output, self.revision)

    def test_unapproved_version_is_rejected_before_any_output_is_created(self):
        for version in ("0.1.0-alpha3", "0.2.0", None, []):
            with self.subTest(version=version), self.assertRaisesRegex(ValueError, "approved_version"):
                prepare_hosted.prepare(self.output, self.revision, version=version)
        self.assertFalse(self.output.exists())

    def test_symlink_parent_does_not_escape_selected_output(self):
        link = self.root / "linked"
        link.symlink_to(self.root, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, "output_symlink"):
            prepare_hosted.prepare(link / "consumer", self.revision)
        self.assertFalse(self.output.exists())

    def test_source_directory_and_children_are_not_outputs(self):
        for path in (prepare_hosted.SOURCE, prepare_hosted.SOURCE / "unexpected-consumer"):
            with self.subTest(path=path.name), self.assertRaises(ValueError):
                prepare_hosted.prepare(path, self.revision)

    def test_failed_copy_leaves_no_partial_consumer(self):
        with mock.patch.object(prepare_hosted.shutil, "copytree", side_effect=OSError("authored failure")):
            with self.assertRaises(OSError):
                prepare_hosted.prepare(self.output, self.revision)
        self.assertFalse(self.output.exists())

    def test_cli_failure_does_not_print_input_paths(self):
        output = io.StringIO()
        with mock.patch.object(prepare_hosted, "prepare", side_effect=ValueError(str(self.root))), contextlib.redirect_stdout(output):
            status = prepare_hosted.main(["--output", str(self.output), "--expected-revision", self.revision])
        self.assertEqual(2, status)
        self.assertEqual("hosted_consumer_preparation_failed", json.loads(output.getvalue())["classification"])
        self.assertNotIn(str(self.root), output.getvalue())

    def resolved(self, **changes):
        prepare_hosted.prepare(self.output, self.revision)
        pin = {"identity": "ondevice-ai", "kind": "remoteSourceControl", "location": prepare_hosted.REPOSITORY,
               "state": {"version": prepare_hosted.VERSION, "revision": self.revision}}
        pin.update(changes)
        path = self.output / "Package.resolved"
        path.write_text(json.dumps({"version": 3, "pins": [pin]}))
        return path

    def test_public_resolved_revision_is_bound_and_stable_after_test_execution(self):
        self.resolved()
        first = prepare_hosted.verify_resolved(self.output, self.revision)
        self.assertEqual(self.revision, first["revision"])
        self.assertEqual(first, prepare_hosted.verify_resolved(self.output, self.revision))
        self.assertFalse(first["testsExecutedByVerifier"])

    def test_xcode_workspace_resolution_is_verified_without_a_root_lockfile(self):
        path = self.resolved()
        workspace = self.output / ".swiftpm/xcode/package.xcworkspace/xcshareddata/swiftpm/Package.resolved"
        workspace.parent.mkdir(parents=True)
        path.rename(workspace)
        report = prepare_hosted.verify_resolved(self.output, self.revision)
        self.assertEqual(workspace.relative_to(self.output).as_posix(), report["resolvedFiles"][0]["path"])

    def test_changed_remote_version_revision_identity_or_url_are_rejected(self):
        for changes in ({"identity": "other"}, {"location": "https://example.invalid/other.git"},
                        {"state": {"version": "0.1.0-alpha2", "revision": self.revision}},
                        {"state": {"version": prepare_hosted.VERSION, "revision": "b" * 40}}):
            with self.subTest(changes=changes), tempfile.TemporaryDirectory() as temporary:
                self.output = Path(temporary).resolve() / "consumer"
                self.resolved(**changes)
                with self.assertRaisesRegex(ValueError, "release_pin_mismatch"):
                    prepare_hosted.verify_resolved(self.output, self.revision)

    def test_missing_resolution_cannot_count_as_a_hosted_consumer_check(self):
        prepare_hosted.prepare(self.output, self.revision)
        with self.assertRaisesRegex(ValueError, "missing_resolved_file"):
            prepare_hosted.verify_resolved(self.output, self.revision)

    def test_modified_consumer_manifest_cannot_enable_local_fallback(self):
        self.resolved()
        path = self.output / "Package.swift"
        path.write_text(path.read_text() + '\n.package(path: "../local")')
        with self.assertRaisesRegex(ValueError, "manifest_changed"):
            prepare_hosted.verify_resolved(self.output, self.revision)

    def test_modified_test_sources_cannot_inherit_an_existing_resolution_proof(self):
        self.resolved()
        source = next((self.output / "Tests").rglob("*.swift"))
        source.write_text("// removed assertions\n")
        with self.assertRaisesRegex(ValueError, "test_sources_changed"):
            prepare_hosted.verify_resolved(self.output, self.revision)

    def test_invalid_expected_revision_cannot_prepare_a_consumer(self):
        with self.assertRaisesRegex(ValueError, "exact_tag_revision"):
            prepare_hosted.prepare(self.output, "main")
        self.assertFalse(self.output.exists())


if __name__ == "__main__":
    unittest.main()
