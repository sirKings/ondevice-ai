#!/usr/bin/env python3
"""Conservatively select heavy CI using local committed Git changes only.

Unknown paths, metadata, modes, events or unavailable history require full CI.
No changed filenames, content, account data or commit IDs are printed.
"""

import argparse
from dataclasses import dataclass
from datetime import date
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys


MAX_TEXT_BYTES = 2 * 1024 * 1024
MAX_PATHS = 5000
SHA = re.compile(r"(?:[0-9a-f]{40}|[0-9a-f]{64})\Z")
RAW = re.compile(rb":([0-7]{6}) ([0-7]{6}) ([0-9a-f]{40}|[0-9a-f]{64}) ([0-9a-f]{40}|[0-9a-f]{64}) ([A-Z])\Z")
DOCUMENTS = {
    "README.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md", "CODE_OF_CONDUCT.md",
    *{name + "/README.md" for name in (
        "adapter-apple", "adapter-apple-ios", "adapter-gemini", "adapter-gemini-firebase", "adapter-litert",
        "adapter-litert-ios", "adapter-mlkit", "adapter-onnx", "adapter-onnx-ios", "apple-bindings", "apple",
        "apple-bridge", "build-support/ios-interop", "build-support/litert-static",
        "embedding-tokenizer", "local-resources", "model-management",
        "retrieval-storage-sqldelight", "retrieval", "runtime", "sessions", "session-storage-sqldelight",
        "structured-output", "native-test-fixtures/onnx", "samples", "samples/android", "samples/cmp", "samples/ios",
        "validation/ci", "validation/consumers", "validation/consumers/apple-swift", "validation/consumers/apple-kmp",
        "validation/consumers/kmp-ios-native",
        "validation/dependencies", "validation/device", "validation/device/ios",
        "validation/device/swift", "validation/embeddings", "validation/embeddings/android", "validation/performance",
        "validation/security", "validation/text-models", "validation/notices",
    )},
}
RESULT = re.compile(
    r"(?:(?:validation/device|validation/releases)/results/(?P<date>\d{4}-\d{2}-\d{2})/.+|"
    r"(?:validation/embeddings|samples/android|samples)/results/[^/]+)\.(?P<format>json|md)\Z"
)


class ScopeError(ValueError):
    pass


@dataclass(frozen=True)
class Change:
    path: str
    status: str
    old_mode: str
    new_mode: str
    old_sha: str
    new_sha: str


def _safe_path(path):
    return (isinstance(path, str) and path and "\\" not in path
            and not any(ord(character) < 32 or ord(character) == 127 for character in path)
            and not PurePosixPath(path).is_absolute()
            and all(part not in {"", ".", ".."} for part in path.split("/")))


def parse_changes(raw):
    parts = raw.split(b"\0")
    if parts.pop() != b"" or len(parts) % 2 or len(parts) // 2 > MAX_PATHS:
        raise ScopeError("Unsupported diff records")
    changes = []
    for header, path_bytes in zip(parts[::2], parts[1::2]):
        match = RAW.fullmatch(header)
        if match is None:
            raise ScopeError("Unsupported diff metadata")
        path = path_bytes.decode("utf-8")
        if not _safe_path(path):
            raise ScopeError("Unsupported diff path")
        old_mode, new_mode, old_sha, new_sha, status = (part.decode("ascii") for part in match.groups())
        changes.append(Change(path, status, old_mode, new_mode, old_sha, new_sha))
    if len({change.path for change in changes}) != len(changes):
        raise ScopeError("Duplicate diff path")
    return changes


def _text(raw, *, receipt=False):
    if not raw or len(raw) > MAX_TEXT_BYTES or b"\0" in raw:
        raise ScopeError("Unsupported document bytes")
    text = raw.decode("utf-8")
    if receipt:
        def unique(pairs):
            value = {}
            for key, child in pairs:
                if key in value:
                    raise ScopeError("Duplicate receipt key")
                value[key] = child
            return value
        json.loads(text, object_pairs_hook=unique,
                   parse_constant=lambda _: (_ for _ in ()).throw(ScopeError("Non-finite JSON")))


