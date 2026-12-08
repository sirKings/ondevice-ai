import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import scope


OLD = "1" * 40
NEW = "2" * 40
ZERO = "0" * 40


def change(path, status="M", old_mode="100644", new_mode="100644"):
    return scope.Change(path, status, "000000" if status == "A" else old_mode,
                        "000000" if status == "D" else new_mode,
                        ZERO if status == "A" else OLD, ZERO if status == "D" else NEW)


class ClassificationTests(unittest.TestCase):
    def classify(self, changes, raw=b"ordinary documentation\n"):
        return scope.classify(changes, lambda _: raw)

    def test_known_documentation_changes_use_the_fast_path(self):
        for path in ["README.md", "CHANGELOG.md", "docs/releases/alpha-readiness.md", "samples/android/README.md",
                     "validation/notices/README.md", "validation/consumers/apple-swift/README.md",
                     "validation/consumers/apple-kmp/README.md"]:
            for status in ["A", "M", "D"]:
                with self.subTest(path=path, status=status):
                    self.assertFalse(self.classify([change(path, status)])["runHeavy"])

    def test_new_dated_json_and_markdown_receipts_use_the_fast_path(self):
        for path, raw in [
            ("validation/releases/results/2026-12-08/receipt.json", b'{"passed":true}'),
            ("validation/device/results/2026-12-08/new/README.md", b"# New observation\n"),
            ("validation/embeddings/results/new-device.json", b"{}"),
            ("samples/android/results/new-device.md", b"New report\n"),
        ]:
            with self.subTest(path=path):
                self.assertFalse(self.classify([change(path, "A")], raw)["runHeavy"])

    def test_old_receipt_changes_and_deletions_require_heavy_verification(self):
        for path in ["validation/device/results/2026-12-08/device.json",
                     "validation/releases/results/2026-12-08/README.md"]:
            for status in ["M", "D"]:
                with self.subTest(path=path, status=status):
                    self.assertTrue(self.classify([change(path, status)], b"{}")["runHeavy"])

    def test_code_config_workflows_licenses_and_security_tooling_require_full(self):
        for path in ["core/src/commonMain/kotlin/Api.kt", "gradle/libs.versions.toml", "LICENSE", "NOTICE",
                     ".github/workflows/ci.yml", ".github/dependabot.yml", ".gitignore", "settings.gradle.kts",
                     "validation/security/guard.py", "validation/security/reviewed-findings.json",
                     "validation/ci/scope.py", "validation/notices/maven.py", "validation/notices/native.py",
                     "docs/run.sh", "new-module/README.md"]:
            with self.subTest(path=path):
                self.assertTrue(self.classify([change(path)])["runHeavy"])

    def test_resource_readme_is_not_mistaken_for_repository_documentation(self):
        self.assertTrue(self.classify([change("core/src/commonMain/resources/README.md")])["runHeavy"])

    def test_mixed_docs_and_code_run_every_heavy_check(self):
        result = self.classify([change("README.md"), change("runtime/build.gradle.kts")])
        self.assertTrue(result["runHeavy"])

    def test_symlink_executable_and_type_changes_are_not_exempt(self):
        for candidate in [change("docs/guide.md", new_mode="120000"),
                          change("docs/guide.md", new_mode="100755"), change("README.md", status="T")]:
            with self.subTest(candidate=candidate):
                self.assertTrue(self.classify([candidate])["runHeavy"])

    def test_invalid_binary_empty_or_oversized_text_requires_full(self):
        for raw in [b"\xff", b"contains\0binary", b"", b"a" * (scope.MAX_TEXT_BYTES + 1)]:
            with self.subTest(size=len(raw)):
                self.assertTrue(self.classify([change("README.md")], raw)["runHeavy"])

    def test_malformed_new_json_and_nonfinite_json_require_full(self):
        for raw in [b"not-json", b'{"value":NaN}', b'{"value":Infinity}', b'{"value":1,"value":2}']:
            with self.subTest(raw=raw):
                self.assertTrue(self.classify([change("validation/device/results/2026-12-08/device.json", "A")], raw)["runHeavy"])

    def test_parser_resource_limit_falls_back_to_full_verification(self):
        # Decoder nesting limits vary across Python versions. Exercise its failure
        # contract without assuming that one particular nesting depth is invalid.
        with patch.object(scope.json, "loads", side_effect=RecursionError):
            self.assertTrue(self.classify([change("validation/device/results/2026-12-08/device.json", "A")], b"{}")["runHeavy"])

    def test_unknown_receipt_format_or_location_requires_full(self):
        for path in ["validation/device/results/device.json", "validation/device/results/2026-12-08/payload.bin",
                     "validation/device/results/2026-99-99/device.json",
                     "validation/new/results/device.json", "samples/android/results/private/model.onnx"]:
            with self.subTest(path=path):
                self.assertTrue(self.classify([change(path, "A")], b"{}")["runHeavy"])

    def test_empty_comparison_requires_full(self):
        self.assertTrue(self.classify([])["runHeavy"])

    def test_rename_is_treated_as_removal_and_addition(self):
        raw = (f":100644 000000 {OLD} {ZERO} D\0core/src/Logic.kt\0"
               f":000000 100644 {ZERO} {NEW} A\0docs/Logic.md\0").encode()
        self.assertTrue(self.classify(scope.parse_changes(raw))["runHeavy"])

    def test_malformed_or_unsafe_diff_is_rejected(self):
        for raw in [b"missing-NUL", f":100644 100644 {OLD} {NEW} M\0../README.md\0".encode(),
                    f":100644 100644 {OLD} {NEW} R100\0README.md\0docs/guide.md\0".encode(),
                    f":100644 100644 {OLD} {NEW} M\0docs/line\nbreak.md\0".encode()]:
            with self.subTest(raw=raw), self.assertRaises((ValueError, UnicodeError)):
                scope.parse_changes(raw)

    def test_excessive_diff_records_require_full_instead_of_partial_classification(self):
        record = f":100644 100644 {OLD} {NEW} M\0docs/guide.md\0".encode()
        with self.assertRaises(scope.ScopeError):
            scope.parse_changes(record * (scope.MAX_PATHS + 1))


class GitPolicyTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="ci-scope-test-")
        self.repo = Path(self.temporary.name)
        self.git("init", "-q")
        self.git("config", "user.name", "CI fixture")
        self.git("config", "user.email", "fixture@example.invalid")
        self.write("README.md", "Initial\n")
        self.base = self.commit()

    def tearDown(self):
        self.temporary.cleanup()

    def git(self, *arguments):
        return subprocess.check_output(["git", "-C", str(self.repo), *arguments], stderr=subprocess.DEVNULL).decode().strip()

    def write(self, path, value):
        destination = self.repo / path
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(value)

    def commit(self):
        self.git("add", "--all")
        self.git("commit", "-qm", "fixture")
        return self.git("rev-parse", "HEAD")

    def test_real_git_documentation_push_and_code_push(self):
        self.write("README.md", "Updated\n")
        docs = self.commit()
        self.assertFalse(scope.plan(self.repo, "push", self.base, docs, "false")["runHeavy"])
        self.write("core/build.gradle.kts", "plugins {}\n")
        code = self.commit()
        self.assertTrue(scope.plan(self.repo, "push", docs, code, "false")["runHeavy"])

    def test_pull_request_uses_merge_base_without_counting_new_base_branch_code(self):
        self.git("checkout", "-qb", "docs-fixture")
        self.write("README.md", "Documentation change\n")
        head = self.commit()
        self.git("checkout", "--detach", self.base)
        self.write("core/build.gradle.kts", "plugins {}\n")
        advanced_base = self.commit()
        self.assertFalse(scope.plan(self.repo, "pull_request", advanced_base, head, "false")["runHeavy"])

    def test_missing_history_unknown_events_and_new_pushes_require_full(self):
        for event, base, head in [("push", ZERO, self.base), ("push", NEW, self.base),
                                  ("pull_request", "--malicious-option", self.base),
                                  ("workflow_dispatch", self.base, self.base)]:
            with self.subTest(event=event, base=base):
                self.assertTrue(scope.plan(self.repo, event, base, head, "false")["runHeavy"])

    def test_force_full_overrides_a_documentation_fast_path(self):
        self.write("README.md", "Updated\n")
        head = self.commit()
        self.assertEqual(scope.plan(self.repo, "push", self.base, head, "true")["reason"], "force_full")

    def test_shallow_checkout_cannot_enable_the_documentation_fast_path(self):
        self.write("README.md", "Updated\n")
        head = self.commit()
        shallow = self.repo / "shallow-copy"
        self.git("clone", "--depth", "2", self.repo.as_uri(), str(shallow))
        self.assertEqual(subprocess.check_output(["git", "-C", str(shallow), "rev-parse", "--is-shallow-repository"]).strip(), b"true")
        self.assertTrue(scope.plan(shallow, "push", self.base, head, "false")["runHeavy"])

    def test_cli_outputs_only_safe_decision_metadata(self):
        self.write("README.md", "Private fixture prose which must not be printed\n")
        head = self.commit()
        output = self.repo / "output"
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed):
            self.assertEqual(scope.main(["--repo", str(self.repo), "--event", "push", "--base", self.base,
                                         "--head", head, "--github-output", str(output)]), 0)
        self.assertEqual(output.read_text(), "run-heavy=false\n")
        result = json.loads(printed.getvalue())
        self.assertFalse(result["runHeavy"])
        for private in [str(self.repo), self.base, head, "Private fixture prose", "README.md"]:
            self.assertNotIn(private, printed.getvalue())

    def test_output_failure_blocks_validation_without_printing_a_private_path(self):
        private_output = self.repo / "missing-parent" / "private-output-name"
        printed, errors = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(printed), contextlib.redirect_stderr(errors):
            self.assertEqual(scope.main(["--event", "workflow_dispatch", "--force-full", "true",
                                         "--github-output", str(private_output)]), 2)
        self.assertEqual(printed.getvalue(), "")
        self.assertNotIn(str(self.repo), errors.getvalue())
        self.assertNotIn("private-output-name", errors.getvalue())


if __name__ == "__main__":
    unittest.main()
