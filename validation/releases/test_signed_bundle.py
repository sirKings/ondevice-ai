"""Signed ZIP boundaries; crypto has a separate real disposable TEST-ONLY integration."""

import contextlib
import copy
import io
import json
from pathlib import Path
import stat
import unittest
from unittest import mock
import zipfile

import prepare_bundle as bundle
import signed_bundle as signed
import signing_workspace as workspace
import test_prepare_bundle as fixtures
import test_verify_signatures as crypto_fixtures
import verify_signatures as verifier


class SignedBundleTests(unittest.TestCase):
    def setUp(self):
        self.fixture = fixtures.BundleTests(methodName="runTest")
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.fixture.prepare()
        self.workspace = self.fixture.project / "build/workspace"
        self.output = self.fixture.project / "build/signed-review"
        self.public = self.fixture.project / "build/public.asc"
        self.public.write_bytes(b"authored public-verifier boundary fixture")
        self.expected = "A" * 40
        self.unsigned = workspace.prepare(self.fixture.output, self.workspace, self.expected)
        for row in self.unsigned["payloads"]:
            (self.workspace / row["signaturePath"]).write_bytes(b"opaque signature " + row["path"].encode())
        patcher = mock.patch.object(verifier, "verify_all_workspace", side_effect=self.verification)
        self.crypto = patcher.start()
        self.addCleanup(patcher.stop)

    def verification(self, directory, public, expected):
        checked = workspace.check(directory, True, expected)
        return {"status": "all-workspace-signatures-verified", "profile": "central-rsa-primary-v1",
                "signatureVerified": True, "allExpectedSignaturesVerified": True,
                "primaryFingerprint": expected, "certificateSha256": bundle.sha256(Path(public).read_bytes()),
                "requiredSignatureCount": checked["requiredSignatureCount"],
                "verifiedPayloadCount": checked["requiredSignatureCount"],
                "verifiedSignaturesSha256": bundle.sha256(bundle.json_bytes(checked["unverifiedSignatures"])),
                "workspaceManifestSha256": checked["workspaceManifestSha256"],
                "workspaceSnapshotSha256": checked["workspaceSnapshotSha256"],
                "verifiedWorkspaceCheckSha256": bundle.sha256(bundle.json_bytes(checked))}

    def prepare(self, output=None):
        return signed.prepare(self.workspace, self.public, self.expected, output or self.output)

    def check(self):
        return signed.check(self.output, self.workspace, self.public, self.expected)

    def assert_bundle_error(self, classification, operation):
        with self.assertRaises(bundle.BundleError) as raised:
            operation()
        self.assertEqual(classification, raised.exception.classification)

    def test_exact_maven_files_only_deterministic_and_never_upload_ready(self):
        plan = self.prepare()
        checked = self.check()
        self.assertEqual(plan, checked)
        self.assertEqual(signed.OUTPUT_NAMES, {p.name for p in self.output.iterdir()})
        records = plan["inputs"]["records"]
        self.assertEqual(30, plan["signatureVerification"]["verifiedPayloadCount"])
        self.assertEqual(180, len(records))
        self.assertEqual({"payload", "checksum", "signature"}, {row["role"] for row in records})
        self.assertTrue(all(value is False for value in plan["controls"].values()))
        self.assertNotIn(str(self.workspace), json.dumps(plan))
        with zipfile.ZipFile(self.output / signed.ZIP_NAME) as archive:
            self.assertEqual([row["path"] for row in records], archive.namelist())
            for row in records:
                self.assertTrue(row["path"].startswith("io/example/fixture/"))
                self.assertEqual((self.workspace / "repository" / row["path"]).read_bytes(), archive.read(row["path"]))
                self.assertNotIn(row["path"], {"workspace.json", "public.asc", "candidate.json", "verification.json"})
        other = self.fixture.project / "build/second-signed-review"
        again = self.prepare(other)
        self.assertEqual(plan, again)
        self.assertEqual((self.output / signed.ZIP_NAME).read_bytes(), (other / signed.ZIP_NAME).read_bytes())
        self.assertEqual(0o700, stat.S_IMODE(self.output.stat().st_mode))
        self.assertTrue(all(stat.S_IMODE(p.stat().st_mode) == 0o600 for p in self.output.iterdir()))

    def test_verification_failure_or_incomplete_verdict_never_creates_output(self):
        with mock.patch.object(verifier, "verify_all_workspace", side_effect=verifier.SignatureError("bad_signature")):
            with self.assertRaises(verifier.SignatureError):
                self.prepare()
        self.assertFalse(self.output.exists())
        result = self.verification(self.workspace, self.public, self.expected)
        for field, value in (("allExpectedSignaturesVerified", False), ("signatureVerified", False),
                             ("verifiedPayloadCount", 29), ("primaryFingerprint", "B" * 40),
                             ("verifiedWorkspaceCheckSha256", "0" * 64), ("certificateSha256", "0" * 64)):
            with self.subTest(field=field), mock.patch.object(verifier, "verify_all_workspace", return_value={**result, field: value}):
                with self.assertRaises(bundle.BundleError):
                    self.prepare()
                self.assertFalse(self.output.exists())

    def test_missing_signature_and_extra_workspace_file_are_rejected(self):
        target = self.workspace / self.unsigned["payloads"][0]["signaturePath"]
        raw = target.read_bytes()
        target.unlink()
        with self.assertRaisesRegex(verifier.SignatureError, "all_expected_signatures_required"):
            self.prepare()
        target.write_bytes(raw)
        extra = self.workspace / "repository/credentials.txt"
        extra.write_bytes(b"must never enter upload ZIP")
        self.assert_bundle_error("unexpected_workspace_entry", self.prepare)
        self.assertFalse(self.output.exists())

    def test_record_allowlist_must_match_the_cryptographically_bound_evidence(self):
        snapshot = workspace.check(self.workspace, True, self.expected)
        verification = self.verification(self.workspace, self.public, self.expected)
        review = copy.deepcopy(workspace.review_snapshot(self.workspace / workspace.EVIDENCE))
        review["files"][0]["sha256"] = "0" * 64
        with mock.patch.object(verifier, "verify_all_workspace", return_value=verification), \
                mock.patch.object(workspace, "check", return_value=snapshot), \
                mock.patch.object(workspace, "review_snapshot", return_value=review):
            self.assert_bundle_error("verified_evidence_binding_mismatch", self.prepare)
        self.assertFalse(self.output.exists())

    def test_existing_output_nested_workspace_and_symlink_ancestor_never_clobber(self):
        self.output.mkdir()
        marker = self.output / "keep"
        marker.write_bytes(b"preserved")
        self.assert_bundle_error("output_must_be_new", self.prepare)
        self.assertEqual(b"preserved", marker.read_bytes())
        self.assert_bundle_error("output_cannot_be_inside_workspace", lambda: self.prepare(self.workspace / "nested"))
        outside = self.fixture.project / "outside"
        outside.mkdir()
        link = self.fixture.project / "build/link"
        link.symlink_to(outside, target_is_directory=True)
        self.assert_bundle_error("symlink_path_rejected", lambda: self.prepare(link / "new"))
        self.assertFalse(any(outside.iterdir()))

    def test_source_mutation_during_copy_rejects_and_removes_only_owned_output(self):
        original = workspace.Directory.read_file
        changed = False

        def mutate(directory, name, *args, **kwargs):
            nonlocal changed
            result = original(directory, name, *args, **kwargs)
            if directory.path == self.workspace and name.startswith("repository/") and kwargs.get("collect") and self.output.exists() and not changed:
                changed = True
                target = self.workspace / name
                raw = target.read_bytes()
                target.write_bytes(bytes([raw[0] ^ 1]) + raw[1:])
            return result

        with mock.patch.object(workspace.Directory, "read_file", mutate), self.assertRaises(bundle.BundleError):
            self.prepare()
        self.assertTrue(changed)
        self.assertFalse(self.output.exists())

    def test_certificate_mutation_after_verification_rejects_output(self):
        original = signed.write_zip

        def mutate(*args):
            original(*args)
            self.public.write_bytes(b"a changed supplied certificate")

        with mock.patch.object(signed, "write_zip", mutate), self.assertRaises(verifier.SignatureError):
            self.prepare()
        self.assertFalse(self.output.exists())

    def test_output_ancestor_replacement_never_writes_outside_build(self):
        self.output = self.fixture.project / "build/parent/signed-review"
        outside = self.fixture.project / "outside"
        outside.mkdir()
        original = workspace.Directory.create_file
        changed = False

        def replace(directory, name):
            nonlocal changed
            if directory.path == self.output and not changed:
                changed = True
                self.output.parent.rename(self.output.parent.with_name("original-parent"))
                self.output.parent.symlink_to(outside, target_is_directory=True)
            return original(directory, name)

        with mock.patch.object(workspace.Directory, "create_file", replace), self.assertRaises(bundle.BundleError):
            self.prepare()
        self.assertTrue(changed)
        self.assertFalse(any(outside.iterdir()))

    def test_late_foreign_output_is_preserved(self):
        original = self.verification

        def introduce(*args):
            result = original(*args)
            self.output.mkdir()
            (self.output / "marker").write_bytes(b"preserve")
            return result

        with mock.patch.object(verifier, "verify_all_workspace", side_effect=introduce):
            self.assert_bundle_error("output_must_be_new", self.prepare)
        self.assertEqual(b"preserve", (self.output / "marker").read_bytes())

    def test_output_limit_applies_during_zip_writes(self):
        original = signed.write_zip

        def bounded(*args):
            with mock.patch.object(bundle, "MAX_ZIP_BYTES", 32):
                original(*args)

        with mock.patch.object(signed, "write_zip", bounded):
            self.assert_bundle_error("zip_size_bound_exceeded", self.prepare)
        self.assertFalse(self.output.exists())

    def test_archive_corruption_and_added_member_fail_even_with_updated_plan_digest(self):
        self.prepare()
        path = self.output / signed.ZIP_NAME
        with zipfile.ZipFile(path, "a") as archive:
            archive.writestr("private/unselected.txt", b"authored forbidden extra")
        plan_path = self.output / signed.PLAN_NAME
        plan = json.loads(plan_path.read_bytes())
        plan["zip"].update(sha256=bundle.sha256(path.read_bytes()), sizeBytes=path.stat().st_size)
        plan_path.write_bytes(bundle.json_bytes(plan))
        self.assert_bundle_error("invalid_zip_layout", self.check)

    def test_plan_traversal_control_claims_duplicates_and_extra_output_fail(self):
        self.prepare()
        path = self.output / signed.PLAN_NAME
        raw = path.read_bytes()
        for mutate in (lambda p: p["inputs"]["records"][0].update(path="../private"),
                       lambda p: p["controls"].update(uploadReady=True)):
            plan = json.loads(raw)
            mutate(plan)
            path.write_bytes(bundle.json_bytes(plan))
            self.assert_bundle_error("invalid_signed_plan", self.check)
        path.write_bytes(raw.replace(b'"schemaVersion": 1', b'"schemaVersion": 1, "schemaVersion": 1'))
        self.assert_bundle_error("duplicate_json_key", self.check)
        path.write_bytes(raw)
        (self.output / "unexpected.log").write_bytes(b"not an upload member")
        self.assert_bundle_error("unexpected_workspace_entry", self.check)

    def test_cli_reports_only_summary_and_closed_error(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = signed.main(["prepare", "--workspace", str(self.workspace), "--public-key", str(self.public),
                                "--expected-primary-fingerprint", self.expected, "--output", str(self.output)])
        self.assertEqual(0, code)
        self.assertNotIn(str(self.workspace), output.getvalue())
        self.assertEqual("signed-bundle-prepared", json.loads(output.getvalue())["status"])
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = signed.main(["prepare", "--workspace", str(self.workspace), "--public-key", str(self.public),
                                "--expected-primary-fingerprint", self.expected, "--output", str(self.output)])
        self.assertEqual(2, code)
        self.assertEqual("output_must_be_new", json.loads(output.getvalue())["classification"])


class RealSignedBundleTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.crypto = type("DisposableSignedBundleFixture", (crypto_fixtures.SignatureTests,), {})
        cls.addClassCleanup(cls.crypto.doClassCleanups)
        cls.crypto.setUpClass()

    def test_real_signatures_produce_checked_zip_and_wrong_payload_signature_stops_before_output(self):
        fixture = fixtures.BundleTests(methodName="runTest")
        fixture.setUp()
        self.addCleanup(fixture.doCleanups)
        fixture.prepare()
        selected = fixture.project / "build/workspace"
        public = fixture.project / "build/public.asc"
        public.write_bytes(self.crypto.certificate)
        snapshot = workspace.prepare(fixture.output, selected, self.crypto.primary)
        for row in snapshot["payloads"]:
            self.crypto.command(self.crypto.home,
                                ["--pinentry-mode", "loopback", "--passphrase", "", "--digest-algo", "SHA256",
                                 "--local-user", self.crypto.primary + "!", "--armor", "--detach-sign",
                                 "--output", str(selected / row["signaturePath"]), str(selected / row["workspacePath"])])
        output = fixture.project / "build/signed-upload"
        plan = signed.prepare(selected, public, self.crypto.primary, output)
        self.assertEqual(plan, signed.check(output, selected, public, self.crypto.primary))
        self.assertEqual(30, plan["signatureVerification"]["verifiedPayloadCount"])
        (selected / snapshot["payloads"][-1]["signaturePath"]).write_bytes(self.crypto.signature.read_bytes())
        rejected = fixture.project / "build/rejected"
        with self.assertRaises(verifier.SignatureError):
            signed.prepare(selected, public, self.crypto.primary, rejected)
        self.assertFalse(rejected.exists())


if __name__ == "__main__":
    unittest.main()
