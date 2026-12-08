#!/usr/bin/env python3
"""Collect hash-bound Maven archive notice candidates without network access.

These are candidate upstream files, not a license conclusion or publication gate.
The existing dependency converter validates graph and direct POM provenance.
"""

import argparse
from collections import Counter, defaultdict
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import stat
import sys
import zipfile
import zlib


_VALIDATOR_PATH = Path(__file__).resolve().parents[1] / "dependencies" / "sbom.py"
_SPEC = importlib.util.spec_from_file_location("_notice_dependency_validator", _VALIDATOR_PATH)
_SBOM = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(_SBOM)

MAX_ARCHIVE = 256 * 1024 * 1024
MAX_CACHE_FILES = 512
MAX_MEMBERS = 20000
MAX_MEMBER = 64 * 1024 * 1024
MAX_EXPANDED_ARCHIVE = 512 * 1024 * 1024
MAX_RATIO = 250
MAX_TEXT = 8 * 1024 * 1024
MAX_TEXT_TOTAL = 256 * 1024 * 1024
MAX_RETAINED = 64 * 1024 * 1024
MAX_NESTED_DEPTH = 1
MAX_NESTED_ARCHIVES = 32
LEGAL_NAME = re.compile(
    r"(?:licen[sc]e|notice|copying|copyright)(?:[._-].*)?"
    r"|third[._-]party[._-](?:licen[sc]es?|notices?)(?:[._-].*)?", re.IGNORECASE)
NESTED_NAME = re.compile(r"(?:classes\.jar|libs/[^/]+\.jar)", re.IGNORECASE)


class NoticeError(ValueError):
    """Diagnostics contain no untrusted source text or local cache paths."""


def _hash(raw):
    return hashlib.sha256(raw).hexdigest()


def _json(raw):
    return json.loads(raw.decode("utf-8"), object_pairs_hook=_SBOM._object,
                      parse_constant=lambda _: (_ for _ in ()).throw(NoticeError("Nonfinite JSON")))


def _input(path):
    path = Path(path)
    if path.is_symlink() or not path.is_file() or path.stat().st_size > _SBOM.MAX_INPUT:
        raise NoticeError("A bounded regular metadata file is required")
    raw = path.read_bytes()
    if len(raw) > _SBOM.MAX_INPUT:
        raise NoticeError("Metadata exceeds its size bound")
    return _json(raw), {"sha256": _hash(raw), "sizeBytes": len(raw)}


def _regular_bytes(path, maximum):
    if path.is_symlink() or not path.is_file():
        raise NoticeError("Artifact cache entries must be regular files")
    # O_NOFOLLOW also rejects a final-component symlink changed after inspection.
    descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    with os.fdopen(descriptor, "rb") as stream:
        metadata = os.fstat(stream.fileno())
        if not stat.S_ISREG(metadata.st_mode) or metadata.st_size > maximum:
            raise NoticeError("Artifact exceeds its regular-file size bound")
        raw = stream.read(maximum + 1)
    if len(raw) > maximum:
        raise NoticeError("Artifact exceeds its size bound")
    return raw


def _cache_candidates(root, component, artifact_type):
    directory = root
    for part in _SBOM.gav(component):
        directory = directory / part
        if directory.is_symlink():
            raise NoticeError("Artifact coordinate directories cannot be symlinks")
    if not directory.is_dir():
        raise NoticeError("Selected artifact is missing from the local cache")
    candidates, inspected = [], 0
    buckets = []
    for bucket in directory.iterdir():
        buckets.append(bucket)
        if len(buckets) > MAX_CACHE_FILES:
            raise NoticeError("Artifact coordinate cache exceeds its bucket bound")
    for bucket in sorted(buckets):
        if bucket.is_symlink() or not bucket.is_dir():
            raise NoticeError("Artifact cache buckets must be regular directories")
        paths = []
        for path in bucket.iterdir():
            inspected += 1
            if inspected > MAX_CACHE_FILES:
                raise NoticeError("Artifact coordinate cache exceeds its file bound")
            paths.append(path)
        for path in sorted(paths):
            if path.is_symlink() or not path.is_file():
                raise NoticeError("Artifact cache entries must be regular files")
            if path.suffix.lower() == "." + artifact_type:
                candidates.append(path)
    return candidates


def _selected_bytes(root, component, artifact):
    if artifact["sizeBytes"] > MAX_ARCHIVE:
        raise NoticeError("Selected artifact exceeds its size bound")
    match = None
    for path in _cache_candidates(root, component, artifact["type"]):
        if path.stat().st_size != artifact["sizeBytes"]:
            continue
        raw = _regular_bytes(path, MAX_ARCHIVE)
        if len(raw) == artifact["sizeBytes"] and _hash(raw) == artifact["sha256"]:
            if match is not None:
                raise NoticeError("Selected artifact cache match is missing or ambiguous")
            match = raw
    if match is None:
        raise NoticeError("Selected artifact cache match is missing or ambiguous")
    return match


