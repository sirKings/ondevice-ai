#!/usr/bin/env python3
"""Prepare metadata-only reporting and normalize two completed, local Gitleaks scans.

This program neither downloads nor executes Gitleaks. Scanner execution is explicit in README.md.
"""

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import sys

HERE = Path(__file__).resolve().parent
TEMPLATE = '{{range .}}{{dict "path" .File "ruleId" .RuleID "line" .StartLine "commit" .Commit | toJson}}{{"\\n"}}{{end}}\n'


class ScanError(ValueError):
    """Content-free failure; raw findings are never rendered in errors."""


def prepare(directory):
    directory = Path(directory)
    directory.mkdir(mode=0o700, parents=True, exist_ok=False)
    for name, content in {"report.tmpl": TEMPLATE, "gitleaks.toml": "[extend]\nuseDefault = true\n", "empty.ignore": ""}.items():
        path = directory / name
        path.write_text(content, encoding="utf-8")
        path.chmod(0o600)


def _object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ScanError("Duplicate scan metadata key")
        result[key] = value
    return result


def _path(value, source, repo, candidate):
    if not isinstance(value, str) or len(value) > 2048 or any(ord(char) < 32 for char in value):
        raise ScanError("Invalid finding path")
    if source == "candidate":
        outer, separator, inner = value.partition("!")
        if Path(outer).resolve() != candidate:
            raise ScanError("Finding lies outside candidate archive")
        value = inner if separator else candidate.name
    elif Path(value).is_absolute():
        try:
            value = Path(value).relative_to(repo).as_posix()
        except ValueError:
            raise ScanError("Finding lies outside repository") from None
    path = PurePosixPath(value)
    if not value or path.is_absolute() or ".." in path.parts or str(path) != value or "!" in value:
        raise ScanError("Invalid relative finding path")
    return value


def findings(path, source, code, repo, candidate):
    if type(code) is not int or code not in (0, 42):
        raise ScanError("Scanner execution did not complete")
    path = Path(path)
    if not path.is_file() or path.is_symlink() or path.stat().st_size > 8 * 1024 * 1024:
        raise ScanError("A bounded metadata report is required")
    result = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        value = json.loads(line, object_pairs_hook=_object)
        if not isinstance(value, dict) or value.keys() != {"path", "ruleId", "line", "commit"}:
            raise ScanError("Scanner report must contain metadata only")
        if (not isinstance(value["ruleId"], str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}", value["ruleId"])
                or type(value["line"]) is not int or not 1 <= value["line"] <= 2**31 - 1
                or not isinstance(value["commit"], str) or not re.fullmatch(r"(?:[a-f0-9]{40}|[a-f0-9]{64})?", value["commit"])
                or source == "history" and not value["commit"]):
            raise ScanError("Invalid finding metadata")
        result.append({**value, "path": _path(value["path"], source, repo, candidate),
                       "source": source, "classification": "needs_review"})
        if len(result) > 10000:
            raise ScanError("Finding count exceeds reporting bound")
    if bool(result) != (code == 42):
        raise ScanError("Scanner verdict disagrees with metadata report")
    return result


def summarize(repo, candidate, history_report, candidate_report, history_code, candidate_code, output):
    repo, candidate = Path(repo).resolve(), Path(candidate).resolve()
    if not repo.is_dir() or not candidate.is_file() or candidate.is_symlink() or candidate.stat().st_size > 512 * 1024 * 1024:
        raise ScanError("A repository and bounded candidate archive are required")
    if not candidate.name.endswith((".tar", ".tar.gz", ".tgz")):
        raise ScanError("Candidate must be a source TAR archive")
    rows = findings(history_report, "history", history_code, repo, candidate) + findings(candidate_report, "candidate", candidate_code, repo, candidate)
    lock = json.loads((HERE / "gitleaks.lock.json").read_text(encoding="utf-8"))
    digest = hashlib.sha256()
    with candidate.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    report = {"schemaVersion": 1, "status": "findings_require_review" if rows else "no_findings",
              "securityComplete": False, "toolVersion": lock["version"], "toolArchiveSha256": lock["assetSha256"],
              "candidateArchiveSha256": digest.hexdigest(), "scopes": ["all_reachable_refs_git_patches", "candidate_archive_depth_1"],
              "findingCount": len(rows), "findings": rows}
    with Path(output).open("x", encoding="utf-8") as destination:
        json.dump(report, destination, indent=2, allow_nan=False)
        destination.write("\n")
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prepare", type=Path, help="Create a new private reporting workspace only")
    for key in ("repo", "candidate", "history-report", "candidate-report", "output"):
        parser.add_argument("--" + key, type=Path)
    for key in ("history-code", "candidate-code"):
        parser.add_argument("--" + key, type=int)
    args = parser.parse_args(argv)
    try:
        if args.prepare is not None:
            prepare(args.prepare)
            return 0
        if any(getattr(args, key) is None for key in ("repo", "candidate", "history_report", "candidate_report", "history_code", "candidate_code", "output")):
            raise ScanError("Both completed local scans and a new output file are required")
        report = summarize(args.repo, args.candidate, args.history_report, args.candidate_report, args.history_code, args.candidate_code, args.output)
        print("Saved metadata-only secret scan report; security review remains incomplete")
        return 1 if report["findingCount"] else 0
    except (OSError, ValueError, UnicodeError, TypeError, KeyError):
        print("Secret scan preparation or metadata validation failed; no raw findings were printed", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
