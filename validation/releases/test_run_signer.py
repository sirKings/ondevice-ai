"""No actual keys or Gradle processes; prove credential and process boundaries."""

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import run_signer as signer


class SignerBoundaryTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.repo = self.root / "repo"
        self.workspace = self.repo / "build/workspace"
        self.workspace.mkdir(parents=True)
        self.gradle = self.root / "gradle"
        self.cache = self.root / "cache"
        for path in (self.gradle, self.cache):
            path.mkdir(mode=0o700)
        (self.gradle / "wrapper/dists").mkdir(parents=True)
        source = self.repo / "validation/releases/signer"
        source.mkdir(parents=True)
        for name in ("settings.gradle.kts", "build.gradle.kts", "gradle.properties"):
            (source / name).write_text("authored source fixture")
        for patch in (mock.patch.object(signer, "REPO", self.repo),
                      mock.patch.object(signer.bundle, "REPO", self.repo)):
            patch.start()
            self.addCleanup(patch.stop)
        self.key = "authored-test-only-key-marker"
        self.password = "authored-test-only-password-marker"
        self.environment = {"PATH": "/usr/bin:/bin", "HOME": str(self.root), "JAVA_HOME": "/test/jdk",
                            signer.KEY_ENV: self.key, signer.PASSWORD_ENV: self.password,
                            "JAVA_TOOL_OPTIONS": "untrusted flag", "JDK_JAVA_OPTIONS": "untrusted flag",
                            "GRADLE_OPTS": "untrusted flag", "JAVA_OPTS": "untrusted flag",
                            "GH_TOKEN": "authored-token-marker", "GITHUB_TOKEN": "authored-token-marker",
                            "PYTHONPATH": "untrusted path"}

    def call(self):
        return signer.run(self.workspace, "a" * 64, "B" * 40, self.gradle, self.cache)

    def test_child_receives_only_allowlisted_environment_and_fixed_arguments(self):
        observed = {}

        def child(command, **kwargs):
            observed.update(command=command, environment=dict(kwargs["env"]), options=kwargs)
            self.assertNotIn(signer.KEY_ENV, os.environ)
            self.assertNotIn(signer.PASSWORD_ENV, os.environ)
            process = mock.Mock()
            process.wait.return_value = 0
            return process

        with mock.patch.dict(os.environ, self.environment, clear=True), mock.patch.object(signer.subprocess, "Popen", side_effect=child):
            result = self.call()
        self.assertEqual({"PATH", "HOME", "JAVA_HOME", "LC_ALL", "LANG", "GRADLE_USER_HOME", "JAVA_OPTS", signer.KEY_ENV, signer.PASSWORD_ENV},
                         set(observed["environment"]))
        self.assertEqual(self.key, observed["environment"][signer.KEY_ENV])
        self.assertEqual(self.password, observed["environment"][signer.PASSWORD_ENV])
        self.assertEqual(str(self.root), observed["environment"]["HOME"])
        self.assertIn("-XX:-HeapDumpOnOutOfMemoryError", observed["environment"]["JAVA_OPTS"])
        self.assertIn("-XX:-CreateCoredumpOnCrash", observed["environment"]["JAVA_OPTS"])
        self.assertNotIn("untrusted", observed["environment"]["JAVA_OPTS"])
        self.assertNotIn(self.key, " ".join(observed["command"]))
        self.assertNotIn(self.password, " ".join(observed["command"]))
        for flag in ("--offline", "--no-daemon", "--no-configuration-cache", "--no-build-cache", "--no-watch-fs", "--quiet"):
            self.assertIn(flag, observed["command"])
        self.assertEqual(subprocess.DEVNULL, observed["options"]["stdout"])
        self.assertEqual(subprocess.DEVNULL, observed["options"]["stderr"])
        self.assertFalse(result["uploadReady"])
        self.assertNotIn(signer.KEY_ENV, observed["options"]["env"])

    def test_missing_or_oversized_secrets_fail_before_process_creation(self):
        for changes in ({signer.KEY_ENV: ""}, {signer.PASSWORD_ENV: ""},
                        {signer.KEY_ENV: "x" * (signer.MAX_KEY_CHARS + 1)},
                        {signer.PASSWORD_ENV: "x" * (signer.MAX_PASSWORD_CHARS + 1)}):
            with self.subTest(fields=list(changes)), mock.patch.dict(os.environ, {**self.environment, **changes}, clear=True), \
                    mock.patch.object(signer.subprocess, "Popen") as run:
                with self.assertRaises(signer.SignerError):
                    self.call()
                run.assert_not_called()

    def test_external_gradle_init_scripts_and_configuration_are_rejected(self):
        for name in ("init.gradle", "init.gradle.kts", "init.d", "gradle.properties"):
            with self.subTest(name=name):
                path = self.gradle / name
                path.write_text("authored fixture")
                try:
                    with mock.patch.object(signer.subprocess, "Popen") as run, self.assertRaisesRegex(signer.SignerError, "external_gradle_configuration_rejected"):
                        self.call()
                    run.assert_not_called()
                finally:
                    path.unlink()

    def test_unsafe_cache_locations_permissions_and_symlinks_fail(self):
        inside = self.repo / "cache"
        inside.mkdir(mode=0o700)
        with self.assertRaises(signer.SignerError):
            signer.private_external_directory(inside)
        self.cache.chmod(0o755)
        with self.assertRaises(signer.SignerError):
            self.call()
        self.cache.chmod(0o700)
        link = self.root / "cache-link"
        link.symlink_to(self.cache)
        with self.assertRaises(Exception):
            signer.private_external_directory(link)
        with self.assertRaisesRegex(signer.SignerError, "separate_private_caches_required"):
            signer.run(self.workspace, "a" * 64, "B" * 40, self.gradle, self.gradle)

    def test_failure_timeout_and_os_errors_do_not_echo_child_messages_or_secrets(self):
        for error in (subprocess.TimeoutExpired([self.key], 1, output=self.password), OSError(self.password), None):
            output = io.StringIO()
            process = mock.Mock()
            process.wait.return_value = 2
            process.wait.side_effect = error
            process.poll.return_value = 0
            with mock.patch.dict(os.environ, self.environment, clear=True), \
                    mock.patch.object(signer.subprocess, "Popen", return_value=process), contextlib.redirect_stdout(output):
                code = signer.main(["--workspace", str(self.workspace), "--manifest-sha256", "a" * 64,
                                    "--fingerprint", "B" * 40, "--gradle-home", str(self.gradle), "--project-cache", str(self.cache)])
            self.assertEqual(2, code)
            self.assertEqual("failed", json.loads(output.getvalue())["status"])
            self.assertNotIn(self.key, output.getvalue())
            self.assertNotIn(self.password, output.getvalue())

    def test_timeout_kills_the_child_process_group(self):
        process = mock.Mock(pid=123456)
        process.wait.side_effect = [subprocess.TimeoutExpired([], 1), 0]
        process.poll.return_value = None
        with mock.patch.dict(os.environ, self.environment, clear=True), \
                mock.patch.object(signer.subprocess, "Popen", return_value=process), \
                mock.patch.object(signer.os, "killpg") as kill:
            with self.assertRaisesRegex(signer.SignerError, "isolated_signer_timed_out"):
                self.call()
        kill.assert_called_once_with(process.pid, signer.signal.SIGKILL)

    def test_extra_signer_build_code_and_writable_cache_ancestors_are_rejected(self):
        extra = self.repo / "validation/releases/signer/buildSrc"
        extra.mkdir()
        with self.assertRaisesRegex(signer.SignerError, "unexpected_signer_source_entry"):
            self.call()
        extra.rmdir()
        self.root.chmod(0o777)
        try:
            with self.assertRaisesRegex(signer.SignerError, "writable_private_cache_ancestor_rejected"):
                self.call()
        finally:
            self.root.chmod(0o700)

    def test_public_identifiers_and_prewarming_are_required(self):
        for digest, fingerprint in (("short", "B" * 40), ("a" * 64, "short")):
            with self.assertRaises(signer.SignerError):
                signer.run(self.workspace, digest, fingerprint, self.gradle, self.cache)
        (self.gradle / "wrapper/dists").rmdir()
        with self.assertRaisesRegex(signer.SignerError, "prewarm_wrapper_without_secrets_first"):
            self.call()


if __name__ == "__main__":
    unittest.main()