def _safe_member(info):
    name = info.filename
    if (not name or name != info.orig_filename or len(name) > 1024
            or name.startswith("/") or "\\" in name or ":" in name
            or any(ord(char) < 32 or ord(char) == 127 for char in name)):
        raise NoticeError("Archive member path is outside the supported safe scope")
    parts = name[:-1].split("/") if name.endswith("/") else name.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise NoticeError("Archive member path is outside the supported safe scope")
    mode = info.external_attr >> 16
    kind = stat.S_IFMT(mode)
    # Some Maven ZIP producers label slash-terminated directories as regular
    # files. Nothing is extracted by member path, so retain that convention.
    # A few Maven directory entries use 0xffff as unspecified mode bits.
    unspecified_directory = info.is_dir() and mode == 0xffff
    if kind not in (0, stat.S_IFREG, stat.S_IFDIR) and not unspecified_directory:
        raise NoticeError("Archive links and special members are unsupported")
    if info.flag_bits & 1 or info.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
        raise NoticeError("Archive encryption or compression is unsupported")
    if info.file_size > MAX_MEMBER or info.file_size > MAX_RATIO * max(info.compress_size, 1):
        raise NoticeError("Archive member exceeds its expansion bound")
    return name


def _read_member(archive, info, maximum):
    if info.file_size > maximum:
        raise NoticeError("Selected archive member exceeds its size bound")
    with archive.open(info) as stream:
        raw = stream.read(maximum + 1)
    if len(raw) != info.file_size or len(raw) > maximum:
        raise NoticeError("Archive member bytes disagree with their bounded metadata")
    return raw


def _scan(raw, state, chain=(), depth=0):
    entries = []
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        members = archive.infolist()
        if len(members) > MAX_MEMBERS:
            raise NoticeError("Archive exceeds its member-count bound")
        names = [_safe_member(info) for info in members]
        if sum(info.file_size for info in members) > MAX_EXPANDED_ARCHIVE:
            raise NoticeError("Archive exceeds its total expansion bound")
        duplicates = Counter(names)
        state["duplicateMemberOccurrenceCount"] += sum(count - 1 for count in duplicates.values())
        for index, (info, name) in enumerate(zip(members, names)):
            if info.is_dir():
                continue
            location = chain + ((name, index),)
            if LEGAL_NAME.fullmatch(name.rsplit("/", 1)[-1]):
                content = _read_member(archive, info, MAX_TEXT)
                state["processedTextBytes"] += len(content)
                if state["processedTextBytes"] > MAX_TEXT_TOTAL:
                    raise NoticeError("Collected candidates exceed their total processing bound")
                sha = _hash(content)
                if sha not in state["texts"]:
                    state["retainedBytes"] += len(content)
                    if state["retainedBytes"] > MAX_RETAINED:
                        raise NoticeError("Retained candidates exceed their total size bound")
                    state["texts"][sha] = content
                is_index = name.lower().endswith(".json")
                try:
                    content.decode("utf-8-sig")
                    encoding = "utf-8"
                except UnicodeError:
                    encoding = "unverified-non-utf8"
                entries.append({
                    "memberPath": [part[0] for part in location],
                    "memberIndexes": [part[1] for part in location],
                    "sha256": sha, "sizeBytes": len(content), "textPath": "texts/" + sha + ".txt",
                    "candidateKind": "index" if is_index else "text",
                    "encoding": encoding, "empty": not bool(content.strip()),
                    "emptyIndex": is_index and content.strip() in (b"", b"{}", b"[]"),
                })
            if NESTED_NAME.fullmatch(name):
                if depth >= MAX_NESTED_DEPTH:
                    raise NoticeError("Supported nested archive depth was exceeded")
                state["nestedArchiveCount"] += 1
                if state["nestedArchiveCount"] > MAX_NESTED_ARCHIVES:
                    raise NoticeError("Supported nested archive count was exceeded")
                entries.extend(_scan(_read_member(archive, info, MAX_MEMBER), state, location, depth + 1))
            elif name.lower().endswith((".jar", ".aar", ".klib", ".zip")):
                state["uninspectedNestedArchiveCount"] += 1
                state["uninspectedNestedArchives"].append({
                    "memberPath": [part[0] for part in location],
                    "memberIndexes": [part[1] for part in location],
                })
    return entries


