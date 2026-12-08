"""Temporary Git fixtures only; no credentials, network, signing or source mutation."""

import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import source_state


class SourceStateTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repo = Path(temporary.name).resolve() / "repo"
        self.repo.mkdir()
        self.git("init", "-q")
        self.git("config", "user.email", "fixture@example.invalid")
        self.git("config", "user.name", "Fixture")
        (self.repo / ".gitignore").write_text("build/\n")
        (self.repo / "source.txt").write_text("authored fixture\n")
        self.git("add", ".")
        self.git("commit", "-qm", "fixture")
        self.sha = self.git("rev-parse", "HEAD").decode().strip()

    def git(self, *args):
        return subprocess.run(["git", "-C", str(self.repo), *args], check=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE).stdout

    def check(self, sha=None):
        return source_state.check(self.repo, sha or self.sha)

    def test_clean_exact_source_and_ignored_build_output(self):
        (self.repo / "build").mkdir()
        (self.repo / "build/result").write_text("ignored output")
        before = (self.repo / ".git/index").read_bytes()
        report = self.check()
        self.assertEqual("clean", report["status"])
        self.assertTrue(report["headMatches"] and report["stable"])
        self.assertEqual((0, 0), (report["trackedCount"], report["untrackedCount"]))
        self.assertEqual(before, (self.repo / ".git/index").read_bytes())

    def test_wrong_head_and_invalid_expected_sha_do_not_echo_values(self):
        self.assertEqual("source_head_mismatch", self.check("0" * 40)["classification"])
        secret = "private-value-do-not-echo"
        report = self.check(secret)
        self.assertEqual("full_source_sha_required", report["classification"])
        self.assertNotIn(secret, json.dumps(report))

    def test_tracked_staged_and_untracked_changes_fail_without_values(self):
        for staged in (False, True):
            with self.subTest(staged=staged):
                (self.repo / "source.txt").write_text("private content")
                if staged:
                    self.git("add", "source.txt")
                report = self.check()
                self.assertEqual("source_not_clean", report["classification"])
                self.assertEqual((1, 0), (report["trackedCount"], report["untrackedCount"]))
                self.assertNotIn("private content", json.dumps(report))
                self.git("reset", "--hard", "-q", self.sha)
        name = "private filename\nwith newline.txt"
        (self.repo / name).write_text("private content")
        report = self.check()
        self.assertEqual("source_not_clean", report["classification"])
        self.assertEqual((0, 1), (report["trackedCount"], report["untrackedCount"]))
        self.assertEqual(hashlib.sha256(os.fsencode(name)).hexdigest(), report["paths"][0]["path"]["sha256"])
        self.assertNotIn("private filename", json.dumps(report))

    def test_rename_parsing_and_path_metadata_are_bounded(self):
        self.git("mv", "source.txt", "renamed.txt")
        report = self.check()
        self.assertEqual(1, report["trackedCount"])
        self.assertEqual(hashlib.sha256(b"source.txt").hexdigest(), report["paths"][0]["originalPath"]["sha256"])
        raw = b"".join(b"?? file-" + str(i).encode() + b"\0" for i in range(100))
        metadata = source_state.status_metadata(raw)
        self.assertEqual(100, metadata["untrackedCount"])
        self.assertEqual(source_state.MAX_PATH_ROWS, len(metadata["paths"]))
        self.assertTrue(metadata["pathsTruncated"])
        for invalid in (b"?? incomplete", b"R  new\0", b"XX file\0", b"?? \0"):
            with self.assertRaises(source_state.SourceStateError):
                source_state.status_metadata(invalid)

    def test_source_or_head_mutation_during_check_is_rejected(self):
        original = source_state.git
        for head_change in (False, True):
            count = 0
            def mutate(repo, *args):
                nonlocal count
                result = original(repo, *args)
                if args[0] == "status":
                    count += 1
                    if count == 1:
                        (self.repo / "new.txt").write_text("changed during check")
                        if head_change:
                            self.git("add", "new.txt")
                            self.git("commit", "-qm", "second fixture")
                return result
            with self.subTest(head_change=head_change), mock.patch.object(source_state, "git", mutate):
                self.assertEqual("source_changed_during_check", self.check()["classification"])
            self.git("reset", "--hard", "-q", self.sha)
            (self.repo / "new.txt").unlink(missing_ok=True)

    def test_symlink_source_and_nonroot_are_rejected(self):
        link = self.repo.parent / "source-link"
        link.symlink_to(self.repo, target_is_directory=True)
        self.assertEqual("unsafe_source_path", source_state.check(link, self.sha)["classification"])
        (self.repo / "child").mkdir()
        self.assertEqual("source_must_be_repository_root", source_state.check(self.repo / "child", self.sha)["classification"])

    def test_new_report_cannot_clobber_escape_or_follow_symlinks(self):
        report = self.check()
        output = self.repo / "build/diagnostics/before.json"
        source_state.write_new_report(self.repo, output, report)
        self.assertEqual(report, json.loads(output.read_text()))
        self.assertEqual("clean", self.check()["status"])
        outside = self.repo.parent / "outside"
        outside.mkdir()
        (self.repo / "build/link").symlink_to(outside, target_is_directory=True)
        for bad in (output, self.repo / "outside.json", self.repo / "build/../outside.json",
                    self.repo / "build/link/report.json"):
            with self.subTest(bad=bad), self.assertRaises(source_state.SourceStateError):
                source_state.write_new_report(self.repo, bad, report)
        self.assertFalse((outside / "report.json").exists())

    def test_cli_preserves_rejection_report_without_echoing_paths_content_or_environment(self):
        (self.repo / "sensitive-name").write_text("sensitive-content")
        output = self.repo / "build/rejected.json"
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed), mock.patch.dict(os.environ, {"GIT_DIR": "sensitive-env"}):
            result = source_state.main(["--repo", str(self.repo), "--expected-sha", self.sha, "--output", str(output)])
        self.assertEqual(1, result)
        self.assertEqual("source_not_clean", json.loads(output.read_text())["classification"])
        for value in (str(self.repo), "sensitive-name", "sensitive-content", "sensitive-env"):
            self.assertNotIn(value, printed.getvalue())

    def test_git_failure_does_not_expose_stderr_or_exception_details(self):
        with mock.patch.object(subprocess, "run", side_effect=OSError("private command details")):
            report = self.check()
        self.assertEqual("git_command_failed", report["classification"])
        self.assertNotIn("private", json.dumps(report))


if __name__ == "__main__":
    unittest.main()
