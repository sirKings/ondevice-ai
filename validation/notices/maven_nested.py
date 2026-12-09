#!/usr/bin/env python3
"""Inspect explicitly recorded auxiliary AAR archives without changing the baseline collector."""

import argparse
from collections import Counter
import io
from pathlib import Path
import re
import sys
import zipfile
import zlib

import maven


ROOT_MEMBERS = frozenset({"annotations.zip", "lint.jar", "inspector.jar"})
MAX_RECORDED_MEMBERS = 4096


def require(condition, message):
    if not condition:
        raise maven.NoticeError(message)


def scan_nested(raw, state, outer_name, outer_index):
    """Inspect one additional archive level; report further archives without executing or extracting."""
    candidates, remaining = [], []
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        members = archive.infolist()
        require(len(members) <= maven.MAX_MEMBERS, "Auxiliary archive exceeds member-count bound")
        names = [maven._safe_member(info) for info in members]
        require(sum(info.file_size for info in members) <= maven.MAX_EXPANDED_ARCHIVE,
                "Auxiliary archive exceeds expansion bound")
        duplicates = sum(count - 1 for count in Counter(names).values())
        for index, (info, name) in enumerate(zip(members, names)):
            if info.is_dir():
                continue
            location = {"memberPath": [outer_name, name], "memberIndexes": [outer_index, index]}
            if maven.LEGAL_NAME.fullmatch(name.rsplit("/", 1)[-1]):
                content = maven._read_member(archive, info, maven.MAX_TEXT)
                state["processedTextBytes"] += len(content)
                require(state["processedTextBytes"] <= maven.MAX_TEXT_TOTAL, "Auxiliary text processing exceeds bound")
                sha = maven._hash(content)
                if sha not in state["texts"]:
                    state["retainedBytes"] += len(content)
                    require(state["retainedBytes"] <= maven.MAX_RETAINED, "Auxiliary retained texts exceed bound")
                    state["texts"][sha] = content
                try:
                    content.decode("utf-8-sig")
                    encoding = "utf-8"
                except UnicodeError:
                    encoding = "unverified-non-utf8"
                is_index = name.lower().endswith(".json")
                candidates.append({**location, "sha256": sha, "sizeBytes": len(content),
                                   "textPath": "texts/" + sha + ".txt", "encoding": encoding,
                                   "candidateKind": "index" if is_index else "text", "empty": not bool(content.strip()),
                                   "emptyIndex": is_index and content.strip() in (b"", b"{}", b"[]")})
            if name.lower().endswith((".jar", ".aar", ".klib", ".zip")):
                remaining.append({**location, "sizeBytes": info.file_size})
    return candidates, remaining, len(members), duplicates


def collect(inventory_path, baseline_path, baseline_sha256, cache_root, expected_member_count, summary_path=None):
    require(isinstance(baseline_sha256, str) and re.fullmatch(r"[0-9a-f]{64}", baseline_sha256),
            "Full baseline report SHA-256 is required")
    require(type(expected_member_count) is int and 0 <= expected_member_count <= MAX_RECORDED_MEMBERS,
            "A bounded explicit recorded-member count is required")
    baseline, baseline_binding = maven._input(baseline_path)
    require(baseline_binding["sha256"] == baseline_sha256, "Baseline report SHA-256 mismatch")
    # Recompute the existing collector unchanged, including inventory/POM and
    # selected-artifact checks. Its original report is never modified.
    reproduced, _ = maven.collect(inventory_path, cache_root, summary_path)
    require(reproduced == baseline, "Baseline report does not reproduce from frozen inputs")
    count = sum(len(row["uninspectedNestedArchives"]) for row in baseline["artifacts"])
    require(count == expected_member_count == baseline["counts"]["uninspectedNestedArchiveCount"],
            "Explicit recorded-member inventory count mismatch")
    inventory, _ = maven._input(inventory_path)
    components = {row["id"]: row for row in inventory["components"]}
    state = {"texts": {}, "processedTextBytes": 0, "retainedBytes": 0}
    artifacts, member_counts = [], Counter()
    root = Path(cache_root).resolve()
    for row in baseline["artifacts"]:
        recorded = row["uninspectedNestedArchives"]
        if not recorded:
            continue
        require(row["type"] == "aar", "Supplemental inspection accepts recorded auxiliary AAR members only")
        raw = maven._selected_bytes(root, components[row["componentId"]], row)
        inspected = []
        with zipfile.ZipFile(io.BytesIO(raw)) as archive:
            infos = archive.infolist()
            identities = set()
            for location in recorded:
                path, indexes = location["memberPath"], location["memberIndexes"]
                require(len(path) == len(indexes) == 1 and path[0] in ROOT_MEMBERS
                        and type(indexes[0]) is int and 0 <= indexes[0] < len(infos),
                        "Recorded auxiliary member is outside the explicit root-name policy")
                name, index = path[0], indexes[0]
                require((name, index) not in identities, "Duplicate recorded auxiliary identity")
                identities.add((name, index))
                info = infos[index]
                require(info.filename == name and not info.is_dir(), "Recorded auxiliary member identity mismatch")
                nested = maven._read_member(archive, info, maven.MAX_MEMBER)
                candidates, remaining, inner_count, duplicates = scan_nested(nested, state, name, index)
                member_counts[name] += 1
                inspected.append({"memberPath": path, "memberIndexes": indexes, "sha256": maven._hash(nested),
                                  "sizeBytes": len(nested), "archiveMemberCount": inner_count,
                                  "duplicateMemberOccurrenceCount": duplicates, "status": maven._status(candidates),
                                  "candidates": candidates, "remainingUninspectedNestedArchives": remaining})
        artifacts.append({key: row[key] for key in ("componentId", "sha256", "sizeBytes", "type", "graphIds")}
                         | {"auxiliaryMembers": inspected})
    final_baseline, final_binding = maven._input(baseline_path)
    require(final_baseline == baseline and final_binding == baseline_binding,
            "Baseline report changed during supplemental inspection")
    _, final_inventory = maven._input(inventory_path)
    require(all(final_inventory[key] == baseline["inputInventory"][key] for key in ("sha256", "sizeBytes")),
            "Inventory changed during supplemental inspection")
    if summary_path is not None:
        _, final_summary = maven._input(summary_path)
        require(final_summary == baseline["inputSummary"], "Summary changed during supplemental inspection")
    members = [member for artifact in artifacts for member in artifact["auxiliaryMembers"]]
    candidates = [candidate for member in members for candidate in member["candidates"]]
    report = {"schemaVersion": 1, "status": "reviewed_recorded_auxiliary_archive_candidates",
              "baselineReport": baseline_binding, "inputInventory": baseline["inputInventory"],
              "inputSummary": baseline["inputSummary"], "baselineReproduced": True, "inputEvidenceUnchangedAtEnd": True,
              "tools": {"supplementalCollectorSha256": maven._hash(Path(__file__).read_bytes()), **baseline["tools"]},
              "scanPolicy": {"rootNames": sorted(ROOT_MEMBERS), "additionalLevelsInspected": 1,
                             "expectedRecordedMemberCount": expected_member_count,
                             "candidateBasenameRegex": maven.LEGAL_NAME.pattern,
                             "boundsInheritedFromBaseline": True},
              "counts": {"affectedArtifactCount": len(artifacts), "inspectedRecordedMemberCount": len(members),
                         "rootMemberNames": dict(sorted(member_counts.items())),
                         "auxiliaryStatuses": dict(sorted(Counter(member["status"] for member in members).items())),
                         "candidateOccurrenceCount": len(candidates), "distinctCandidateContentCount": len(state["texts"]),
                         "processedTextBytes": state["processedTextBytes"], "retainedBytes": state["retainedBytes"],
                         "remainingUninspectedNestedArchiveCount": sum(len(m["remainingUninspectedNestedArchives"]) for m in members)},
              "artifacts": artifacts,
              "scope": "Explicit recorded lint, annotation and inspector archives supplied inside selected AARs; whole AARs can still be distributed or downloaded.",
              "limitations": ["Named candidates and archive inspection do not establish applicable licenses, complete embedded components or redistribution rights.",
                              "Auxiliary archive names describe their supplied context; they do not prove exclusion from downstream delivery.",
                              "Further archives are reported without recursive inspection; source-file headers and supplementary source/javadoc are not assessed.",
                              "The original collector/report, direct-only SBOM and its license statuses remain unchanged."],
              "licenseReviewComplete": False, "shippingContentDecisionMade": False,
              "legalClearance": False, "securityComplete": False, "publicationAuthorized": False}
    return report, state["texts"]


