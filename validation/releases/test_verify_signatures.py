"""Public-only verifier tests; private keys exist only in disposable TEST-ONLY homes."""

import base64
import contextlib
import copy
import hashlib
import io
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest
from unittest import mock

import verify_signatures as verifier


def armored(label, raw):
    return ("-----BEGIN " + label + "-----\n\n" + base64.b64encode(raw).decode()
            + "\n-----END " + label + "-----\n").encode()


def packet(tag, raw):
    return bytes([192 | tag, 255]) + len(raw).to_bytes(4, "big") + raw


class SignatureTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.gpg = shutil.which("gpg")
        if not cls.gpg:
            raise unittest.SkipTest("GnuPG is unavailable")
        cls.temporary = tempfile.TemporaryDirectory(prefix="sv-", dir="/private/tmp" if Path("/private/tmp").is_dir() else None)
        cls.root = Path(cls.temporary.name).resolve()
        cls.homes = []
        cls.addClassCleanup(cls.temporary.cleanup)
        cls.addClassCleanup(cls.cleanup_homes)
        cls.now = int(time.time())
        cls.home = cls.make_home("primary")
        cls.generate(cls.home, cls.now - 2 * 86400, "10d")
        cls.primary = cls.find_fingerprint(cls.home)
        cls.certificate = cls.command(cls.home, ["--armor", "--export", cls.primary])
        cls.public_path = cls.root / "public.asc"
        cls.public_path.write_bytes(cls.certificate)
        cls.payload = cls.root / "artifact.bin"
        cls.payload.write_bytes(b"ONDEVICE-AI TEST-ONLY frozen payload\n")
        cls.payload_hash = hashlib.sha256(cls.payload.read_bytes()).hexdigest()
        cls.signature = cls.root / "artifact.asc"
        cls.sign(cls.home, cls.primary, cls.signature, cls.now - 86400)

    @classmethod
    def make_home(cls, name):
        home = cls.root / name
        home.mkdir(mode=0o700)
        cls.homes.append(home)
        return home

    @classmethod
    def environment(cls, home):
        return {"PATH": "/usr/bin:/bin:/opt/homebrew/bin", "LC_ALL": "C", "GNUPGHOME": str(home)}

    @classmethod
    def command(cls, home, arguments, at=None):
        command = [cls.gpg, "--no-options", "--homedir", str(home), "--batch", "--yes", "--no-tty"]
        if at is not None:
            command += ["--faked-system-time", str(at) + "!"]
        result = subprocess.run(command + arguments, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                env=cls.environment(home), timeout=45, check=False)
        if result.returncode:
            raise RuntimeError("TEST-ONLY GnuPG fixture operation failed")
        return result.stdout

    @classmethod
    def generate(cls, home, at, expiry):
        cls.command(home, ["--pinentry-mode", "loopback", "--passphrase", "", "--cert-digest-algo", "SHA256",
                           "--quick-generate-key", "ONDEVICE-AI TEST ONLY", "rsa3072", "cert,sign", expiry], at=at)

    @classmethod
    def find_fingerprint(cls, home):
        raw = cls.command(home, ["--with-colons", "--with-fingerprint", "--list-keys"])
        return next(line.split(b":")[9].decode() for line in raw.splitlines() if line.startswith(b"fpr:"))

    @classmethod
    def sign(cls, home, signer, output, at, expires=None):
        args = ["--pinentry-mode", "loopback", "--passphrase", "", "--digest-algo", "SHA256", "--local-user", signer + "!"]
        if expires:
            args += ["--default-sig-expire", expires]
        cls.command(home, args + ["--armor", "--detach-sign", "--output", str(output), str(cls.payload)], at=at)

    @classmethod
    def cleanup_homes(cls):
        program = shutil.which("gpgconf")
        if program:
            for home in cls.homes:
                subprocess.run([program, "--homedir", str(home), "--kill", "gpg-agent"], env=cls.environment(home),
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5, check=False)

    def verify(self, **changes):
        arguments = {"payload": self.payload, "detached": self.signature, "public_key": self.public_path,
                     "expected_primary_fingerprint": self.primary, "expected_sha256": self.payload_hash,
                     "expected_size": self.payload.stat().st_size}
        arguments.update(changes)
        return verifier.verify_one(**arguments)

    def test_primary_public_inspection_and_exact_detached_signature_pass(self):
        inspection = verifier.inspect_key(self.public_path, self.primary)
        self.assertEqual(self.primary, inspection["primaryFingerprint"])
        self.assertEqual(3072, inspection["keyBits"])
        self.assertFalse(inspection["signatureVerified"])
        self.assertEqual(0, inspection["verifiedPayloadCount"])
        result = self.verify()
        self.assertTrue(result["signatureVerified"])
        self.assertEqual(self.primary, result["signerFingerprint"])
        self.assertEqual("SHA256", result["signatureDigest"])
        self.assertFalse(result["uploadReady"])
        self.assertNotIn("TEST ONLY", str(result))

    def test_payload_binding_tamper_and_wrong_primary_fail(self):
        with self.assertRaises(verifier.SignatureError):
            self.verify(expected_sha256="0" * 64)
        with self.assertRaises(verifier.SignatureError):
            self.verify(expected_primary_fingerprint="A" * 40)
        changed = self.root / "changed.bin"
        changed.write_bytes(self.payload.read_bytes() + b"tampered")
        with self.assertRaises(verifier.SignatureError):
            self.verify(payload=changed, expected_sha256=hashlib.sha256(changed.read_bytes()).hexdigest(), expected_size=changed.stat().st_size)

    def test_missing_and_empty_signature_never_verify(self):
        with self.assertRaises(OSError):
            self.verify(detached=self.root / "missing.asc")
        empty = self.root / "empty.asc"
        empty.write_bytes(b"")
        with self.assertRaises(verifier.SignatureError):
            self.verify(detached=empty)

    def test_secret_tags_armor_and_unsupported_lengths_stop_before_home_or_gpg(self):
        samples = [armored("PGP PRIVATE KEY BLOCK", b"authored marker"),
                   armored("PGP PUBLIC KEY BLOCK", packet(5, b"authored marker")),
                   armored("PGP PUBLIC KEY BLOCK", packet(6, b"\x04\0\0\0\1\1") + packet(7, b"authored marker")),
                   armored("PGP PUBLIC KEY BLOCK", bytes([0x94, 1, 0])),
                   armored("PGP PUBLIC KEY BLOCK", bytes([0xC6, 224, 0])),
                   armored("PGP PUBLIC KEY BLOCK", bytes([0x9B, 0])),
                   armored("PGP PUBLIC KEY BLOCK", bytes([0xC6, 255, 0, 2, 0, 0, 1]))]
        for index, raw in enumerate(samples):
            with self.subTest(index=index):
                path = self.root / f"rejected-{index}.asc"
                path.write_bytes(raw)
                with mock.patch.object(verifier.tempfile, "TemporaryDirectory", side_effect=AssertionError("Must reject before writing input")), \
                        mock.patch.object(verifier, "_run", side_effect=AssertionError("Must reject before GPG")):
                    with self.assertRaises(verifier.SignatureError):
                        verifier.inspect_key(path, self.primary)

    def test_wrong_label_multiple_primary_and_weak_signature_are_rejected(self):
        with self.assertRaises(verifier.SignatureError):
            verifier.public_certificate(armored("PGP SIGNATURE", packet(6, b"123456")))
        primary = packet(6, b"\x04\0\0\0\1\1")
        with self.assertRaises(verifier.SignatureError):
            verifier.public_certificate(armored("PGP PUBLIC KEY BLOCK", primary + primary + packet(13, b"TEST")))
        with self.assertRaises(verifier.SignatureError):
            verifier.detached_signature(armored("PGP SIGNATURE", packet(2, b"\x04\0\1\2" + bytes(8))))

    def test_expired_key_and_signature_are_rejected(self):
        home = self.make_home("expired")
        self.generate(home, self.now - 10 * 86400, "1d")
        owner = self.find_fingerprint(home)
        path = self.root / "expired-public.asc"
        path.write_bytes(self.command(home, ["--armor", "--export", owner]))
        with self.assertRaises(verifier.SignatureError):
            verifier.inspect_key(path, owner)
        expired = self.root / "expired-signature.asc"
        self.sign(self.home, self.primary, expired, self.now - 86400 - 3600, expires="1d")
        with self.assertRaises(verifier.SignatureError):
            self.verify(detached=expired)

    def test_revoked_primary_and_valid_signing_subkey_are_rejected(self):
        home = self.make_home("revoked-public")
        self.command(home, ["--import", str(self.public_path)])
        revocation = (self.home / "openpgp-revocs.d" / (self.primary + ".rev")).read_bytes()
        begin = revocation.index(b":-----BEGIN PGP PUBLIC KEY BLOCK-----")
        path = self.root / "revocation.asc"
        path.write_bytes(revocation[begin + 1:])
        self.command(home, ["--import", str(path)])
        public = self.root / "revoked-public.asc"
        public.write_bytes(self.command(home, ["--armor", "--export", self.primary]))
        with self.assertRaises(verifier.SignatureError):
            verifier.inspect_key(public, self.primary)
        self.command(self.home, ["--pinentry-mode", "loopback", "--passphrase", "", "--quick-add-key", self.primary,
                                 "rsa3072", "sign", "5d"], at=self.now - 86400)
        listed = self.command(self.home, ["--with-colons", "--with-fingerprint", "--with-subkey-fingerprint", "--list-keys"])
        subkey = [line.split(b":")[9].decode() for line in listed.splitlines() if line.startswith(b"fpr:")][-1]
        public = self.root / "subkey-public.asc"
        public.write_bytes(self.command(self.home, ["--armor", "--export", self.primary]))
        signature = self.root / "subkey-signature.asc"
        self.sign(self.home, subkey, signature, self.now - 3600)
        with self.assertRaisesRegex(verifier.SignatureError, "subkey_signing_unsupported"):
            self.verify(detached=signature, public_key=public)

    def test_fingerprint_machine_status_and_key_lifetime_are_strict(self):
        with self.assertRaises(verifier.SignatureError):
            verifier.fingerprint(self.primary[-16:])
        with self.assertRaises(verifier.SignatureError):
            verifier.validate_signature_status(b"[GNUPG:] GOODSIG 1234 DO NOT PRINT\n", self.primary, set(), self.now)
        with self.assertRaises(verifier.SignatureError):
            verifier.validate_signature_status(b"[GNUPG:] REVKEYSIG 1234 DO NOT PRINT\n", self.primary, set(), self.now)
        actual = verifier.validate_signature_status
        for created in (self.now - 3 * 86400, self.now + 20 * 86400):
            with self.subTest(created=created):
                def altered(*args):
                    result = actual(*args)
                    result["signatureCreatedAt"] = created
                    return result
                with mock.patch.object(verifier, "validate_signature_status", side_effect=altered):
                    with self.assertRaisesRegex(verifier.SignatureError, "signature_outside_key_validity"):
                        self.verify()

    def test_input_mutation_symlink_fifo_hardlink_and_bounds_fail(self):
        mutable = self.root / "mutable-public.asc"
        mutable.write_bytes(self.certificate)
        original = verifier.load_certificate
        def mutate(*args):
            result = original(*args)
            mutable.write_bytes(self.certificate + b"\n")
            return result
        with mock.patch.object(verifier, "load_certificate", side_effect=mutate):
            with self.assertRaises(Exception):
                verifier.inspect_key(mutable, self.primary)
        link = self.root / "public-link.asc"
        link.symlink_to(self.public_path)
        with self.assertRaises(Exception):
            verifier.file_snapshot(link, verifier.MAX_CERT_BYTES)
        fifo = self.root / "input-fifo"
        os.mkfifo(fifo)
        with self.assertRaises(verifier.SignatureError):
            verifier.file_snapshot(fifo, 100)
        hardlink = self.root / "public-hardlink.asc"
        os.link(self.public_path, hardlink)
        try:
            with self.assertRaises(verifier.SignatureError):
                verifier.file_snapshot(hardlink, verifier.MAX_CERT_BYTES)
        finally:
            hardlink.unlink()
        with self.assertRaises(verifier.SignatureError):
            verifier.file_snapshot(self.public_path, 1)

    def test_cli_inspection_is_metadata_only_and_missing_signature_scope_is_not_all(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = verifier.main(["inspect-key", "--public-key", str(self.public_path), "--expected-primary-fingerprint", self.primary])
        self.assertEqual(0, code)
        self.assertNotIn("TEST ONLY", output.getvalue())
        self.assertNotIn(str(self.root), output.getvalue())
        self.assertIn('"verifiedPayloadCount": 0', output.getvalue())

    def test_swap_after_stat_is_nofollow_and_nonblocking(self):
        original_read = verifier.workspace_files.Directory.read_file
        original_open = os.open
        for kind in ("symlink", "fifo"):
            with self.subTest(kind=kind):
                path = self.root / ("swapped-" + kind)
                path.write_bytes(b"public input")
                def swapped(directory, name, maximum, **kwargs):
                    path.unlink()
                    if kind == "symlink":
                        path.symlink_to(self.public_path)
                    else:
                        os.mkfifo(path)
                    return original_read(directory, name, maximum, **kwargs)
                def guarded_open(name, flags, *args, **kwargs):
                    if name == path.name and "dir_fd" in kwargs:
                        self.assertTrue(flags & os.O_NOFOLLOW)
                        self.assertTrue(flags & os.O_NONBLOCK)
                    return original_open(name, flags, *args, **kwargs)
                with mock.patch.object(verifier.workspace_files.Directory, "read_file", autospec=True, side_effect=swapped), \
                        mock.patch.object(os, "open", side_effect=guarded_open):
                    with self.assertRaises((OSError, verifier.workspace_files.WorkspaceError)):
                        verifier.file_snapshot(path, 100)

    def test_workspace_cli_pins_selection_and_compares_complete_checker_snapshot(self):
        root = self.root / "workspace"
        target = root / "repository" / "example.jar"
        target.parent.mkdir(parents=True)
        target.write_bytes(self.payload.read_bytes())
        signature = target.with_name(target.name + ".asc")
        signature.write_bytes(self.signature.read_bytes())
        snapshot = {"expectedPrimaryFingerprint": self.primary,
                    "payloads": [{"path": "example.jar", "workspacePath": "repository/example.jar",
                                  "signaturePath": "repository/example.jar.asc", "sizeBytes": target.stat().st_size,
                                  "sha256": self.payload_hash}],
                    "unverifiedSignatures": [{"path": "repository/example.jar.asc", "sizeBytes": signature.stat().st_size,
                                              "sha256": hashlib.sha256(signature.read_bytes()).hexdigest()}],
                    "workspaceManifestSha256": "1" * 64, "workspaceSnapshotSha256": "2" * 64}
        with mock.patch.object(verifier.workspace_files, "check", return_value=snapshot) as checker:
            output = io.StringIO()
            with contextlib.redirect_stdout(output):
                code = verifier.main(["verify-one", "--workspace", str(root), "--payload", "example.jar",
                                      "--public-key", str(self.public_path), "--expected-primary-fingerprint", self.primary])
            self.assertEqual(0, code)
            self.assertIn('"verificationScope": "single-selected-payload"', output.getvalue())
            self.assertIn('"verifiedPayloadCount": 1', output.getvalue())
            self.assertEqual(2, checker.call_count)
        for pin in (None, "A" * 40):
            changed = {**snapshot, "expectedPrimaryFingerprint": pin}
            with mock.patch.object(verifier.workspace_files, "check", return_value=changed):
                with self.assertRaisesRegex(verifier.SignatureError, "workspace_primary_fingerprint_mismatch"):
                    verifier.verify_workspace(root, "example.jar", self.public_path, self.primary)
        with mock.patch.object(verifier.workspace_files, "check", return_value=snapshot):
            with self.assertRaisesRegex(verifier.SignatureError, "workspace_payload_not_selected"):
                verifier.verify_workspace(root, "unselected.jar", self.public_path, self.primary)
        for field, value, expected in (("workspacePath", "../artifact.bin", "unsafe_workspace_path"),
                                       ("signaturePath", "../artifact.asc", "unsafe_workspace_path"),
                                       ("sha256", "0" * 64, "payload_digest_mismatch")):
            changed = copy.deepcopy(snapshot)
            changed["payloads"][0][field] = value
            with mock.patch.object(verifier.workspace_files, "check", return_value=changed):
                with self.assertRaisesRegex(verifier.SignatureError, expected):
                    verifier.verify_workspace(root, "example.jar", self.public_path, self.primary)
        changed = copy.deepcopy(snapshot)
        changed["unverifiedSignatures"][0]["sha256"] = "0" * 64
        with mock.patch.object(verifier.workspace_files, "check", side_effect=[snapshot, changed]):
            with self.assertRaisesRegex(verifier.SignatureError, "workspace_changed_during_verification"):
                verifier.verify_workspace(root, "example.jar", self.public_path, self.primary)


if __name__ == "__main__":
    unittest.main()
