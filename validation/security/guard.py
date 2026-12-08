#!/usr/bin/env python3
"""Fail-closed local secret guard; reports metadata only and never uploads source."""

import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import platform
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import urllib.parse
import urllib.request

HERE = Path(__file__).resolve().parent
LOCK = HERE / "gitleaks-platforms.lock.json"
EXCEPTIONS = HERE / "reviewed-findings.json"
HASH = re.compile(r"[a-f0-9]{64}")
OID = re.compile(r"(?:[a-f0-9]{40}|[a-f0-9]{64})")
RULE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
MAX_BLOB = 32 * 1024 * 1024
MAX_TREE = 256 * 1024 * 1024
TEMPLATE = '{{range .}}{{dict "path" .File "ruleId" .RuleID "line" .StartLine "endLine" .EndLine "commit" .Commit | toJson}}{{"\\n"}}{{end}}\n'


class GuardError(ValueError):
    """Closed error code only: no exception messages or matching content."""


def require(condition, code):
    if not condition:
        raise GuardError(code)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def no_links(path):
    path = Path(os.path.abspath(path))
    for item in (path, *path.parents):
        require(not item.is_symlink(), "SYMLINK_PATH")
    return path


def regular(path, maximum):
    path = no_links(path)
    info = path.stat()
    require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1 and info.st_size <= maximum, "UNSAFE_FILE")
    return path.read_bytes()


def object_pairs(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "DUPLICATE_JSON_KEY")
        result[key] = value
    return result


def strict_json(data):
    return json.loads(data, object_pairs_hook=object_pairs, parse_constant=lambda _: (_ for _ in ()).throw(GuardError("INVALID_JSON_NUMBER")))


def safe_relative(value):
    require(isinstance(value, str) and 0 < len(value) <= 2048, "INVALID_REPOSITORY_PATH")
    require(not any(ord(c) < 32 or ord(c) == 127 for c in value) and "!" not in value and "\\" not in value, "INVALID_REPOSITORY_PATH")
    path = PurePosixPath(value)
    require(not path.is_absolute() and ".." not in path.parts and str(path) == value, "INVALID_REPOSITORY_PATH")
    return value


def load_lock(path=LOCK, *, data=None):
    lock = strict_json(regular(path, 16384) if data is None else data)
    require(set(lock) == {"schemaVersion", "tool", "version", "sourceCommit", "license", "releaseUrl", "checksumsUrl", "checksumsSha256", "platforms", "licenseBytes", "licenseSha256", "readmeBytes", "readmeSha256"}, "INVALID_TOOL_LOCK")
    require(lock["schemaVersion"] == 1 and lock["tool"] == "gitleaks" and lock["version"] == "8.30.1" and lock["license"] == "MIT", "INVALID_TOOL_LOCK")
    require(lock["sourceCommit"] == "83d9cd684c87d95d656c1458ef04895a7f1cbd8e", "INVALID_TOOL_LOCK")
    prefix = "https://github.com/gitleaks/gitleaks/releases/"
    require(lock["releaseUrl"] == prefix + "tag/v8.30.1" and lock["checksumsUrl"] == prefix + "download/v8.30.1/gitleaks_8.30.1_checksums.txt", "INVALID_TOOL_LOCK")
    require(set(lock["platforms"]) == {"darwin_arm64", "linux_x64"}, "INVALID_TOOL_LOCK")
    for name, entry in lock["platforms"].items():
        require(set(entry) == {"asset", "archiveBytes", "archiveSha256", "binaryBytes", "binarySha256"}, "INVALID_TOOL_LOCK")
        require(entry["asset"] == "gitleaks_8.30.1_" + name + ".tar.gz", "INVALID_TOOL_LOCK")
        for key in ("archiveBytes", "binaryBytes"):
            require(type(entry[key]) is int and 0 < entry[key] <= MAX_BLOB, "INVALID_TOOL_LOCK")
        for key in ("archiveSha256", "binarySha256"):
            require(isinstance(entry[key], str) and HASH.fullmatch(entry[key]), "INVALID_TOOL_LOCK")
    for key in ("checksumsSha256", "licenseSha256", "readmeSha256"):
        require(isinstance(lock[key], str) and HASH.fullmatch(lock[key]), "INVALID_TOOL_LOCK")
    for key in ("licenseBytes", "readmeBytes"):
        require(type(lock[key]) is int and 0 < lock[key] <= 65536, "INVALID_TOOL_LOCK")
    return lock