def write_output(output, report, texts):
    output = Path(output)
    require(not output.exists() and not output.is_symlink() and output.parent.is_dir()
            and not any(p.is_symlink() for p in output.absolute().parents), "New regular output directory required")
    entries = [entry for a in report["artifacts"] for member in a["auxiliaryMembers"] for entry in member["candidates"]]
    require({entry["sha256"] for entry in entries} == set(texts)
            and all(re.fullmatch(r"[0-9a-f]{64}", sha) and maven._hash(raw) == sha for sha, raw in texts.items()),
            "Supplemental candidate bytes disagree with report")
    require(all(entry["textPath"] == "texts/" + entry["sha256"] + ".txt"
                and entry["sizeBytes"] == len(texts[entry["sha256"]]) for entry in entries),
            "Supplemental candidate paths or sizes disagree")
    output.mkdir(mode=0o700)
    (output / "texts").mkdir(mode=0o700)
    for sha, raw in sorted(texts.items()):
        with (output / "texts" / (sha + ".txt")).open("xb") as stream:
            stream.write(raw)
    raw = maven._serialized(report)
    with (output / "report.json").open("xb") as stream:
        stream.write(raw)
    receipt = {"schemaVersion": 1, "status": report["status"], "report": {"path": "report.json", "sha256": maven._hash(raw), "sizeBytes": len(raw)},
               "baselineReport": report["baselineReport"], "counts": report["counts"],
               "texts": [{"path": "texts/" + sha + ".txt", "sha256": sha, "sizeBytes": len(raw)} for sha, raw in sorted(texts.items())],
               "licenseReviewComplete": False, "legalClearance": False, "publicationAuthorized": False}
    with (output / "receipt.json").open("xb") as stream:
        stream.write(maven._serialized(receipt))
    return receipt


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", required=True)
    parser.add_argument("--summary")
    parser.add_argument("--baseline-report", required=True)
    parser.add_argument("--baseline-report-sha256", required=True)
    parser.add_argument("--expected-member-count", type=int, required=True)
    parser.add_argument("--cache-root", required=True)
    parser.add_argument("--output", required=True)
    args = parser.parse_args(argv)
    try:
        require(not Path(args.output).exists(), "New output directory required")
        report, texts = collect(args.inventory, args.baseline_report, args.baseline_report_sha256,
                                args.cache_root, args.expected_member_count, args.summary)
        receipt = write_output(args.output, report, texts)
    except (OSError, ValueError, EOFError, RuntimeError, zipfile.BadZipFile, zlib.error):
        print("Supplemental archive inspection failed: invalid or unavailable local evidence", file=sys.stderr)
        return 2
    print(maven._serialized({"status": report["status"], "counts": receipt["counts"], "licenseReviewComplete": False}).decode(), end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