def report(heavy, reason, count=0, documents=0, receipts=0):
    return {"policyVersion": 1, "runHeavy": heavy, "reason": reason,
            "changedPathCount": count, "documentationPathCount": documents, "newReceiptPathCount": receipts}


def classify(changes, read_blob):
    if not changes:
        return report(True, "empty_diff")
    documents = receipts = 0
    for change in changes:
        result = RESULT.fullmatch(change.path)
        if result is not None and result.group("date"):
            try:
                date.fromisoformat(result.group("date"))
            except ValueError:
                result = None
        document = (change.path in DOCUMENTS
                    or (change.path.startswith("docs/") and change.path.endswith(".md"))
                    or (result is not None and result.group("format") == "md" and change.status == "A"))
        receipt = result is not None and result.group("format") == "json" and change.status == "A"
        expected_modes = {"A": ("000000", "100644"), "M": ("100644", "100644"),
                          "D": ("100644", "000000")}
        if ((not document and not receipt)
                or expected_modes.get(change.status) != (change.old_mode, change.new_mode)):
            return report(True, "requires_full_verification", len(changes))
        try:
            for mode, sha in [(change.old_mode, change.old_sha), (change.new_mode, change.new_sha)]:
                if mode != "000000":
                    _text(read_blob(sha), receipt=receipt)
        except (OSError, ValueError, TypeError, UnicodeError, RecursionError):
            return report(True, "requires_full_verification", len(changes))
        documents += document
        receipts += receipt
    return report(False, "known_documentation_and_new_receipts", len(changes), documents, receipts)


def _git(repo, *arguments):
    return subprocess.run(["git", "--no-optional-locks", "--no-replace-objects", "-C", str(repo), *arguments], check=True,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=30).stdout


def plan(repo, event, base, head, force_full):
    if force_full == "true":
        return report(True, "force_full")
    if force_full != "false" or event not in {"push", "pull_request"}:
        return report(True, "unresolved_change_context")
    try:
        if _git(repo, "rev-parse", "--is-shallow-repository").strip() != b"false":
            raise ScopeError("Complete local comparison history is required")
        if not SHA.fullmatch(base) or not SHA.fullmatch(head) or set(base) == {"0"}:
            raise ScopeError("A committed comparison is required")
        for revision in [base, head]:
            _git(repo, "cat-file", "-e", revision + "^{commit}")
        if event == "pull_request":
            base = _git(repo, "merge-base", base, head).decode("ascii").strip()
            if not SHA.fullmatch(base):
                raise ScopeError("A comparison ancestor is required")
        raw = _git(repo, "diff", "--raw", "-z", "--no-abbrev", "--no-renames", "--no-ext-diff", "--no-textconv",
                   base, head, "--")
        changes = parse_changes(raw)

        def read_blob(sha):
            size = int(_git(repo, "cat-file", "-s", sha))
            if not 0 < size <= MAX_TEXT_BYTES:
                raise ScopeError("Document exceeds the classification bound")
            return _git(repo, "cat-file", "blob", sha)

        return classify(changes, read_blob)
    except (OSError, ValueError, TypeError, UnicodeError, subprocess.SubprocessError):
        return report(True, "unresolved_change_context")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path("."))
    parser.add_argument("--event", required=True)
    parser.add_argument("--base", default="")
    parser.add_argument("--head", default="")
    parser.add_argument("--force-full", default="false")
    parser.add_argument("--github-output", type=Path)
    args = parser.parse_args(argv)
    result = plan(args.repo, args.event, args.base, args.head, args.force_full)
    if args.github_output:
        try:
            with args.github_output.open("a", encoding="utf-8") as output:
                output.write("run-heavy=" + str(result["runHeavy"]).lower() + "\n")
        except OSError:
            print("Could not write the CI scope decision", file=sys.stderr)
            return 2
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