def platform_name():
    value = (platform.system(), platform.machine().lower())
    choices = {("Darwin", "arm64"): "darwin_arm64", ("Linux", "x86_64"): "linux_x64", ("Linux", "amd64"): "linux_x64"}
    require(value in choices, "UNSUPPORTED_PLATFORM")
    return choices[value]


def secure_url(value):
    url = urllib.parse.urlsplit(value)
    require(url.scheme == "https" and url.hostname and not url.username and not url.password, "UNSAFE_DOWNLOAD_URL")


class HttpsRedirect(urllib.request.HTTPRedirectHandler):
    max_redirections = 5

    def redirect_request(self, request, response, code, message, headers, new_url):
        secure_url(new_url)
        return super().redirect_request(request, response, code, message, headers, new_url)


def download(url, destination, expected_size, expected_sha, opener=None):
    secure_url(url)
    opener = opener or urllib.request.build_opener(HttpsRedirect())
    with opener.open(urllib.request.Request(url, headers={"User-Agent": "ondevice-ai-security-guard/1"}), timeout=60) as response:
        secure_url(response.geturl())
        require(response.status == 200, "DOWNLOAD_REQUIRES_FULL_RESPONSE")
        length = response.headers.get("Content-Length")
        require(length is None or length == str(expected_size), "DOWNLOAD_LENGTH_MISMATCH")
        total, sha = 0, hashlib.sha256()
        with destination.open("xb") as output:
            while chunk := response.read(1024 * 1024):
                total += len(chunk)
                require(total <= expected_size, "DOWNLOAD_TOO_LARGE")
                sha.update(chunk)
                output.write(chunk)
    require(total == expected_size and sha.hexdigest() == expected_sha, "DOWNLOAD_DIGEST_MISMATCH")


def expected_members(lock, name):
    entry = lock["platforms"][name]
    return {"gitleaks": (entry["binaryBytes"], entry["binarySha256"]), "LICENSE": (lock["licenseBytes"], lock["licenseSha256"]), "README.md": (lock["readmeBytes"], lock["readmeSha256"])}


def verify_file(path, size, sha):
    data = regular(path, size)
    require(len(data) == size and digest(data) == sha, "CACHE_INTEGRITY_FAILURE")


def unpack(archive, directory, lock, name):
    entry = lock["platforms"][name]
    verify_file(archive, entry["archiveBytes"], entry["archiveSha256"])
    expected, seen = expected_members(lock, name), set()
    with tarfile.open(archive, "r:gz") as source:
        for member in source:
            require(member.name in expected and member.name not in seen and member.isreg() and not member.pax_headers, "UNSAFE_TOOL_ARCHIVE")
            size, sha = expected[member.name]
            require(member.size == size, "UNSAFE_TOOL_ARCHIVE")
            data = source.extractfile(member).read(size + 1)
            require(len(data) == size and digest(data) == sha, "TOOL_MEMBER_DIGEST_MISMATCH")
            target = directory / member.name
            with target.open("xb") as output:
                output.write(data)
            target.chmod(0o700 if member.name == "gitleaks" else 0o600)
            seen.add(member.name)
    require(seen == set(expected), "MISSING_TOOL_MEMBER")


def verify_cache(directory, lock, name):
    require(no_links(directory).is_dir(), "INVALID_CACHE_DIRECTORY")
    require({p.name for p in directory.iterdir()} == {"archive.tar.gz", *expected_members(lock, name)}, "INVALID_CACHE_CONTENTS")
    entry = lock["platforms"][name]
    verify_file(directory / "archive.tar.gz", entry["archiveBytes"], entry["archiveSha256"])
    for filename, (size, sha) in expected_members(lock, name).items():
        verify_file(directory / filename, size, sha)
    require(os.access(directory / "gitleaks", os.X_OK), "TOOL_NOT_EXECUTABLE")
    return directory / "gitleaks"


def acquire_tool(cache, lock, name, offline=False, downloader=download):
    cache = no_links(cache)
    cache.mkdir(mode=0o700, parents=True, exist_ok=True)
    target = cache / ("gitleaks-8.30.1-" + name)
    if target.exists() or target.is_symlink():
        return verify_cache(target, lock, name)
    require(not offline, "VERIFIED_TOOL_NOT_CACHED")
    staging = Path(tempfile.mkdtemp(prefix=".tool-", dir=cache))
    try:
        entry = lock["platforms"][name]
        archive = staging / "archive.tar.gz"
        downloader("https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/" + entry["asset"], archive, entry["archiveBytes"], entry["archiveSha256"])
        unpack(archive, staging, lock, name)
        verify_cache(staging, lock, name)
        require(not target.exists() and not target.is_symlink(), "CACHE_PUBLICATION_CONFLICT")
        staging.rename(target)
        return verify_cache(target, lock, name)
    finally:
        if staging.exists():
            shutil.rmtree(staging)


