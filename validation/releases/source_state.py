#!/usr/bin/env python3
"""Check exact, clean release source without exposing filenames or file contents."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess


REPO = Path(__file__).resolve().parents[2]
MAX_PATH_ROWS = 64
MAX_STATUS_BYTES = 16 * 1024 * 1024


class SourceStateError(Exception):
    def __init__(self, classification):
        self.classification = classification
        super().__init__(classification)


def require(condition, classification):
    if not condition:
        raise SourceStateError(classification)


def source_directory(value):
    path = Path(os.path.abspath(value))
    require(".." not in Path(value).parts, "unsafe_source_path")
    for part in (*reversed(path.parents), path):
        require(not part.is_symlink() and part.is_dir(), "unsafe_source_path")
    require(not (path / ".git").is_symlink(), "unsafe_source_path")
    return path


def git(repo, *arguments):
    # Ignore caller Git environment/configuration and never refresh the index.
    env = {"PATH": os.environ.get("PATH", os.defpath), "LC_ALL": "C",
           "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull,
           "GIT_OPTIONAL_LOCKS": "0", "GIT_NO_REPLACE_OBJECTS": "1"}
    try:
        result = subprocess.run(["git", "--no-optional-locks", "--no-replace-objects",
            "-c", "core.fsmonitor=false", "-c", "core.untrackedCache=false", "-C", str(repo),
            *arguments], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=30, check=False)
    except (OSError, subprocess.SubprocessError):
        raise SourceStateError("git_command_failed") from None
    require(result.returncode == 0, "git_command_failed")
    require(len(result.stdout) <= MAX_STATUS_BYTES, "git_output_too_large")
    return result.stdout


def path_metadata(raw):
    require(bool(raw), "invalid_git_status")
    return {"sha256": hashlib.sha256(raw).hexdigest(), "byteLength": len(raw)}


def status_metadata(raw):
    """Parse NUL-delimited porcelain, including the second path of a rename."""
    if not raw:
        return {"trackedCount": 0, "untrackedCount": 0, "paths": [], "pathsTruncated": False}
    require(raw.endswith(b"\0"), "invalid_git_status")
    records, rows = raw[:-1].split(b"\0"), []
    tracked = untracked = index = 0
    while index < len(records):
        record = records[index]
        index += 1
        require(len(record) >= 4 and record[2:3] == b" ", "invalid_git_status")
        code = record[:2]
        require(code == b"??" or (code != b"  " and all(c in b" MADRCUT" for c in code)),
                "invalid_git_status")
        row = {"code": code.decode("ascii"), "path": path_metadata(record[3:])}
        if b"R" in code or b"C" in code:
            require(index < len(records), "invalid_git_status")
            row["originalPath"] = path_metadata(records[index])
            index += 1
        if code == b"??":
            untracked += 1
        else:
            tracked += 1
        if len(rows) < MAX_PATH_ROWS:
            rows.append(row)
    return {"trackedCount": tracked, "untrackedCount": untracked, "paths": rows,
            "pathsTruncated": tracked + untracked > MAX_PATH_ROWS}


def check(repo, expected_sha):
    report = {"schemaVersion": 1, "kind": "release-source-state", "status": "rejected",
              "classification": "source_check_failed", "headMatches": False, "stable": False,
              "expectedSourceSha": None, "actualSourceSha": None,
              "trackedCount": None, "untrackedCount": None, "paths": [], "pathsTruncated": False}
    try:
        require(isinstance(expected_sha, str) and bool(re.fullmatch(r"[0-9a-f]{40}", expected_sha)),
                "full_source_sha_required")
        report["expectedSourceSha"] = expected_sha
        repo = source_directory(repo)
        identity = os.stat(repo, follow_symlinks=False)
        root = git(repo, "rev-parse", "--show-toplevel").rstrip(b"\n")
        require(root == os.fsencode(repo), "source_must_be_repository_root")
        head = git(repo, "rev-parse", "--verify", "HEAD").strip()
        require(bool(re.fullmatch(b"[0-9a-f]{40}", head)), "invalid_git_head")
        report["actualSourceSha"] = head.decode("ascii")
        before = git(repo, "status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none")
        after_head = git(repo, "rev-parse", "--verify", "HEAD").strip()
        after = git(repo, "status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none")
        final_head = git(repo, "rev-parse", "--verify", "HEAD").strip()
        current = os.stat(source_directory(repo), follow_symlinks=False)
        report.update(status_metadata(after))
        report["headMatches"] = head == after_head == final_head == expected_sha.encode("ascii")
        report["stable"] = (head == after_head == final_head and before == after
                            and (identity.st_dev, identity.st_ino) == (current.st_dev, current.st_ino))
        if not report["stable"]:
            report["classification"] = "source_changed_during_check"
        elif not report["headMatches"]:
            report["classification"] = "source_head_mismatch"
        elif after:
            report["classification"] = "source_not_clean"
        else:
            report.update(status="clean", classification="clean_committed_source")
    except SourceStateError as error:
        report["classification"] = error.classification
    except (OSError, ValueError, TypeError):
        report["classification"] = "source_check_failed"
    return report


def write_new_report(repo, output, report):
    """Create only a new report below build, without following directory symlinks."""
    repo = source_directory(repo)
    output = Path(output)
    require(".." not in output.parts, "unsafe_report_output")
    output = Path(os.path.abspath(output))
    build = repo / "build"
    require(output.is_relative_to(build) and output != build, "report_must_be_below_build")
    parts = output.relative_to(repo).parts
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    directory = os.open(repo, flags)
    try:
        for name in parts[:-1]:
            try:
                os.mkdir(name, mode=0o700, dir_fd=directory)
            except FileExistsError:
                pass
            child = os.open(name, flags, dir_fd=directory)
            os.close(directory)
            directory = child
        target = os.open(parts[-1], os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                         0o600, dir_fd=directory)
        with os.fdopen(target, "wb") as stream:
            stream.write((json.dumps(report, sort_keys=True, indent=2) + "\n").encode("utf-8"))
    except OSError:
        raise SourceStateError("unsafe_or_existing_report_output") from None
    finally:
        os.close(directory)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=REPO)
    parser.add_argument("--expected-sha", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args(argv)
    report = check(args.repo, args.expected_sha)
    try:
        write_new_report(args.repo, args.output, report)
    except (SourceStateError, OSError, ValueError, TypeError) as error:
        report = {"schemaVersion": 1, "kind": "release-source-state", "status": "rejected",
                  "classification": error.classification if isinstance(error, SourceStateError)
                  else "report_output_failed"}
    print(json.dumps(report, sort_keys=True))
    return 0 if report["status"] == "clean" else 1


if __name__ == "__main__":
    raise SystemExit(main())