def _status(entries):
    if any(item["candidateKind"] == "text" and not item["empty"] for item in entries):
        return "CANDIDATES_FOUND"
    if any(item["candidateKind"] == "index" and not item["emptyIndex"] for item in entries):
        return "INDEX_ONLY"
    return "EMPTY_BUNDLE" if entries else "NO_CANDIDATE"


def collect(inventory_path, cache_root, summary_path=None):
    """Return (safe report, exact text bytes); does not write files."""
    inventory, binding = _input(inventory_path)
    _, summary, _ = _SBOM.build(inventory, Path(inventory_path).parent)
    binding["canonicalSha256"] = _SBOM.digest(inventory)
    summary_binding = None
    if summary_path is not None:
        frozen_summary, summary_binding = _input(summary_path)
        if _SBOM.canonical(frozen_summary) != _SBOM.canonical(summary):
            raise NoticeError("Frozen summary disagrees with the validated inventory")
    cache_root = Path(cache_root)
    if cache_root.is_symlink() or not cache_root.is_dir():
        raise NoticeError("An explicit regular artifact-cache directory is required")
    cache_root = cache_root.resolve()
    components = {item["id"]: item for item in inventory["components"]}
    uses, selected = defaultdict(set), {}
    for graph in inventory["graphs"]:
        for artifact in graph["artifacts"]:
            identity = artifact["componentId"]
            if identity not in components or artifact["type"] not in ("jar", "aar", "klib"):
                raise NoticeError("Only selected external JAR, AAR and KLIB artifacts are supported")
            key = (identity, artifact["sha256"], artifact["type"])
            if key in selected and selected[key]["sizeBytes"] != artifact["sizeBytes"]:
                raise NoticeError("Repeated artifact provenance has inconsistent sizes")
            selected[key] = artifact
            uses[key].add(graph["id"])
    state = {"texts": {}, "retainedBytes": 0, "processedTextBytes": 0,
             "duplicateMemberOccurrenceCount": 0, "nestedArchiveCount": 0,
             "uninspectedNestedArchiveCount": 0}
    artifacts, by_coordinate = [], defaultdict(list)
    for key, artifact in sorted(selected.items()):
        # The nested-archive count bound is per selected outer archive.
        before_nested = state["nestedArchiveCount"]
        scan_state = dict(state, nestedArchiveCount=0, uninspectedNestedArchives=[])
        entries = _scan(_selected_bytes(cache_root, components[key[0]], artifact), scan_state)
        state.update(scan_state)
        state["nestedArchiveCount"] += before_nested
        value = {"componentId": key[0], "sha256": key[1], "type": key[2],
                 "sizeBytes": artifact["sizeBytes"], "graphIds": sorted(uses[key]),
                 "status": _status(entries), "candidates": entries,
                 "uninspectedNestedArchives": scan_state["uninspectedNestedArchives"]}
        artifacts.append(value)
        by_coordinate[key[0]].append(value)
    coordinate_rows = []
    for declaration in summary["licenseDeclarations"]:
        identity = declaration["id"]
        statuses = {item["status"] for item in by_coordinate[identity]}
        status = next((item for item in ("CANDIDATES_FOUND", "INDEX_ONLY", "EMPTY_BUNDLE", "NO_CANDIDATE")
                       if item in statuses), "METADATA_ONLY")
        coordinate_rows.append({"id": identity, "graphIds": declaration["graphs"],
                                "status": status, "artifactCount": len(by_coordinate[identity]),
                                "directPomStatus": declaration["status"],
                                "pomSha256": declaration["pomSha256"],
                                "directPomDeclarations": declaration["licenses"]})
    report = {
        "schemaVersion": 1, "status": "collected_scoped_notice_candidates",
        "licenseReviewComplete": False, "securityComplete": False,
        "transitiveNativeComponentsAssessed": False,
        "scope": "Candidate files in hash-matched selected production Maven archives; graph membership is not a shipping-content decision.",
        "exclusions": ["License applicability, compatibility and redistribution approval",
                       "Parent POM inheritance and supplementary source/javadoc archives",
                       "Source-file headers and archives outside the explicit nested-name/depth policy",
                       "Embedded native component inventory, platform SDKs, models and remote-service terms"],
        "inputInventory": binding, "inputSummary": summary_binding,
        "tools": {"collectorSha256": _hash(Path(__file__).read_bytes()),
                  "dependencyValidatorSha256": _hash(_VALIDATOR_PATH.read_bytes())},
        "scanPolicy": {"candidateBasenameRegex": LEGAL_NAME.pattern,
                       "nestedArchiveNameRegex": NESTED_NAME.pattern,
                       "maxNestedDepth": MAX_NESTED_DEPTH,
                       "maxNestedArchivesPerArtifact": MAX_NESTED_ARCHIVES,
                       "maxArchiveBytes": MAX_ARCHIVE, "maxMembersPerArchive": MAX_MEMBERS,
                       "maxMemberBytes": MAX_MEMBER, "maxExpandedBytesPerArchive": MAX_EXPANDED_ARCHIVE,
                       "maxCompressionRatio": MAX_RATIO, "maxCandidateBytes": MAX_TEXT,
                       "maxProcessedCandidateBytes": MAX_TEXT_TOTAL, "maxRetainedBytes": MAX_RETAINED},
        "counts": {"coordinateCount": len(components), "graphCount": summary["graphCount"],
                   "componentGraphInstanceCount": summary["componentGraphInstanceCount"],
                   "artifactGraphInstanceCount": summary["artifactGraphInstanceCount"],
                   "distinctArtifactCount": len(artifacts),
                   "artifactTypes": dict(sorted(Counter(item["type"] for item in artifacts).items())),
                   "coordinateStatuses": dict(sorted(Counter(item["status"] for item in coordinate_rows).items())),
                   "artifactStatuses": dict(sorted(Counter(item["status"] for item in artifacts).items())),
                   "candidateOccurrenceCount": sum(len(item["candidates"]) for item in artifacts),
                   "distinctCandidateContentCount": len(state["texts"]),
                   **{key: state[key] for key in ("retainedBytes", "processedTextBytes", "nestedArchiveCount",
                                                 "duplicateMemberOccurrenceCount", "uninspectedNestedArchiveCount")}},
        "graphs": summary["graphs"], "coordinates": coordinate_rows, "artifacts": artifacts,
    }
    return report, state["texts"]