def git_env():
    env = {key: value for key, value in os.environ.items() if not key.startswith(("GIT_", "GITLEAKS_"))}
    env.update({"GIT_NO_REPLACE_OBJECTS": "1", "GIT_NO_LAZY_FETCH": "1", "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull, "GIT_TERMINAL_PROMPT": "0", "GIT_OPTIONAL_LOCKS": "0"})
    return env


def git(repo, *arguments, maximum=MAX_TREE):
    result = subprocess.run(["git", "--no-replace-objects", "--no-pager", "-C", str(repo), *arguments], env=git_env(), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=120, check=False)
    require(result.returncode == 0 and len(result.stdout) <= maximum, "GIT_SOURCE_READ_FAILED")
    return result.stdout


def history_state(repo):
    refs = git(repo, "for-each-ref", "--format=%(refname) %(objectname)")
    commits = git(repo, "rev-list", "--all", "HEAD")
    lines = commits.splitlines()
    require(lines and all(OID.fullmatch(x.decode("ascii")) for x in lines), "INVALID_REACHABLE_HISTORY")
    return {"reachableCommitCount": len(set(lines)), "reachableCommitSetSha256": digest(b"\n".join(sorted(set(lines))) + b"\n"), "refsSha256": digest(refs)}


def snapshot(repo, revision, destination):
    require(isinstance(revision, str) and 0 < len(revision) <= 256 and not any(ord(c) < 32 for c in revision), "INVALID_REVISION")
    require(git(repo, "rev-parse", "--is-shallow-repository").strip() == b"false", "SHALLOW_REPOSITORY")
    commit = git(repo, "rev-parse", "--verify", "--end-of-options", revision + "^{commit}").decode("ascii").strip()
    require(OID.fullmatch(commit), "INVALID_COMMIT")
    tree = git(repo, "rev-parse", commit + "^{tree}").decode("ascii").strip()
    records = git(repo, "ls-tree", "-rz", "--full-tree", commit).split(b"\0")
    entries = []
    for record in records:
        if not record:
            continue
        metadata, raw_path = record.split(b"\t", 1)
        mode, kind, oid = metadata.decode("ascii").split(" ")
        require(mode in {"100644", "100755"} and kind == "blob" and OID.fullmatch(oid), "UNSUPPORTED_TRACKED_ENTRY")
        path = safe_relative(raw_path.decode("utf-8"))
        entries.append((path, mode, oid))
    require(0 < len(entries) <= 50000 and len({x[0] for x in entries}) == len(entries), "INVALID_TRACKED_TREE")
    total = 0
    with tarfile.open(destination, "x", format=tarfile.USTAR_FORMAT) as archive:
        for path, mode, oid in sorted(entries):
            size = int(git(repo, "cat-file", "-s", oid, maximum=128))
            require(0 <= size <= MAX_BLOB and total + size <= MAX_TREE, "TRACKED_SOURCE_TOO_LARGE")
            data = git(repo, "cat-file", "blob", oid, maximum=MAX_BLOB)
            require(len(data) == size, "GIT_BLOB_SIZE_MISMATCH")
            member = tarfile.TarInfo("source/" + path)
            member.size, member.mode = size, 0o755 if mode == "100755" else 0o644
            archive.addfile(member, io.BytesIO(data))
            total += size
    return {"revision": commit, "tree": tree, "trackedFileCount": len(entries), "trackedSourceBytes": total, "archiveSha256": digest(regular(destination, MAX_TREE + 64 * 1024 * 1024))}


def load_exceptions(path=EXCEPTIONS, *, data=None):
    data = strict_json(regular(path, 65536) if data is None else data)
    require(isinstance(data, dict) and set(data) == {"schemaVersion", "exceptions"} and data["schemaVersion"] == 1 and isinstance(data["exceptions"], list) and len(data["exceptions"]) <= 100, "INVALID_REVIEWED_EXCEPTIONS")
    result = {}
    for row in data["exceptions"]:
        require(isinstance(row, dict) and set(row) == {"ruleId", "path", "sourceLineSha256WithoutNewline", "classification", "reviewEvidence"}, "INVALID_REVIEWED_EXCEPTION")
        require(isinstance(row["ruleId"], str) and RULE.fullmatch(row["ruleId"]) and isinstance(row["sourceLineSha256WithoutNewline"], str) and HASH.fullmatch(row["sourceLineSha256WithoutNewline"]), "INVALID_REVIEWED_EXCEPTION")
        safe_relative(row["path"])
        safe_relative(row["reviewEvidence"])
        require(not any(char in row["path"] for char in "*?[]"), "INVALID_REVIEWED_EXCEPTION")
        require(row["classification"] == "reviewed_non_secret_documentation", "INVALID_REVIEWED_EXCEPTION")
        key = (row["ruleId"], row["path"], row["sourceLineSha256WithoutNewline"])
        require(key not in result, "DUPLICATE_REVIEWED_EXCEPTION")
        result[key] = row["reviewEvidence"]
    return result


def finding_path(value, source, repo, archive):
    require(isinstance(value, str), "INVALID_FINDING_PATH")
    if source == "candidate":
        outer, separator, value = value.partition("!")
        require(separator and Path(outer) == archive and value.startswith("source/"), "INVALID_CANDIDATE_FINDING_PATH")
        value = value[len("source/"):]
    elif Path(value).is_absolute():
        try:
            value = Path(value).relative_to(repo).as_posix()
        except ValueError:
            raise GuardError("FINDING_OUTSIDE_REPOSITORY") from None
    return safe_relative(value)


def review_findings(report_path, source, code, repo, archive, commit, exceptions):
    require(type(code) is int and code in {0, 42}, "SCANNER_EXECUTION_FAILED")
    data = regular(report_path, 8 * 1024 * 1024)
    rows = []
    for raw in data.splitlines():
        if not raw.strip():
            continue
        row = strict_json(raw)
        require(isinstance(row, dict) and set(row) == {"path", "ruleId", "line", "endLine", "commit"}, "NON_METADATA_SCANNER_REPORT")
        require(isinstance(row["ruleId"], str) and RULE.fullmatch(row["ruleId"]), "INVALID_FINDING_RULE")
        require(type(row["line"]) is int and type(row["endLine"]) is int and 1 <= row["line"] <= row["endLine"] < 2**31, "INVALID_FINDING_LINE")
        require(isinstance(row["commit"], str) and (OID.fullmatch(row["commit"]) if source == "history" else row["commit"] == ""), "INVALID_FINDING_COMMIT")
        path = finding_path(row["path"], source, repo, archive)
        revision = row["commit"] if source == "history" else commit
        oid = git(repo, "rev-parse", "--verify", revision + ":" + path, maximum=128).decode("ascii").strip()
        require(OID.fullmatch(oid), "FINDING_BLOB_MISSING")
        size = int(git(repo, "cat-file", "-s", oid, maximum=128))
        require(0 <= size <= MAX_BLOB, "FINDING_BLOB_TOO_LARGE")
        lines = git(repo, "cat-file", "blob", oid, maximum=MAX_BLOB).split(b"\n")
        if lines[-1] == b"":
            lines.pop()
        require(row["endLine"] <= len(lines), "FINDING_LINE_OUTSIDE_BLOB")
        line_sha = digest(lines[row["line"] - 1])
        evidence = exceptions.get((row["ruleId"], path, line_sha)) if row["line"] == row["endLine"] else None
        # Unreviewed paths are opaque: even a hostile tracked filename cannot leak a contact or secret.
        safe = {"source": source, "ruleId": row["ruleId"], "line": row["line"], "endLine": row["endLine"], "commit": row["commit"], "pathSha256": digest(path.encode("utf-8")), "sourceLineSha256WithoutNewline": line_sha, "classification": "reviewed_non_secret_documentation" if evidence else "unreviewed"}
        if evidence:
            safe.update({"path": path, "reviewEvidence": evidence})
        rows.append(safe)
        require(len(rows) <= 10000, "TOO_MANY_FINDINGS")
    require(bool(rows) == (code == 42), "SCANNER_VERDICT_MISMATCH")
    return rows


def scan(tool, source, repo, archive, workspace, lock, name):
    # A cached executable is reverified immediately before every process launch.
    verify_file(tool, lock["platforms"][name]["binaryBytes"], lock["platforms"][name]["binarySha256"])
    report = workspace / (source + ".jsonl")
    arguments = [str(tool), "git", str(repo), "--log-opts=--all --full-history --root -m --no-ext-diff --no-textconv --text --no-color --no-decorate --format=medium HEAD"] if source == "history" else [str(tool), "dir", str(archive)]
    arguments += ["--config", str(workspace / "gitleaks.toml"), "--gitleaks-ignore-path", str(workspace / "empty.ignore"), "--ignore-gitleaks-allow", "--report-format", "template", "--report-template", str(workspace / "report.tmpl"), "--report-path", str(report), "--redact=100", "--max-archive-depth=" + ("0" if source == "history" else "1"), "--max-decode-depth=2", "--exit-code=42", "--timeout=300", "--no-banner", "--no-color", "--log-level=fatal"]
    result = subprocess.run(arguments, env=git_env(), cwd=workspace, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=330, check=False)
    return report, result.returncode


def save_report(path, report):
    with path.open("x", encoding="utf-8") as output:
        json.dump(report, output, sort_keys=True, indent=2, allow_nan=False)
        output.write("\n")
    path.chmod(0o600)


def run(repo, revision, output, cache, offline=False):
    repo, output = no_links(repo), no_links(output)
    require(repo.is_dir(), "REPOSITORY_REQUIRED")
    output.mkdir(mode=0o700, parents=True, exist_ok=False)
    workspace = Path(tempfile.mkdtemp(prefix=".scan-", dir=output))
    try:
        policy_paths = {"guardSha256": (Path(__file__), MAX_BLOB), "toolLockSha256": (LOCK, 16384), "reviewedExceptionsSha256": (EXCEPTIONS, 65536)}
        policy_bytes = {key: regular(path, limit) for key, (path, limit) in policy_paths.items()}
        policy_hashes = {key: digest(data) for key, data in policy_bytes.items()}
        lock = load_lock(data=policy_bytes["toolLockSha256"])
        exceptions = load_exceptions(data=policy_bytes["reviewedExceptionsSha256"])
        name = platform_name()
        tool = acquire_tool(cache, lock, name, offline)
        for filename, content in {"report.tmpl": TEMPLATE, "gitleaks.toml": "[extend]\nuseDefault = true\n", "empty.ignore": ""}.items():
            (workspace / filename).write_text(content, encoding="utf-8")
            (workspace / filename).chmod(0o600)
        before = history_state(repo)
        archive = workspace / "candidate.tar"
        candidate = snapshot(repo, revision, archive)
        rows, scans = [], {}
        for source in ("history", "candidate"):
            metadata, code = scan(tool, source, repo, archive, workspace, lock, name)
            rows += review_findings(metadata, source, code, repo, archive, candidate["revision"], exceptions)
            scans[source] = {"exitCode": code, "completed": True}
        require(history_state(repo) == before, "HISTORY_CHANGED_DURING_SCAN")
        reviewed = sum(row["classification"] == "reviewed_non_secret_documentation" for row in rows)
        report = {"schemaVersion": 1, "status": "passed" if reviewed == len(rows) else "unreviewed_findings", "securityComplete": False, "sourceUpload": False, "tool": {"name": lock["tool"], "version": lock["version"], "platform": name, "archiveSha256": lock["platforms"][name]["archiveSha256"], "binarySha256": lock["platforms"][name]["binarySha256"], "licenseSha256": lock["licenseSha256"]}, **policy_hashes, "candidate": candidate, "history": before, "scans": scans, "scopes": ["all_locally_reachable_refs_git_patches", "exact_selected_commit_tracked_tree_archive_depth_1"], "findingCount": len(rows), "reviewedFindingCount": reviewed, "unreviewedFindingCount": len(rows) - reviewed, "findings": sorted(rows, key=lambda x: (x["source"], x["commit"], x["pathSha256"], x["line"], x["ruleId"]))}
        require(all(regular(path, limit) == policy_bytes[key] for key, (path, limit) in policy_paths.items()), "SCAN_POLICY_CHANGED_DURING_SCAN")
        save_report(output / "report.json", report)
        return 0 if report["status"] == "passed" else 1
    except Exception:
        save_report(output / "error.json", {"schemaVersion": 1, "status": "scan_error", "securityComplete": False, "errorCode": "GUARD_VALIDATION_OR_EXECUTION_FAILED"})
        raise GuardError("GUARD_VALIDATION_OR_EXECUTION_FAILED") from None
    finally:
        shutil.rmtree(workspace)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path("."))
    parser.add_argument("--revision", default="HEAD")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--cache", type=Path, default=HERE / "build" / "tool-cache")
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args(argv)
    try:
        code = run(args.repo, args.revision, args.output, args.cache, args.offline)
        print("Secret guard completed; metadata-only findings retained; " + ("reviewed scope passed" if code == 0 else "unreviewed findings require review"))
        return code
    except Exception:
        print("Secret guard failed closed; no source or matching values printed", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
