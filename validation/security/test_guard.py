"""Offline adversarial checks; fixture content is synthetic and never a credential."""

import copy
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import unittest
from unittest import mock

SPEC = importlib.util.spec_from_file_location("security_guard", Path(__file__).with_name("guard.py"))
guard = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(guard)


class GuardTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(dir=Path(tempfile.gettempdir()).resolve())
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.lock = guard.load_lock()

    def write_json(self, name, value):
        path = self.root / name
        path.write_text(json.dumps(value), encoding="utf-8")
        return path

    def repo(self, files=None):
        repo = self.root / "repo"
        repo.mkdir()
        self.git(repo, "init", "-q")
        self.git(repo, "config", "user.name", "fixture")
        self.git(repo, "config", "user.email", "fixture.invalid")
        for name, content in (files or {"source.txt": "reviewed prose\n"}).items():
            path = repo / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        self.commit(repo)
        return repo

    def git(self, repo, *args):
        result = subprocess.run(["git", "-C", str(repo), *args], env=guard.git_env(), stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
        self.assertEqual(0, result.returncode, "Fixture Git command failed")
        return result.stdout.decode().strip()

    def commit(self, repo):
        self.git(repo, "add", ".")
        self.git(repo, "commit", "-qm", "fixture")
        return self.git(repo, "rev-parse", "HEAD")

    def tiny_archive(self, special=None):
        lock = copy.deepcopy(self.lock)
        contents = {"gitleaks": b"fixture binary", "LICENSE": b"fixture license", "README.md": b"fixture readme"}
        entry = lock["platforms"]["darwin_arm64"]
        entry.update(binaryBytes=len(contents["gitleaks"]), binarySha256=guard.digest(contents["gitleaks"]))
        for field, name in (("license", "LICENSE"), ("readme", "README.md")):
            lock[field + "Bytes"] = len(contents[name])
            lock[field + "Sha256"] = guard.digest(contents[name])
        archive = self.root / "fixture.tar.gz"
        with tarfile.open(archive, "w:gz") as output:
            for name, data in contents.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                if special:
                    special(output, info, data)
                else:
                    output.addfile(info, io.BytesIO(data))
        entry.update(archiveBytes=archive.stat().st_size, archiveSha256=guard.digest(archive.read_bytes()))
        return lock, archive

    def populate(self, cache, lock, archive):
        def copy_archive(url, destination, size, sha):
            shutil.copyfile(archive, destination)
        return guard.acquire_tool(cache, lock, "darwin_arm64", downloader=copy_archive)

    def report(self, repo, *, source="candidate", line=1, end_line=None, rule="generic-api-key", path="source.txt", revision=None, extra=None):
        commit = revision or self.git(repo, "rev-parse", "HEAD")
        archive = self.root / "candidate.tar"
        item = {"path": str(archive) + "!source/" + path if source == "candidate" else path, "ruleId": rule, "line": line, "endLine": end_line or line, "commit": "" if source == "candidate" else commit}
        item.update(extra or {})
        report = self.write_json("metadata.jsonl", item)
        return report, archive, commit

    def review(self, repo, **kwargs):
        report, archive, commit = self.report(repo, **kwargs)
        exceptions = {("generic-api-key", "source.txt", guard.digest(b"reviewed prose")): "review.json"}
        return guard.review_findings(report, kwargs.get("source", "candidate"), 42, repo, archive, commit, exceptions)

    def test_closed_platform_pins_and_legacy_lock_are_distinct(self):
        self.assertEqual({"darwin_arm64", "linux_x64"}, set(self.lock["platforms"]))
        legacy = json.loads((guard.HERE / "gitleaks.lock.json").read_text())
        self.assertEqual(legacy["assetSha256"], self.lock["platforms"]["darwin_arm64"]["archiveSha256"])
        self.assertNotEqual(legacy["assetSha256"], self.lock["platforms"]["linux_x64"]["archiveSha256"])

    def test_invalid_lock_rejected(self):
        for mutate in (lambda x: x.update(version="other"), lambda x: x["platforms"]["linux_x64"].update(asset="arbitrary.tar.gz"), lambda x: x["platforms"]["linux_x64"].update(binaryBytes=True), lambda x: x.update(extra="ignored")):
            lock = copy.deepcopy(self.lock)
            mutate(lock)
            with self.assertRaises(guard.GuardError):
                guard.load_lock(self.write_json("lock.json", lock))

    def test_duplicate_json_and_nonfinite_numbers_rejected(self):
        for data in ('{"key":1,"key":2}', '{"key":NaN}', '{"key":Infinity}'):
            with self.assertRaises(guard.GuardError):
                guard.strict_json(data)

    def test_unknown_platform_fails(self):
        with mock.patch.object(guard.platform, "system", return_value="Windows"), self.assertRaises(guard.GuardError):
            guard.platform_name()

    def test_supported_platforms(self):
        for system, machine, expected in (("Darwin", "arm64", "darwin_arm64"), ("Linux", "x86_64", "linux_x64")):
            with mock.patch.object(guard.platform, "system", return_value=system), mock.patch.object(guard.platform, "machine", return_value=machine):
                self.assertEqual(expected, guard.platform_name())

    def test_verified_cache_requires_no_network_and_rechecks_bytes(self):
        lock, archive = self.tiny_archive()
        cache = self.root / "cache"
        tool = self.populate(cache, lock, archive)
        with mock.patch.object(guard.urllib.request, "build_opener", side_effect=AssertionError("network forbidden")):
            self.assertEqual(tool, guard.acquire_tool(cache, lock, "darwin_arm64", offline=True))
        tool.write_bytes(b"altered")
        with self.assertRaises(guard.GuardError):
            guard.acquire_tool(cache, lock, "darwin_arm64", offline=True)

    def test_offline_cache_miss_fails(self):
        with self.assertRaisesRegex(guard.GuardError, "VERIFIED_TOOL_NOT_CACHED"):
            guard.acquire_tool(self.root / "cache", self.lock, "darwin_arm64", offline=True)

    def test_tampered_archive_never_published_and_staging_removed(self):
        lock, archive = self.tiny_archive()
        archive.write_bytes(b"corrupt")
        cache = self.root / "cache"
        with self.assertRaises(guard.GuardError):
            self.populate(cache, lock, archive)
        self.assertEqual([], list(cache.iterdir()))

    def test_existing_valid_cache_preserved_on_bad_other_platform(self):
        lock, archive = self.tiny_archive()
        cache = self.root / "cache"
        tool = self.populate(cache, lock, archive)
        before = tool.read_bytes()
        def fail(*_):
            raise OSError("synthetic")
        with self.assertRaises(OSError):
            guard.acquire_tool(cache, lock, "linux_x64", downloader=fail)
        self.assertEqual(before, tool.read_bytes())
        self.assertEqual([tool.parent], list(cache.iterdir()))

    def test_archive_link_traversal_duplicate_and_device_rejected(self):
        for mode in ("symlink", "hardlink", "traversal", "duplicate", "device", "directory"):
            with self.subTest(mode=mode):
                def special(output, info, data):
                    if info.name == "gitleaks":
                        if mode == "symlink":
                            info.type, info.linkname = tarfile.SYMTYPE, "outside"
                        elif mode == "hardlink":
                            info.type, info.linkname = tarfile.LNKTYPE, "LICENSE"
                        elif mode == "traversal":
                            info.name = "../gitleaks"
                        elif mode == "device":
                            info.type = tarfile.CHRTYPE
                        elif mode == "directory":
                            info.type = tarfile.DIRTYPE
                    output.addfile(info, io.BytesIO(data) if info.isreg() else None)
                    if mode == "duplicate" and info.name == "LICENSE":
                        output.addfile(info, io.BytesIO(data))
                lock, archive = self.tiny_archive(special)
                cache = self.root / ("cache-" + mode)
                with self.assertRaises(guard.GuardError):
                    self.populate(cache, lock, archive)
                self.assertEqual([], list(cache.iterdir()))
                self.assertFalse((self.root / "gitleaks").exists())

    def test_archive_wrong_member_bytes_rejected(self):
        lock, archive = self.tiny_archive()
        lock["licenseSha256"] = "0" * 64
        with self.assertRaises(guard.GuardError):
            self.populate(self.root / "cache", lock, archive)

    def test_cache_symlink_and_hardlink_rejected(self):
        lock, archive = self.tiny_archive()
        cache = self.root / "cache"
        tool = self.populate(cache, lock, archive)
        tool.unlink()
        tool.symlink_to(archive)
        with self.assertRaises(guard.GuardError):
            guard.acquire_tool(cache, lock, "darwin_arm64", offline=True)
        tool.unlink()
        os.link(archive, tool)
        with self.assertRaises(guard.GuardError):
            guard.acquire_tool(cache, lock, "darwin_arm64", offline=True)

    def test_symlinked_parent_rejected(self):
        actual = self.root / "actual"
        actual.mkdir()
        link = self.root / "link"
        link.symlink_to(actual, target_is_directory=True)
        with self.assertRaises(guard.GuardError):
            guard.no_links(link / "child")

    def response(self, body=b"fixture", status=200, url="https://example.invalid/asset", length=None):
        response = mock.MagicMock()
        response.__enter__.return_value = response
        response.status = status
        response.geturl.return_value = url
        response.headers = {} if length is None else {"Content-Length": str(length)}
        response.read.side_effect = [body, b""]
        opener = mock.Mock()
        opener.open.return_value = response
        return opener

    def test_download_full_exact_bytes(self):
        destination = self.root / "download"
        guard.download("https://example.invalid/asset", destination, 7, guard.digest(b"fixture"), self.response())
        self.assertEqual(b"fixture", destination.read_bytes())

    def test_download_downgrade_partial_oversize_wrong_hash_length_fail(self):
        cases = [self.response(status=206), self.response(url="http://example.invalid/asset"), self.response(body=b"fixture extra"), self.response(length=99), self.response(body=b"changed")]
        for index, opener in enumerate(cases):
            with self.assertRaises(guard.GuardError):
                guard.download("https://example.invalid/asset", self.root / str(index), 7, guard.digest(b"fixture"), opener)

    def test_redirect_downgrade_rejected_before_request(self):
        with self.assertRaises(guard.GuardError):
            guard.HttpsRedirect().redirect_request(mock.Mock(), None, 302, "", {}, "http://example.invalid/asset")

    def test_snapshot_exact_blobs_ignores_export_and_dirty_untracked_files(self):
        repo = self.repo({".gitattributes": "hidden.txt export-ignore\nsubstitute.txt export-subst\n", ".gitignore": "private.txt\n", "hidden.txt": "included\n", "substitute.txt": "$Format:%H$\n"})
        (repo / "hidden.txt").write_text("dirty\n")
        (repo / "private.txt").write_text("ignored fixture\n")
        (repo / "untracked.txt").write_text("untracked fixture\n")
        archive = self.root / "source.tar"
        result = guard.snapshot(repo, "HEAD", archive)
        with tarfile.open(archive) as source:
            self.assertEqual(b"included\n", source.extractfile("source/hidden.txt").read())
            self.assertEqual(b"$Format:%H$\n", source.extractfile("source/substitute.txt").read())
            self.assertEqual(4, len(source.getnames()))
        self.assertEqual(4, result["trackedFileCount"])

    def test_snapshot_deterministic(self):
        repo = self.repo()
        first = guard.snapshot(repo, "HEAD", self.root / "first.tar")
        second = guard.snapshot(repo, "HEAD", self.root / "second.tar")
        self.assertEqual(first, second)

    def test_git_replace_objects_cannot_change_snapshot(self):
        repo = self.repo()
        original = self.git(repo, "rev-parse", "HEAD:source.txt")
        replacement = subprocess.run(["git", "-C", str(repo), "hash-object", "-w", "--stdin"], input=b"replaced\n", stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=guard.git_env(), check=True).stdout.decode().strip()
        self.git(repo, "replace", original, replacement)
        archive = self.root / "source.tar"
        guard.snapshot(repo, "HEAD", archive)
        with tarfile.open(archive) as source:
            self.assertEqual(b"reviewed prose\n", source.extractfile("source/source.txt").read())

    def test_shallow_repository_fails(self):
        repo = self.repo()
        (repo / ".git" / "shallow").write_text(self.git(repo, "rev-parse", "HEAD") + "\n")
        with self.assertRaisesRegex(guard.GuardError, "SHALLOW_REPOSITORY"):
            guard.snapshot(repo, "HEAD", self.root / "source.tar")

    def test_tracked_symlink_and_submodule_fail(self):
        repo = self.repo()
        (repo / "link").symlink_to("source.txt")
        self.commit(repo)
        with self.assertRaisesRegex(guard.GuardError, "UNSUPPORTED_TRACKED_ENTRY"):
            guard.snapshot(repo, "HEAD", self.root / "symlink.tar")
        self.git(repo, "rm", "link")
        self.git(repo, "update-index", "--add", "--cacheinfo", "160000," + self.git(repo, "rev-parse", "HEAD") + ",module")
        self.git(repo, "commit", "-qm", "fixture")
        with self.assertRaisesRegex(guard.GuardError, "UNSUPPORTED_TRACKED_ENTRY"):
            guard.snapshot(repo, "HEAD", self.root / "submodule.tar")

    def test_malformed_tracked_paths_fail(self):
        for path in ("../outside", "/absolute", "a//b", "a/./b", "a!b", "a\\b", "a\nb"):
            with self.assertRaises(guard.GuardError):
                guard.safe_relative(path)

    def test_history_includes_other_reachable_branch(self):
        repo = self.repo()
        initial = guard.history_state(repo)
        self.git(repo, "checkout", "-qb", "other")
        (repo / "other.txt").write_text("other\n")
        self.commit(repo)
        self.git(repo, "checkout", "-")
        after = guard.history_state(repo)
        self.assertEqual(initial["reachableCommitCount"] + 1, after["reachableCommitCount"])
        self.assertNotEqual(initial["refsSha256"], after["refsSha256"])

    def test_exact_reviewed_prose_retained_for_history_and_candidate(self):
        repo = self.repo()
        for source in ("history", "candidate"):
            rows = self.review(repo, source=source)
            self.assertEqual("reviewed_non_secret_documentation", rows[0]["classification"])
            self.assertEqual("source.txt", rows[0]["path"])
            self.assertNotIn("reviewed prose", json.dumps(rows))

    def test_moved_prose_line_remains_exact_reviewed(self):
        repo = self.repo({"source.txt": "prefix\nreviewed prose\n"})
        self.assertEqual("reviewed_non_secret_documentation", self.review(repo, line=2)[0]["classification"])

    def test_changed_line_rule_or_path_is_unreviewed(self):
        repo = self.repo({"source.txt": "changed prose\n", "other.txt": "reviewed prose\n"})
        for kwargs in ({}, {"rule": "other-rule"}, {"path": "other.txt"}):
            row = self.review(repo, **kwargs)[0]
            self.assertEqual("unreviewed", row["classification"])
            self.assertNotIn("path", row)
            self.assertNotIn("changed prose", json.dumps(row))

    def test_multiline_finding_cannot_reuse_first_line_exception(self):
        repo = self.repo({"source.txt": "reviewed prose\nother content\n"})
        self.assertEqual("unreviewed", self.review(repo, end_line=2)[0]["classification"])

    def test_history_review_reads_original_commit_not_head(self):
        repo = self.repo()
        previous = self.git(repo, "rev-parse", "HEAD")
        (repo / "source.txt").write_text("different\n")
        self.commit(repo)
        self.assertEqual("reviewed_non_secret_documentation", self.review(repo, source="history", revision=previous)[0]["classification"])

    def test_unexpected_scanner_fields_invalid_types_and_outside_paths_fail(self):
        repo = self.repo()
        for kwargs in ({"extra": {"match": "synthetic"}}, {"line": True}, {"end_line": 2}, {"source": "history", "path": "../outside"}, {"rule": "bad rule"}):
            with self.assertRaises(guard.GuardError):
                self.review(repo, **kwargs)

    def test_scanner_error_and_verdict_mismatch_fail(self):
        repo = self.repo()
        report, archive, commit = self.report(repo)
        for code in (0, 1, 2, 124, True):
            with self.assertRaises(guard.GuardError):
                guard.review_findings(report, "candidate", code, repo, archive, commit, {})
        report.write_text("")
        with self.assertRaises(guard.GuardError):
            guard.review_findings(report, "candidate", 42, repo, archive, commit, {})

    def test_exception_manifest_cannot_use_glob_or_unknown_classification(self):
        original = json.loads(guard.EXCEPTIONS.read_text())
        for mutate in (lambda row: row.update(path="*.md"), lambda row: row.update(sourceLineSha256WithoutNewline="*"), lambda row: row.update(classification="ignore"), lambda row: row.update(extra=True)):
            data = copy.deepcopy(original)
            mutate(data["exceptions"][0])
            with self.assertRaises(guard.GuardError):
                guard.load_exceptions(self.write_json("exceptions.json", data))

    def test_scanner_command_disables_repository_suppression_and_has_no_raw_output(self):
        tool = self.root / "tool"
        tool.write_bytes(b"fixture")
        lock = copy.deepcopy(self.lock)
        lock["platforms"]["darwin_arm64"].update(binaryBytes=7, binarySha256=guard.digest(b"fixture"))
        with mock.patch.object(guard.subprocess, "run", return_value=mock.Mock(returncode=0)) as run:
            guard.scan(tool, "history", self.root, self.root / "candidate.tar", self.root, lock, "darwin_arm64")
        arguments = run.call_args.args[0]
        self.assertIn("--ignore-gitleaks-allow", arguments)
        self.assertIn("--gitleaks-ignore-path", arguments)
        self.assertIn("--log-opts=--all --full-history --root -m --no-ext-diff --no-textconv --text --no-color --no-decorate --format=medium HEAD", arguments)
        self.assertEqual(subprocess.DEVNULL, run.call_args.kwargs["stdout"])
        self.assertEqual(subprocess.DEVNULL, run.call_args.kwargs["stderr"])
        self.assertNotIn("--baseline-path", arguments)

    def test_environment_drops_git_and_scanner_overrides(self):
        with mock.patch.dict(os.environ, {"GIT_DIR": "other", "GITLEAKS_CONFIG_TOML": "other", "GIT_REPLACE_REF_BASE": "other"}):
            env = guard.git_env()
        self.assertNotIn("GIT_DIR", env)
        self.assertNotIn("GITLEAKS_CONFIG_TOML", env)
        self.assertNotIn("GIT_REPLACE_REF_BASE", env)
        self.assertEqual("1", env["GIT_NO_REPLACE_OBJECTS"])

    def test_output_never_overwritten(self):
        output = self.root / "existing"
        output.mkdir()
        marker = output / "report.json"
        marker.write_text("prior")
        self.assertEqual(2, guard.main(["--repo", str(self.root), "--output", str(output), "--offline"]))
        self.assertEqual("prior", marker.read_text())

    def test_scan_error_report_is_content_free_and_workspace_removed(self):
        output = self.root / "output"
        with mock.patch.object(guard, "acquire_tool", side_effect=OSError("PRIVATE SYNTHETIC VALUE")):
            self.assertEqual(2, guard.main(["--repo", str(self.root), "--output", str(output)]))
        text = (output / "error.json").read_text()
        self.assertNotIn("PRIVATE", text)
        self.assertEqual({"error.json"}, {x.name for x in output.iterdir()})

    def test_pass_keeps_reviewed_findings_and_no_raw_workspace(self):
        repo = self.repo()
        output = self.root / "output"
        def scan(tool, source, repo, archive, workspace, lock, name):
            item = {"path": str(archive) + "!source/source.txt" if source == "candidate" else "source.txt", "ruleId": "generic-api-key", "line": 1, "endLine": 1, "commit": "" if source == "candidate" else self.git(repo, "rev-parse", "HEAD")}
            report = workspace / (source + ".jsonl")
            report.write_text(json.dumps(item) + "\n")
            return report, 42
        with mock.patch.object(guard, "acquire_tool", return_value=self.root / "tool"), mock.patch.object(guard, "scan", side_effect=scan), mock.patch.object(guard, "load_exceptions", return_value={("generic-api-key", "source.txt", guard.digest(b"reviewed prose")): "review.json"}):
            self.assertEqual(0, guard.run(repo, "HEAD", output, self.root / "cache"))
        report = json.loads((output / "report.json").read_text())
        self.assertEqual(2, report["findingCount"])
        self.assertEqual(2, report["reviewedFindingCount"])
        self.assertFalse(report["securityComplete"])
        self.assertFalse(report["sourceUpload"])
        self.assertEqual(guard.digest(Path(guard.__file__).read_bytes()), report["guardSha256"])
        self.assertEqual(guard.digest(guard.LOCK.read_bytes()), report["toolLockSha256"])
        self.assertEqual(guard.digest(guard.EXCEPTIONS.read_bytes()), report["reviewedExceptionsSha256"])
        self.assertEqual({"report.json"}, {x.name for x in output.iterdir()})
        self.assertNotIn(str(self.root), json.dumps(report))

    def test_unreviewed_finding_fails_but_is_retained(self):
        repo = self.repo()
        output = self.root / "output"
        def scan(tool, source, repo, archive, workspace, lock, name):
            report = workspace / (source + ".jsonl")
            if source == "candidate":
                item = {"path": str(archive) + "!source/source.txt", "ruleId": "new-rule", "line": 1, "endLine": 1, "commit": ""}
                report.write_text(json.dumps(item) + "\n")
                return report, 42
            report.write_text("")
            return report, 0
        with mock.patch.object(guard, "acquire_tool", return_value=self.root / "tool"), mock.patch.object(guard, "scan", side_effect=scan):
            self.assertEqual(1, guard.run(repo, "HEAD", output, self.root / "cache"))
        report = json.loads((output / "report.json").read_text())
        self.assertEqual(1, report["unreviewedFindingCount"])
        self.assertNotIn("path", report["findings"][0])

    def test_history_change_during_scan_fails_closed(self):
        repo = self.repo()
        output = self.root / "output"
        calls = [0]
        def scan(tool, source, repo, archive, workspace, lock, name):
            calls[0] += 1
            if calls[0] == 1:
                self.git(repo, "branch", "changed")
            report = workspace / (source + ".jsonl")
            report.write_text("")
            return report, 0
        with mock.patch.object(guard, "acquire_tool", return_value=self.root / "tool"), mock.patch.object(guard, "scan", side_effect=scan), self.assertRaises(guard.GuardError):
            guard.run(repo, "HEAD", output, self.root / "cache")
        self.assertFalse((output / "report.json").exists())
        self.assertTrue((output / "error.json").exists())

    def assert_policy_mutation_fails(self, changed_name):
        repo = self.repo()
        output = self.root / "output"
        paths = {"guard": self.root / "guard.py", "lock": self.root / "lock.json", "exceptions": self.root / "exceptions.json"}
        for name, source in (("guard", Path(guard.__file__)), ("lock", guard.LOCK), ("exceptions", guard.EXCEPTIONS)):
            paths[name].write_bytes(source.read_bytes())
        initial = {key: path.read_bytes() for key, path in paths.items()}
        called = []

        def scan(tool, source, repo, archive, workspace, lock, name):
            called.append(source)
            if source == "history":
                # A valid whitespace edit changes policy bytes without making JSON invalid.
                paths[changed_name].write_bytes(initial[changed_name] + b"\n")
            metadata = workspace / (source + ".jsonl")
            metadata.write_text("")
            return metadata, 0

        with mock.patch.object(guard, "__file__", str(paths["guard"])), mock.patch.object(guard, "LOCK", paths["lock"]), mock.patch.object(guard, "EXCEPTIONS", paths["exceptions"]), mock.patch.object(guard, "load_lock", wraps=guard.load_lock) as lock_parser, mock.patch.object(guard, "load_exceptions", wraps=guard.load_exceptions) as exception_parser, mock.patch.object(guard, "acquire_tool", return_value=self.root / "tool"), mock.patch.object(guard, "scan", side_effect=scan):
            code = guard.main(["--repo", str(repo), "--output", str(output)])
        self.assertEqual(2, code)
        self.assertEqual(["history", "candidate"], called)
        self.assertEqual(initial["lock"], lock_parser.call_args.kwargs["data"])
        self.assertEqual(initial["exceptions"], exception_parser.call_args.kwargs["data"])
        self.assertFalse((output / "report.json").exists())
        self.assertEqual({"error.json"}, {path.name for path in output.iterdir()})
        self.assertEqual("scan_error", json.loads((output / "error.json").read_text())["status"])

    def test_tool_lock_change_during_scan_cannot_publish_different_policy_hash(self):
        self.assert_policy_mutation_fails("lock")

    def test_reviewed_exception_change_during_scan_cannot_publish_different_policy_hash(self):
        self.assert_policy_mutation_fails("exceptions")

    def test_guard_source_change_during_scan_cannot_publish_different_policy_hash(self):
        self.assert_policy_mutation_fails("guard")


if __name__ == "__main__":
    unittest.main()
