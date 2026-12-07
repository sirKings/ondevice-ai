"""Synthetic metadata checks only; no scanner, download, or network execution."""

import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest

import scan


class ScanTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self.candidate = self.root / "source.tar.gz"
        self.candidate.write_bytes(b"archive fixture; never executed")
        self.history = self.root / "history.jsonl"
        self.archive = self.root / "candidate.jsonl"
        self.history.write_text("")
        self.archive.write_text("")

    def row(self, source="history"):
        return {"path": "src/config.kt" if source == "history" else str(self.candidate) + "!src/config.kt",
                "ruleId": "generic-api-key", "line": 3, "commit": "a" * 40 if source == "history" else ""}

    def summarize(self, history=0, candidate=0):
        return scan.summarize(self.repo, self.candidate, self.history, self.archive, history, candidate, self.root / "report.json")

    def test_preparation_creates_private_metadata_template_without_value_fields(self):
        target = self.root / "work"
        scan.prepare(target)
        self.assertEqual({"report.tmpl", "gitleaks.toml", "empty.ignore"}, {item.name for item in target.iterdir()})
        self.assertNotIn(".Secret", (target / "report.tmpl").read_text())
        self.assertNotIn(".Match", (target / "report.tmpl").read_text())
        self.assertIn("toJson", (target / "report.tmpl").read_text())
        with self.assertRaises(FileExistsError):
            scan.prepare(target)

    def test_both_empty_successful_scans_produce_no_findings_without_security_complete_claim(self):
        result = self.summarize()
        self.assertEqual("no_findings", result["status"])
        self.assertFalse(result["securityComplete"])
        self.assertEqual([], result["findings"])

    def test_findings_contain_only_relative_location_rule_and_review_classification(self):
        self.history.write_text(json.dumps(self.row()) + "\n")
        self.archive.write_text(json.dumps(self.row("candidate")) + "\n")
        result = self.summarize(42, 42)
        self.assertEqual(2, result["findingCount"])
        self.assertEqual("findings_require_review", result["status"])
        self.assertEqual({"path", "ruleId", "line", "commit", "source", "classification"}, result["findings"][0].keys())
        self.assertEqual("src/config.kt", result["findings"][1]["path"])
        self.assertNotIn(str(self.root), json.dumps(result))

    def test_secret_match_author_or_unknown_fields_are_rejected_without_persistence(self):
        for key in ("Secret", "Match", "Author", "Description", "unknown"):
            self.history.write_text(json.dumps({**self.row(), key: "PRIVATE VALUE"}))
            with self.assertRaises(scan.ScanError):
                self.summarize(42)
            self.assertFalse((self.root / "report.json").exists())

    def test_absolute_outside_traversal_control_paths_and_wrong_archive_are_rejected(self):
        for path in ("../private", "/private/config", "src/../private", "a\nb", "./src/config.kt"):
            row = self.row()
            row["path"] = path
            self.history.write_text(json.dumps(row))
            with self.assertRaises(scan.ScanError):
                self.summarize(42)
        row = self.row("candidate")
        row["path"] = str(self.root / "wrong.tar.gz") + "!src/config.kt"
        self.archive.write_text(json.dumps(row))
        self.history.write_text("")
        with self.assertRaises(scan.ScanError):
            self.summarize(0, 42)

    def test_bool_line_missing_commit_invalid_rule_and_duplicate_keys_fail_closed(self):
        variants = [{**self.row(), "line": True}, {**self.row(), "commit": ""}, {**self.row(), "ruleId": "private rule\n"}]
        for row in variants:
            self.history.write_text(json.dumps(row))
            with self.assertRaises(scan.ScanError):
                self.summarize(42)
        self.history.write_text('{"path":"a","path":"b","ruleId":"api-key","line":1,"commit":"' + "a" * 40 + '"}')
        with self.assertRaises(scan.ScanError):
            self.summarize(42)

    def test_execution_failure_or_inconsistent_exit_verdict_cannot_report_clean(self):
        for code in (1, 126, -9, True, 42):
            with self.assertRaises(scan.ScanError):
                self.summarize(code)
        self.history.write_text(json.dumps(self.row()))
        with self.assertRaises(scan.ScanError):
            self.summarize(0)

    def test_existing_report_is_not_overwritten_and_cli_errors_do_not_echo_values(self):
        output = self.root / "report.json"
        output.write_text("keep")
        with self.assertRaises(FileExistsError):
            self.summarize()
        self.history.write_text(json.dumps({**self.row(), "Secret": "PRIVATE VALUE"}))
        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            code = scan.main(["--repo", str(self.repo), "--candidate", str(self.candidate), "--history-report", str(self.history),
                              "--candidate-report", str(self.archive), "--history-code", "42", "--candidate-code", "0", "--output", str(output)])
        self.assertEqual(2, code)
        self.assertNotIn("PRIVATE VALUE", stderr.getvalue())
        self.assertEqual("keep", output.read_text())


if __name__ == "__main__":
    unittest.main()
