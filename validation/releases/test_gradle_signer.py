"""Core signer policy tests; opt-in crypto integration uses disposable TEST-ONLY keys."""

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

import verify_signatures as verifier


ROOT = Path(__file__).resolve().parents[2]
SIGNER = ROOT / "validation/releases/signer"


class SignerPolicyTests(unittest.TestCase):
    def test_only_core_plugin_and_own_settings_are_used(self):
        settings = (SIGNER / "settings.gradle.kts").read_text()
        build = (SIGNER / "build.gradle.kts").read_text()
        self.assertIn('rootProject.name = "ondevice-ai-release-signer"', settings)
        self.assertNotRegex(settings, r"\b(?:include|includeBuild|pluginManagement|dependencyResolutionManagement)\s*\(")
        self.assertRegex(build, r"plugins\s*\{\s*signing\s*\}")
        self.assertNotRegex(build, r"\b(?:repositories|dependencies|buildscript|apply)\s*[({]")
        self.assertEqual({"settings.gradle.kts", "build.gradle.kts", "gradle.properties"},
                         {p.name for p in SIGNER.iterdir() if p.name != ".gradle" and p.name != "build"})

    def test_secret_inputs_are_environment_only_and_follow_public_guards(self):
        build = (SIGNER / "build.gradle.kts").read_text()
        self.assertIn('System.getenv("MAVEN_SIGNING_KEY")', build)
        self.assertIn('System.getenv("MAVEN_SIGNING_PASSWORD")', build)
        last_public_guard = build.index('"signer_manifest_changed"')
        self.assertLess(last_public_guard, build.index('System.getenv("MAVEN_SIGNING_KEY")'))
        self.assertLess(last_public_guard, build.index('System.getenv("MAVEN_SIGNING_PASSWORD")'))
        self.assertNotIn('gradleProperty("MAVEN_SIGNING', build)
        self.assertNotRegex(build, r"\b(?:println|print|logger|exec|javaexec|ProcessBuilder)\s*[.(]")
        self.assertIn("useInMemoryPgpKeys(key, password)", build)

    def test_no_cache_daemon_or_heap_dump_opt_in_is_present(self):
        properties = dict(line.split("=", 1) for line in (SIGNER / "gradle.properties").read_text().splitlines() if line)
        for name in ("org.gradle.daemon", "org.gradle.caching", "org.gradle.configuration-cache",
                     "org.gradle.parallel", "org.gradle.vfs.watch"):
            self.assertEqual("false", properties[name])
        self.assertIn("-XX:-HeapDumpOnOutOfMemoryError", properties["org.gradle.jvmargs"])
        self.assertIn("-XX:-CreateCoredumpOnCrash", properties["org.gradle.jvmargs"])
        build = (SIGNER / "build.gradle.kts").read_text()
        self.assertIn("outputs.upToDateWhen { false }", build)
        self.assertIn("outputs.doNotCacheIf", build)

    def test_public_inputs_include_exact_manifest_fingerprint_and_payload_bindings(self):
        build = (SIGNER / "build.gradle.kts").read_text()
        for field in ("signing.workspace", "signing.expectedFingerprint", "signing.workspaceManifestSha256"):
            self.assertIn('gradleProperty("' + field + '")', build)
        for guard in ("signer_manifest_digest_mismatch", "signer_workspace_identity_mismatch",
                      "signer_payload_binding_mismatch", "signer_existing_signature_rejected",
                      "signer_hardlink_rejected", "signer_symlink_path_rejected"):
            self.assertIn(guard, build)
        self.assertIn("NOFOLLOW_LINKS", build)
        self.assertIn('setOf("asc", "md5", "sha1", "sha256", "sha512")', build)


@unittest.skipUnless(os.environ.get("ONDEVICE_TEST_GRADLE_SIGNER") == "1",
                     "Opt-in standalone Gradle/GPG fixture; ordinary CI does not run build tools in unit validation")
class SignerIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="sg-", dir="/private/tmp" if Path("/private/tmp").is_dir() else None)
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.home = self.root / "gpg"
        self.home.mkdir(mode=0o700)
        self.addCleanup(self.stop_agent)
        self.gpg = shutil.which("gpg")
        if not self.gpg:
            self.fail("Opt-in integration requires installed GnuPG")
        self.password = "test-only" + "-passphrase"
        self.gpg_command(["--pinentry-mode", "loopback", "--passphrase", self.password,
                          "--cert-digest-algo", "SHA256", "--quick-generate-key",
                          "ONDEVICE-AI TEST ONLY", "rsa3072", "cert,sign", "2d"])
        listing = self.gpg_command(["--with-colons", "--with-fingerprint", "--list-keys"])
        self.fingerprint = next(line.split(b":")[9].decode() for line in listing.splitlines() if line.startswith(b"fpr:"))
        self.public = self.root / "public.asc"
        self.public.write_bytes(self.gpg_command(["--armor", "--export", self.fingerprint]))
        self.private = self.gpg_command(["--pinentry-mode", "loopback", "--passphrase", self.password,
                                         "--armor", "--export-secret-keys", self.fingerprint]).decode("ascii")
        self.gradle_home = self.root / "gradle-home"
        self.gradle_home.mkdir(mode=0o700)
        version = "gradle-9.7.0-bin"
        cached = list((Path.home() / ".gradle/wrapper/dists" / version).glob("*/gradle-9.7.0"))
        if len(cached) != 1:
            self.fail("Opt-in integration requires the already verified pinned Gradle distribution")
        # Copy only the public wrapper distribution, never user init/config/cache data.
        source = cached[0].parent
        destination = self.gradle_home / "wrapper/dists" / version / source.name
        shutil.copytree(source, destination)
        self.project_cache = self.root / "project-cache"
        self.project_cache.mkdir(mode=0o700)

    def environment(self, *, secrets=False):
        env = {key: os.environ[key] for key in ("PATH", "HOME", "JAVA_HOME", "LANG", "LC_ALL") if key in os.environ}
        env["GRADLE_USER_HOME"] = str(self.gradle_home)
        if secrets:
            env["MAVEN_SIGNING_KEY"] = self.private
            env["MAVEN_SIGNING_PASSWORD"] = self.password
        return env

    def gpg_command(self, arguments):
        command = [self.gpg, "--no-options", "--homedir", str(self.home), "--batch", "--yes", "--no-tty"]
        env = {name: os.environ[name] for name in ("PATH", "HOME") if name in os.environ}
        env.update({"GNUPGHOME": str(self.home), "LC_ALL": "C"})
        run = subprocess.run(command + arguments, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                             env=env, timeout=60, check=False)
        if run.returncode:
            raise RuntimeError("TEST-ONLY GnuPG fixture operation failed; raw output suppressed")
        return run.stdout

    def stop_agent(self):
        program = shutil.which("gpgconf")
        if program:
            env = {name: os.environ[name] for name in ("PATH", "HOME") if name in os.environ}
            env.update({"GNUPGHOME": str(self.home), "LC_ALL": "C"})
            subprocess.run([program, "--homedir", str(self.home), "--kill", "gpg-agent"],
                           env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5, check=False)

    def gradle(self, arguments, *, secrets=False):
        command = [str(ROOT / "gradlew"), "-p", str(SIGNER), "--offline", "--no-daemon",
                   "--no-configuration-cache", "--no-build-cache", "--no-watch-fs", "--quiet",
                   "--project-cache-dir", str(self.project_cache)]
        return subprocess.run(command + arguments, env=self.environment(secrets=secrets), cwd=ROOT,
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=180, check=False)

    def workspace(self, name):
        root = self.root / name
        target = root / "repository/io/example/fixture/core/1.0/core-1.0.pom"
        target.parent.mkdir(mode=0o700, parents=True)
        raw = b"ONDEVICE-AI TEST-ONLY frozen payload\n"
        target.write_bytes(raw)
        relative = target.relative_to(root / "repository").as_posix()
        document = {"kind": "maven-local-signing-workspace", "status": "prepared-unverified",
                    "expectedPrimaryFingerprint": self.fingerprint, "controls": {"uploadReady": False},
                    "payloads": [{"path": relative, "workspacePath": "repository/" + relative,
                                  "signaturePath": "repository/" + relative + ".asc", "sizeBytes": len(raw),
                                  "sha256": hashlib.sha256(raw).hexdigest()}]}
        manifest = root / "workspace.json"
        manifest.write_text(json.dumps(document, sort_keys=True, indent=2) + "\n")
        return root, target, hashlib.sha256(manifest.read_bytes()).hexdigest()

    def args(self, workspace, digest, fingerprint=None):
        return ["signReleaseFiles", "-Psigning.workspace=" + str(workspace),
                "-Psigning.workspaceManifestSha256=" + digest,
                "-Psigning.expectedFingerprint=" + (fingerprint or self.fingerprint)]

    def test_help_real_crypto_and_public_guard_failures(self):
        self.assertEqual(0, self.gradle(["help"]).returncode, "Standalone help/prewarm failed; raw diagnostics suppressed")
        workspace, target, digest = self.workspace("valid")
        run = self.gradle(self.args(workspace, digest), secrets=True)
        self.assertEqual(0, run.returncode, "Standalone signing failed; secret-bearing diagnostics suppressed")
        signature = Path(str(target) + ".asc")
        self.assertTrue(signature.is_file())
        verified = verifier.verify_one(target, signature, self.public, self.fingerprint,
                                       hashlib.sha256(target.read_bytes()).hexdigest(), target.stat().st_size)
        self.assertTrue(verified["signatureVerified"])
        self.assertEqual(self.fingerprint, verified["signerFingerprint"])
        # The exact same workspace cannot overwrite an existing detached signature.
        self.assertNotEqual(0, self.gradle(self.args(workspace, digest), secrets=True).returncode)
        for name, mutate, fingerprint in (
            ("changed-payload", lambda path: path.write_bytes(b"tampered"), None),
            ("wrong-primary", lambda path: None, "A" * 40),
        ):
            root, path, manifest_hash = self.workspace(name)
            mutate(path)
            failed = self.gradle(self.args(root, manifest_hash, fingerprint), secrets=True)
            self.assertNotEqual(0, failed.returncode)
            self.assertFalse(Path(str(path) + ".asc").exists())
        root, path, manifest_hash = self.workspace("wrong-manifest")
        failed = self.gradle(self.args(root, "0" * 64), secrets=True)
        self.assertNotEqual(0, failed.returncode)
        self.assertFalse(Path(str(path) + ".asc").exists())
        root, path, manifest_hash = self.workspace("wrong-password")
        original_password = self.password
        self.password = "incorrect-test-password"
        try:
            wrong_password = self.gradle(self.args(root, manifest_hash), secrets=True)
        finally:
            self.password = original_password
        self.assertNotEqual(0, wrong_password.returncode)
        partial = Path(str(path) + ".asc")
        if partial.exists():
            with self.assertRaises(Exception):
                verifier.verify_one(path, partial, self.public, self.fingerprint,
                                    hashlib.sha256(path.read_bytes()).hexdigest(), path.stat().st_size)
        for returned in (run.stdout, failed.stdout, wrong_password.stdout):
            leaked = self.private.encode() in returned or self.password.encode() in returned
            leaked = leaked or self.private.splitlines()[0].encode() in returned
            self.assertFalse(leaked, "TEST-ONLY secret appeared in output; all diagnostic values suppressed")


if __name__ == "__main__":
    unittest.main()