def _serialized(value):
    return (json.dumps(value, indent=2, sort_keys=True, allow_nan=False) + "\n").encode("utf-8")


def write_output(output, report, texts):
    """Create a new directory; receipt.json is the final integrity marker."""
    output = Path(output)
    if (output.exists() or output.is_symlink() or not output.parent.is_dir()
            or any(parent.is_symlink() for parent in (output.absolute().parent, *output.absolute().parents))):
        raise NoticeError("Output must be a new directory with an existing regular parent")
    expected = {entry["sha256"] for item in report["artifacts"] for entry in item["candidates"]}
    if expected != set(texts) or any(not _SBOM.SHA256.fullmatch(key) or _hash(value) != key
                                      for key, value in texts.items()):
        raise NoticeError("Candidate output content is inconsistent")
    for item in report["artifacts"]:
        for entry in item["candidates"]:
            sha = entry["sha256"]
            if entry["textPath"] != "texts/" + sha + ".txt" or len(texts[sha]) != entry["sizeBytes"]:
                raise NoticeError("Candidate output provenance is inconsistent")
    output.mkdir(mode=0o700)
    (output / "texts").mkdir(mode=0o700)
    files = []
    for sha, content in sorted(texts.items()):
        relative = "texts/" + sha + ".txt"
        with (output / relative).open("xb") as stream:
            stream.write(content)
        files.append({"path": relative, "sha256": sha, "sizeBytes": len(content)})
    raw_report = _serialized(report)
    with (output / "report.json").open("xb") as stream:
        stream.write(raw_report)
    receipt = {"schemaVersion": 1, "status": "collected_scoped_notice_candidates",
               "licenseReviewComplete": False, "securityComplete": False,
               "inputInventory": report["inputInventory"], "inputSummary": report["inputSummary"],
               "report": {"path": "report.json", "sha256": _hash(raw_report), "sizeBytes": len(raw_report)},
               "counts": report["counts"], "files": files}
    with (output / "receipt.json").open("xb") as stream:
        stream.write(_serialized(receipt))
    return receipt


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", required=True)
    parser.add_argument("--summary")
    parser.add_argument("--cache-root", required=True, help="Local Gradle modules-2/files-2.1 directory")
    parser.add_argument("--output", required=True, help="New directory; parent must already exist")
    args = parser.parse_args(argv)
    try:
        output = Path(args.output)
        if output.exists() or output.is_symlink():
            raise NoticeError("Output must be a new directory")
        report, texts = collect(args.inventory, args.cache_root, args.summary)
        write_output(output, report, texts)
    except (NoticeError, _SBOM.InventoryError) as error:
        print("Maven notice collection failed: " + str(error), file=sys.stderr)
        return 2
    except (OSError, UnicodeError, ValueError, EOFError, RuntimeError, zipfile.BadZipFile,
            zipfile.LargeZipFile, zlib.error):
        print("Maven notice collection failed: invalid or unavailable local evidence", file=sys.stderr)
        return 2
    print("Collected scoped Maven notice candidates; license and security review remain incomplete")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
