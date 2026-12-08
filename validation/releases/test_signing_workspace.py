"""Authored local fixtures; no keys, signer, network or native build tools."""

import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import stat
import struct
import subprocess
import unittest
from unittest import mock
import zipfile

import prepare_bundle as bundle
import signing_workspace as workspace
import test_prepare_bundle as fixtures


class WorkspaceTests(unittest.TestCase):
    def setUp(self):
        self.fixture = fixtures.BundleTests(methodName="runTest")
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.plan = self.fixture.prepare()
        self.review = self.fixture.output
        self.output = self.fixture.project / "build/workspace"

    def prepare(self, **kwargs):
        return workspace.prepare(self.review, self.output, **kwargs)

    def error(self, classification, call):
        with self.assertRaises(bundle.BundleError) as raised:
            call()
        self.assertEqual(classification, raised.exception.classification)

    def manifest(self):
        return json.loads((self.output / workspace.MANIFEST).read_bytes())

    def signature(self):
        return self.output / self.manifest()["payloads"][0]["signaturePath"]

    def test_exact_evidence_and_extracted_bytes_without_signing_or_network(self):
        with mock.patch.object(subprocess, "run", side_effect=AssertionError("No external tools")), \
                mock.patch.object(zipfile.ZipFile, "extractall", side_effect=AssertionError("No extractall")):
            result = self.prepare()
            self.assertEqual(result, workspace.check(self.output))
        self.assertEqual("valid-pristine-signing-workspace", result["status"])
        self.assertEqual((30, 0, 30), (result["requiredSignatureCount"], result["presentUnverifiedSignatureCount"],
                                     result["missingSignatureCount"]))
        self.assertIsNone(result["expectedPrimaryFingerprint"])
        self.assertEqual({"evidence", "repository", "workspace.json"}, {p.name for p in self.output.iterdir()})
        self.assertEqual(bundle.OUTPUT_NAMES, {p.name for p in (self.output / "evidence").iterdir()})
        for name in bundle.OUTPUT_NAMES:
            self.assertEqual((self.review / name).read_bytes(), (self.output / "evidence" / name).read_bytes())
        for row in self.plan["inputs"]["records"]:
            raw = (self.output / "repository" / row["path"]).read_bytes()
            self.assertEqual((row["sizeBytes"], row["sha256"]), (len(raw), bundle.sha256(raw)))
        for row in result["payloads"]:
            self.assertEqual("repository/" + row["path"], row["workspacePath"])
            self.assertEqual(row["workspacePath"] + ".asc", row["signaturePath"])
        self.assertTrue(all(value is False for value in result["controls"].values()))
        self.assertEqual(0o700, stat.S_IMODE(self.output.stat().st_mode))
        shutil.rmtree(self.review)
        self.assertEqual(result, workspace.check(self.output))  # Frozen evidence is self-contained.

    def test_fingerprint_is_optional_full_public_identifier_and_caller_may_pin_it(self):
        expected = "abcd" * 10
        self.prepare(expected_primary_fingerprint=expected)
        checked = workspace.check(self.output, expected_primary_fingerprint=expected)
        self.assertEqual(expected.upper(), checked["expectedPrimaryFingerprint"])
        self.error("expected_fingerprint_mismatch", lambda: workspace.check(self.output, expected_primary_fingerprint="F" * 40))
        for invalid in ("short", "F" * 39, "0x" + "F" * 40, "F " * 20, 12):
            with self.subTest(value=invalid):
                self.error("full_public_fingerprint_required", lambda: workspace.fingerprint(invalid))
        self.assertEqual("F" * 64, workspace.fingerprint("f" * 64))

    def test_pending_signatures_require_explicit_mode_and_never_become_verified(self):
        self.prepare()
        path = self.signature()
        path.write_bytes(b"authored opaque signature-shaped pending fixture")
        self.error("pending_signatures_require_explicit_mode", lambda: workspace.check(self.output))
        checked = workspace.check(self.output, allow_pending_signatures=True)
        self.assertEqual("valid-signatures-pending-verification", checked["status"])
        self.assertEqual((1, 29), (checked["presentUnverifiedSignatureCount"], checked["missingSignatureCount"]))
        self.assertEqual(bundle.sha256(path.read_bytes()), checked["unverifiedSignatures"][0]["sha256"])
        self.assertTrue(all(value is False for value in checked["controls"].values()))
        for payload in self.manifest()["payloads"]:
            (self.output / payload["signaturePath"]).write_bytes(b"still unverified")
        checked = workspace.check(self.output, allow_pending_signatures=True)
        self.assertEqual((30, 0), (checked["presentUnverifiedSignatureCount"], checked["missingSignatureCount"]))
        self.assertTrue(all(value is False for value in checked["controls"].values()))

    def test_empty_oversized_unknown_and_checksum_signatures_fail(self):
        self.prepare()
        path = self.signature()
        for raw, classification in ((b"", "empty_pending_signature"),
                                    (b"x" * (workspace.MAX_SIGNATURE_BYTES + 1), "workspace_file_bound_exceeded")):
            path.write_bytes(raw)
            self.error(classification, lambda: workspace.check(self.output, True))
            path.unlink()
        checksum = next(row for row in self.plan["inputs"]["records"] if row["role"] == "checksum")
        for name in ("repository/unknown.asc", "repository/" + checksum["path"] + ".asc"):
            extra = self.output / name
            extra.write_bytes(b"unverified")
            self.error("unexpected_workspace_entry", lambda: workspace.check(self.output, True))
            extra.unlink()

    def test_total_pending_signature_bytes_are_bounded(self):
        self.prepare()
        for payload in self.manifest()["payloads"][:2]:
            (self.output / payload["signaturePath"]).write_bytes(b"12345")
        with mock.patch.object(workspace, "MAX_SIGNATURE_TOTAL", 9):
            self.error("pending_signature_total_bound_exceeded", lambda: workspace.check(self.output, True))

    def test_payload_checksum_missing_and_extra_files_are_rejected(self):
        self.prepare()
        for role in ("payload", "checksum"):
            path = self.output / "repository" / next(row["path"] for row in self.plan["inputs"]["records"] if row["role"] == role)
            raw = path.read_bytes()
            path.write_bytes(bytes([raw[0] ^ 1]) + raw[1:])
            self.error("extracted_file_binding_mismatch", lambda: workspace.check(self.output))
            path.write_bytes(raw)
            path.unlink()
            self.error("unexpected_workspace_entry", lambda: workspace.check(self.output))
            path.write_bytes(raw)
        extra = self.output / "unexpected.log"
        extra.write_bytes(b"not permitted")
        self.error("unexpected_workspace_entry", lambda: workspace.check(self.output))
        extra.unlink()
        (self.output / "unused").mkdir()
        self.error("unexpected_workspace_entry", lambda: workspace.check(self.output))

    def test_manifest_canonical_binding_controls_and_duplicate_json_are_rejected(self):
        self.prepare()
        path = self.output / workspace.MANIFEST
        raw = path.read_bytes()
        for field, value in (("controls", {**workspace.CONTROLS, "ready": True}),
                             ("expectedPrimaryFingerprint", "bad"), ("kind", "signed")):
            data = json.loads(raw)
            data[field] = value
            path.write_bytes(bundle.json_bytes(data))
            with self.assertRaises(bundle.BundleError):
                workspace.check(self.output)
        path.write_bytes(raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1, "schemaVersion": 1'))
        self.error("duplicate_json_key", lambda: workspace.check(self.output))
        path.write_bytes(raw + b" ")
        self.error("invalid_workspace_manifest", lambda: workspace.check(self.output))

    def test_each_frozen_evidence_file_is_bound_and_no_extra_evidence_is_allowed(self):
        self.prepare()
        for name in bundle.OUTPUT_NAMES:
            path = self.output / "evidence" / name
            raw = path.read_bytes()
            path.write_bytes(raw + b" ")
            with self.subTest(name=name), self.assertRaises(bundle.BundleError):
                workspace.check(self.output)
            path.write_bytes(raw)
        (self.output / "evidence/log.txt").write_text("no evidence logs")
        self.error("unexpected_workspace_entry", lambda: workspace.check(self.output))

    def test_symlinks_special_files_and_hardlinks_are_rejected(self):
        self.prepare()
        path = self.output / "extra"
        path.symlink_to(self.review / bundle.PLAN_NAME)
        self.error("unsafe_workspace_entry", lambda: workspace.check(self.output))
        path.unlink()
        os.mkfifo(path)
        self.error("unsafe_workspace_entry", lambda: workspace.check(self.output))
        path.unlink()
        os.link(self.output / "evidence" / bundle.PLAN_NAME, path)
        self.error("unsafe_workspace_file", lambda: workspace.check(self.output))

    def test_output_traversal_symlink_ancestors_and_existing_paths_never_clobber(self):
        for output in (self.fixture.project / "build/../outside", self.fixture.project / "build/x/../../outside"):
            self.error("lexical_parent_path_rejected", lambda: workspace.prepare(self.review, output))
        self.assertFalse((self.fixture.project / "outside").exists())
        outside = self.fixture.project / "outside-dir"
        outside.mkdir()
        link = self.fixture.project / "build/link"
        link.symlink_to(outside, target_is_directory=True)
        self.error("symlink_path_rejected", lambda: workspace.prepare(self.review, link / "output"))
        self.assertFalse(any(outside.iterdir()))
        self.error("output_must_be_below_build", lambda: workspace.prepare(self.review, outside / "output"))
        self.error("output_cannot_be_inside_review", lambda: workspace.prepare(self.review, self.review / "nested"))
        self.prepare()
        marker = self.output / "leave-alone"
        marker.write_bytes(b"existing")
        self.error("output_must_be_new", self.prepare)
        self.assertEqual(b"existing", marker.read_bytes())

    def test_source_extra_special_or_symlink_entries_fail_before_output(self):
        path = self.review / "extra"
        os.mkfifo(path)
        self.error("unsafe_workspace_entry", self.prepare)
        self.assertFalse(self.output.exists())
        path.unlink()
        path.symlink_to(self.review / bundle.PLAN_NAME)
        self.error("unsafe_workspace_entry", self.prepare)
        self.assertFalse(self.output.exists())

    def test_source_replacement_during_copy_is_rejected_and_owned_output_removed(self):
        original = workspace.Directory.read_file
        changed = False

        def replace(source, name, *args, **kwargs):
            nonlocal changed
            result = original(source, name, *args, **kwargs)
            if source.path == self.review and kwargs.get("sink") is not None and not changed:
                changed = True
                path = self.review / name
                raw = path.read_bytes()
                path.unlink()
                path.write_bytes(raw)
            return result

        with mock.patch.object(workspace.Directory, "read_file", replace):
            self.error("source_review_changed", self.prepare)
        self.assertFalse(self.output.exists())

    def test_late_output_creation_is_not_deleted_or_overwritten(self):
        original = bundle.check

        def introduce(path):
            result = original(path)
            if Path(path) == self.review:
                self.output.mkdir()
                (self.output / "marker").write_bytes(b"preserve")
            return result

        with mock.patch.object(bundle, "check", side_effect=introduce), self.assertRaises(FileExistsError):
            self.prepare()
        self.assertEqual(b"preserve", (self.output / "marker").read_bytes())

    def test_output_ancestor_replacement_cannot_write_outside_build(self):
        target = self.fixture.project / "build/parent/workspace"
        outside = self.fixture.project / "outside"
        outside.mkdir()
        original = workspace.Directory.create_file
        replaced = False

        def replace(directory, name):
            nonlocal replaced
            if directory.path == target and not replaced:
                replaced = True
                target.parent.rename(target.parent.with_name("original-parent"))
                target.parent.symlink_to(outside, target_is_directory=True)
            return original(directory, name)

        with mock.patch.object(workspace.Directory, "create_file", replace), self.assertRaises((bundle.BundleError, OSError)):
            workspace.prepare(self.review, target)
        self.assertFalse(any(outside.iterdir()))
        self.assertFalse((self.fixture.project / "build/original-parent/workspace").exists())

    def test_pending_signature_mutation_during_check_is_rejected(self):
        self.prepare()
        path = self.signature()
        path.write_bytes(b"one unverified fixture")
        original = workspace.Directory.read_file

        def replace(directory, name, *args, **kwargs):
            result = original(directory, name, *args, **kwargs)
            if name.endswith(".asc"):
                path.write_bytes(b"two unverified fixture")
            return result

        with mock.patch.object(workspace.Directory, "read_file", replace):
            self.error("workspace_changed_during_check", lambda: workspace.check(self.output, True))

    def test_snapshot_binding_changes_when_pending_signature_bytes_change(self):
        self.prepare()
        path = self.signature()
        path.write_bytes(b"first pending fixture")
        first = workspace.check(self.output, True)
        path.write_bytes(b"second pending fixture")
        second = workspace.check(self.output, True)
        self.assertEqual(first["workspaceManifestSha256"], second["workspaceManifestSha256"])
        self.assertNotEqual(first["workspaceSnapshotSha256"], second["workspaceSnapshotSha256"])
        self.assertNotEqual(first["unverifiedSignatures"], second["unverifiedSignatures"])

    def test_streamed_pass_reads_bounded_chunks_and_guards_reparsed_zip_allocations(self):
        source = workspace.BoundedZipReader(io.BytesIO(b"data"), 20)
        self.error("zip_read_allocation_bound_exceeded", lambda: source.read(workspace.CHUNK + 1))
        self.assertEqual(b"data", source.read())
        original = workspace.extract_streamed
        constructor = zipfile.ZipFile

        def corrupt(evidence, destination, plan):
            # Simulate archive metadata changing after the shared validator.
            path = evidence.path / bundle.ZIP_NAME
            def change_at_constructor(*args, **kwargs):
                raw = path.read_bytes()
                end = bytearray(raw[-22:])
                struct.pack_into("<L", end, 12, workspace.CHUNK * 2)
                path.write_bytes(raw[:-22] + b"x" * (workspace.CHUNK * 2) + end)
                return constructor(*args, **kwargs)

            with mock.patch.object(bundle, "verify_zip"), mock.patch.object(zipfile, "ZipFile", side_effect=change_at_constructor):
                return original(evidence, destination, plan)

        with mock.patch.object(workspace, "extract_streamed", side_effect=corrupt):
            self.error("zip_read_allocation_bound_exceeded", self.prepare)
        self.assertFalse(self.output.exists())

    def test_cli_has_small_sanitized_output_and_no_signature_validity_claim(self):
        stream = io.StringIO()
        with contextlib.redirect_stdout(stream):
            code = workspace.main(["prepare", "--review-directory", str(self.review), "--output", str(self.output)])
        self.assertEqual(0, code)
        data = json.loads(stream.getvalue())
        self.assertEqual(30, data["missingSignatureCount"])
        self.assertNotIn(str(self.fixture.project), stream.getvalue())
        self.assertTrue(all(value is False for value in data["controls"].values()))
        stream = io.StringIO()
        with contextlib.redirect_stdout(stream):
            code = workspace.main(["check", "--directory", str(self.output / "missing-secret-fixture")])
        self.assertEqual(2, code)
        self.assertNotIn("missing-secret-fixture", stream.getvalue())


if __name__ == "__main__":
    unittest.main()
