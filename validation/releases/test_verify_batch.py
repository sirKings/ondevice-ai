"""Complete verification with disposable TEST-ONLY keys and a checked-workspace contract.

The workspace tool's separate fixtures own Maven/audit validation. These tests
mock only that validated snapshot boundary and perform real signature checks.
"""

import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import test_verify_signatures as fixtures
import verify_signatures as verifier


class BatchSignatureTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # A local derived fixture avoids rediscovering/rerunning the imported
        # single-payload TestCase and gives this suite independent cleanup state.
        cls.fixture = type("DisposableBatchFixture", (fixtures.SignatureTests,), {})
        cls.addClassCleanup(cls.fixture.doClassCleanups)
        cls.fixture.setUpClass()

    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="batch-case-", dir=self.fixture.root)
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.public = self.root / "public.asc"
        self.public.write_bytes(self.fixture.certificate)
        self.payloads = []
        self.signatures = []
        for name in ("one.jar", "two.pom"):
            target = self.root / "repository" / name
            target.parent.mkdir(exist_ok=True)
            target.write_bytes(self.fixture.payload.read_bytes())
            signature = target.with_name(target.name + ".asc")
            signature.write_bytes(self.fixture.signature.read_bytes())
            self.payloads.append({"path": name, "workspacePath": "repository/" + name,
                                  "signaturePath": "repository/" + name + ".asc",
                                  "sizeBytes": target.stat().st_size,
                                  "sha256": hashlib.sha256(target.read_bytes()).hexdigest()})
            self.signatures.append({"path": "repository/" + name + ".asc", "sizeBytes": signature.stat().st_size,
                                    "sha256": hashlib.sha256(signature.read_bytes()).hexdigest()})
        self.snapshot = {"expectedPrimaryFingerprint": self.fixture.primary, "payloads": self.payloads,
                         "unverifiedSignatures": self.signatures, "requiredSignatureCount": 2,
                         "presentUnverifiedSignatureCount": 2, "missingSignatureCount": 0,
                         "workspaceManifestSha256": "1" * 64, "workspaceSnapshotSha256": "2" * 64}

    def verify(self, snapshot=None, public=None, expected=None):
        with mock.patch.object(verifier.workspace_files, "check", return_value=snapshot or self.snapshot):
            return verifier.verify_all_workspace(self.root, public or self.public, expected or self.fixture.primary)

    def refresh_signature(self, index, raw):
        path = self.root / self.signatures[index]["path"]
        path.write_bytes(raw)
        self.signatures[index].update(sizeBytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())

    def test_all_payloads_use_one_key_load_and_two_complete_workspace_checks(self):
        with mock.patch.object(verifier.workspace_files, "check", return_value=self.snapshot) as checker, \
                mock.patch.object(verifier, "load_certificate", wraps=verifier.load_certificate) as loader, \
                mock.patch.object(verifier, "check_loaded_certificate", wraps=verifier.check_loaded_certificate) as current, \
                mock.patch.object(verifier, "_run", wraps=verifier._run) as commands:
            result = verifier.verify_all_workspace(self.root, self.public, self.fixture.primary)
        self.assertEqual(1, loader.call_count)
        self.assertEqual(2, current.call_count)
        self.assertEqual(2, checker.call_count)
        self.assertEqual(2, sum("--verify" in call.args[2] for call in commands.call_args_list))
        self.assertEqual("all-workspace-signatures-verified", result["status"])
        self.assertEqual((2, 2), (result["requiredSignatureCount"], result["verifiedPayloadCount"]))
        self.assertTrue(result["allExpectedSignaturesVerified"])
        self.assertTrue(result["signatureVerified"])
        for field in ("uploadReady", "publicationAuthorized", "publicationPerformed", "signingPerformed",
                      "networkAccess", "userKeyringAccess", "certificateFreshnessVerified"):
            self.assertFalse(result[field])
        self.assertEqual(self.fixture.primary, result["primaryFingerprint"])
        self.assertEqual(64, len(result["verifiedSignaturesSha256"]))
        self.assertNotIn("TEST ONLY", str(result))
        self.assertNotIn(str(self.root), str(result))

    def test_missing_extra_duplicate_or_empty_inventory_fails_before_crypto(self):
        variants = []
        missing = copy.deepcopy(self.snapshot)
        missing.update(unverifiedSignatures=missing["unverifiedSignatures"][:1],
                       presentUnverifiedSignatureCount=1, missingSignatureCount=1)
        variants.append(missing)
        extra = copy.deepcopy(self.snapshot)
        extra["unverifiedSignatures"][1]["path"] = "repository/unselected.jar.asc"
        variants.append(extra)
        duplicate = copy.deepcopy(self.snapshot)
        duplicate["unverifiedSignatures"][1] = duplicate["unverifiedSignatures"][0]
        variants.append(duplicate)
        empty = copy.deepcopy(self.snapshot)
        empty["unverifiedSignatures"][1]["sizeBytes"] = 0
        variants.append(empty)
        for snapshot in variants:
            with self.subTest(snapshot=snapshot), \
                    mock.patch.object(verifier, "load_certificate", side_effect=AssertionError("No crypto before exact inventory")):
                with self.assertRaises(verifier.SignatureError):
                    self.verify(snapshot=snapshot)

    def test_empty_payload_list_and_boolean_counts_cannot_claim_completeness(self):
        for snapshot in ({**self.snapshot, "payloads": [], "unverifiedSignatures": []},
                         {**self.snapshot, "missingSignatureCount": False}):
            with self.subTest(snapshot=snapshot):
                with self.assertRaisesRegex(verifier.SignatureError, "all_expected_signatures_required"):
                    self.verify(snapshot=snapshot)

    def test_full_primary_pin_is_required_before_crypto(self):
        for pin in (None, "A" * 40):
            with self.subTest(pin=pin), \
                    mock.patch.object(verifier, "load_certificate", side_effect=AssertionError("No crypto without pin")):
                with self.assertRaisesRegex(verifier.SignatureError, "workspace_primary_fingerprint_mismatch"):
                    self.verify(snapshot={**self.snapshot, "expectedPrimaryFingerprint": pin})
        with self.assertRaisesRegex(verifier.SignatureError, "full_primary_fingerprint_required"):
            self.verify(expected=self.fixture.primary[-16:])

    def test_frozen_payload_and_observed_signature_hashes_are_enforced(self):
        target = self.root / self.payloads[0]["workspacePath"]
        original = target.read_bytes()
        target.write_bytes(bytes([original[0] ^ 1]) + original[1:])
        with self.assertRaisesRegex(verifier.SignatureError, "payload_digest_mismatch"):
            self.verify()
        target.write_bytes(original)
        (self.root / self.signatures[0]["path"]).write_bytes(b"changed signature")
        with self.assertRaisesRegex(verifier.SignatureError, "observed_signature_binding_mismatch"):
            self.verify()

    def test_matching_frozen_hashes_cannot_hide_a_bad_cryptographic_signature(self):
        target = self.root / self.payloads[0]["workspacePath"]
        original = target.read_bytes()
        target.write_bytes(bytes([original[0] ^ 1]) + original[1:])
        self.payloads[0]["sha256"] = hashlib.sha256(target.read_bytes()).hexdigest()
        with self.assertRaisesRegex(verifier.SignatureError, "gpg_rejected_signature_or_certificate"):
            self.verify()

    def test_complete_checker_snapshot_mutation_fails_after_real_crypto(self):
        changed = {**self.snapshot, "workspaceSnapshotSha256": "3" * 64}
        with mock.patch.object(verifier.workspace_files, "check", side_effect=[self.snapshot, changed]):
            with self.assertRaisesRegex(verifier.SignatureError, "workspace_changed_during_verification"):
                verifier.verify_all_workspace(self.root, self.public, self.fixture.primary)

    def test_certificate_or_verified_input_mutation_is_detected(self):
        original_run = verifier._run
        for kind in ("certificate", "signature"):
            with self.subTest(kind=kind):
                self.public.write_bytes(self.fixture.certificate)
                for index in range(2):
                    self.refresh_signature(index, self.fixture.signature.read_bytes())
                changed = False
                def mutate(binary, home, arguments, **kwargs):
                    nonlocal changed
                    result = original_run(binary, home, arguments, **kwargs)
                    if "--verify" in arguments and not changed:
                        changed = True
                        target = self.public if kind == "certificate" else self.root / self.signatures[0]["path"]
                        target.write_bytes(target.read_bytes() + b"\n")
                    return result
                with mock.patch.object(verifier, "_run", side_effect=mutate):
                    with self.assertRaises(verifier.SignatureError):
                        self.verify()

    def test_expired_or_revoked_public_certificate_rejects_the_entire_workspace(self):
        home = self.fixture.make_home("batch-expired")
        self.fixture.generate(home, self.fixture.now - 10 * 86400, "1d")
        owner = self.fixture.find_fingerprint(home)
        expired = self.root / "expired-public.asc"
        expired.write_bytes(self.fixture.command(home, ["--armor", "--export", owner]))
        with self.assertRaises(verifier.SignatureError):
            self.verify(snapshot={**self.snapshot, "expectedPrimaryFingerprint": owner}, public=expired, expected=owner)
        home = self.fixture.make_home("batch-revoked")
        self.fixture.command(home, ["--import", str(self.public)])
        raw = (self.fixture.home / "openpgp-revocs.d" / (self.fixture.primary + ".rev")).read_bytes()
        begin = raw.index(b":-----BEGIN PGP PUBLIC KEY BLOCK-----")
        revocation = self.root / "revocation.asc"
        revocation.write_bytes(raw[begin + 1:])
        self.fixture.command(home, ["--import", str(revocation)])
        revoked = self.root / "revoked-public.asc"
        revoked.write_bytes(self.fixture.command(home, ["--armor", "--export", self.fixture.primary]))
        with self.assertRaises(verifier.SignatureError):
            self.verify(public=revoked)

    def test_key_or_signature_expiring_before_completion_cannot_pass(self):
        completed = self.fixture.now + 20 * 86400
        with mock.patch.object(verifier.time, "time", side_effect=[self.fixture.now] * 4 + [completed]):
            with self.assertRaisesRegex(verifier.SignatureError, "finite_current_certificate_expiry_required"):
                self.verify()
        expiring = self.root / "expiring.asc"
        self.fixture.sign(self.fixture.home, self.fixture.primary, expiring, self.fixture.now - 60, expires="1d")
        for index in range(2):
            self.refresh_signature(index, expiring.read_bytes())
        with mock.patch.object(verifier.time, "time", side_effect=[self.fixture.now] * 4 + [self.fixture.now + 2 * 86400]):
            with self.assertRaisesRegex(verifier.SignatureError, "signature_expired_during_verification"):
                self.verify()

    def test_wallclock_advancing_during_the_final_gpg_check_is_revalidated(self):
        original_check = verifier.check_loaded_certificate
        for kind, completed, expected in (("key", self.fixture.now + 20 * 86400, "finite_current_certificate_expiry_required"),
                                           ("signature", self.fixture.now + 2 * 86400, "signature_expired_during_verification")):
            with self.subTest(kind=kind):
                if kind == "signature":
                    expiring = self.root / "final-check-expiring.asc"
                    self.fixture.sign(self.fixture.home, self.fixture.primary, expiring, self.fixture.now - 60, expires="1d")
                    for index in range(2):
                        self.refresh_signature(index, expiring.read_bytes())
                clock = [self.fixture.now]
                def delayed_final_check(*args, **kwargs):
                    result = original_check(*args, **kwargs)
                    if kwargs.get("include_records"):
                        clock[0] = completed
                    return result
                with mock.patch.object(verifier, "check_loaded_certificate", side_effect=delayed_final_check), \
                        mock.patch.object(verifier.time, "time", side_effect=lambda: clock[0]):
                    with self.assertRaisesRegex(verifier.SignatureError, expected):
                        self.verify()

    def test_certificate_mutation_during_the_final_gpg_check_is_detected(self):
        original_check = verifier.check_loaded_certificate
        def mutate(*args, **kwargs):
            result = original_check(*args, **kwargs)
            if kwargs.get("include_records"):
                self.public.write_bytes(self.public.read_bytes() + b"\n")
            return result
        with mock.patch.object(verifier, "check_loaded_certificate", side_effect=mutate):
            with self.assertRaises(verifier.SignatureError):
                self.verify()

    def test_bounds_and_deadline_are_enforced(self):
        with mock.patch.object(verifier.bundle, "MAX_SELECTED_BYTES", 1):
            with self.assertRaisesRegex(verifier.SignatureError, "selected_payload_bound_exceeded"):
                self.verify()
        with mock.patch.object(verifier, "MAX_BATCH_SECONDS", 0):
            with self.assertRaisesRegex(verifier.SignatureError, "signature_batch_timeout"):
                self.verify()
        original_check = verifier.check_loaded_certificate
        original_clock = verifier.time.monotonic
        checks, expired = 0, False
        def delayed_final_check(*args, **kwargs):
            nonlocal checks, expired
            result = original_check(*args, **kwargs)
            checks += 1
            expired = checks == 2
            return result
        def clock():
            return original_clock() + (verifier.MAX_BATCH_SECONDS + 1 if expired else 0)
        with mock.patch.object(verifier, "check_loaded_certificate", side_effect=delayed_final_check), \
                mock.patch.object(verifier.time, "monotonic", side_effect=clock):
            with self.assertRaisesRegex(verifier.SignatureError, "signature_batch_timeout"):
                self.verify()
        escaped = copy.deepcopy(self.snapshot)
        escaped["payloads"][0]["workspacePath"] = "../artifact.bin"
        with self.assertRaisesRegex(verifier.SignatureError, "invalid_frozen_payload_plan"):
            self.verify(snapshot=escaped)

    def test_cli_is_metadata_only_and_keeps_publication_flags_false(self):
        output = io.StringIO()
        with mock.patch.object(verifier.workspace_files, "check", return_value=self.snapshot), contextlib.redirect_stdout(output):
            code = verifier.main(["verify-all", "--workspace", str(self.root), "--public-key", str(self.public),
                                  "--expected-primary-fingerprint", self.fixture.primary])
        self.assertEqual(0, code)
        result = json.loads(output.getvalue())
        self.assertTrue(result["allExpectedSignaturesVerified"])
        self.assertFalse(result["uploadReady"])
        self.assertFalse(result["publicationAuthorized"])
        self.assertNotIn("TEST ONLY", output.getvalue())
        self.assertNotIn(str(self.root), output.getvalue())


if __name__ == "__main__":
    unittest.main()
