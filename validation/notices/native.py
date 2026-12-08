#!/usr/bin/env python3
"""Collect exact native notice evidence from explicitly supplied, pinned SDK ZIPs.

Offline only. No SDK binary, model, tool, or complete source archive is copied.
This evidence does not establish source mapping or redistribution clearance.
"""

import argparse
from collections import Counter
from contextlib import contextmanager
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import sys
import zipfile


LITERT = (94534683, "ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7")
ONNX = (125168387, "e4ab3b236c1b803e1e7167fe9a75caa1b82a2fd4ae82abbd130937c07517bcdb")
SLICE_COUNTS = {"ios-arm64": 178, "ios-arm64-simulator": 177}
MAX_INVENTORY = 2 * 1024 * 1024
MAX_TEXT = 512 * 1024
MAX_OSS_ARCHIVE = 1024 * 1024


class NoticeError(ValueError):
    """An input does not match the bounded, pinned notice collection contract."""


def require(condition, message):
    if not condition:
        raise NoticeError(message)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def safe_member(name):
    require(isinstance(name, str) and name and len(name) <= 512, "invalid ZIP member name")
    require(not any(ord(c) < 32 or ord(c) == 127 for c in name), "control character in ZIP member")
    require("\\" not in name and ":" not in name, "non-portable ZIP member")
    path = PurePosixPath(name)
    relative = name[:-1] if name.endswith("/") else name
    require(not path.is_absolute() and all(p not in ("", ".", "..") for p in relative.split("/")),
            "unsafe ZIP member path")
    return name


def zip_members(source, *, nested=False):
    """Validate metadata before reading selected members; never extract paths."""
    infos = source.infolist()
    require(len(infos) <= (256 if nested else 512), "ZIP member count exceeds limit")
    total = 0
    counts = Counter()
    for info in infos:
        require(info.filename == info.orig_filename, "ZIP member name was normalized by the parser")
        safe_member(info.filename)
        require(not info.flag_bits & 1, "encrypted ZIP member")
        require(info.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED), "unsupported ZIP compression")
        mode = info.external_attr >> 16
        require(stat.S_IFMT(mode) in (0, stat.S_IFREG, stat.S_IFDIR), "ZIP link or special member")
        require(not stat.S_ISDIR(mode) or info.is_dir(), "inconsistent ZIP directory")
        require(0 <= info.file_size <= (MAX_TEXT if nested else 64 * 1024 * 1024), "ZIP member exceeds size limit")
        require(info.file_size <= max(1, info.compress_size) * (100 if nested else 200), "ZIP compression ratio exceeds limit")
        total += info.file_size
        require(total <= (4 * 1024 * 1024 if nested else 256 * 1024 * 1024), "ZIP expanded size exceeds limit")
        counts[info.filename] += 1
        require(nested or counts[info.filename] == 1, "duplicate outer ZIP member")
        if nested:
            require(not info.is_dir() and (info.filename.endswith(".html") or info.filename == "oss_licenses_index.txt"),
                    "unexpected nested notice member")
    return infos


def expected_bytes(value, limit):
    require(isinstance(value, dict), "invalid notice digest record")
    size, digest = value.get("sizeBytes"), value.get("sha256")
    require(type(size) is int and 0 < size <= limit, "invalid expected notice size")
    require(isinstance(digest, str) and re.fullmatch(r"[0-9a-f]{64}", digest), "invalid expected notice digest")
    return size, digest


def read_member(source, info, expected, limit):
    size, digest = expected_bytes(expected, limit)
    require(info.file_size == size, "notice member size mismatch")
    with source.open(info) as handle:
        data = handle.read(size + 1)
        require(len(data) == size and not handle.read(1), "notice member read exceeds bound")
    require(sha256(data) == digest, "notice member digest mismatch")
    return data


def unique_member(infos, name):
    matches = [info for info in infos if info.filename == name]
    require(len(matches) == 1 and not matches[0].is_dir(), "missing or ambiguous selected notice member")
    return matches[0]


def component(inventory, identity):
    components = inventory.get("components")
    require(isinstance(components, list) and len(components) <= 64, "invalid native component inventory")
    values = [c for c in components if isinstance(c, dict) and c.get("id") == identity]
    require(len(values) == 1, "missing or ambiguous native component")
    return values[0]


def validate_inventory(inventory):
    require(isinstance(inventory, dict) and type(inventory.get("schemaVersion")) is int and
            inventory["schemaVersion"] == 1, "unsupported native inventory")
    require(isinstance(inventory.get("sourceBaselineCommit"), str) and
            re.fullmatch(r"[0-9a-f]{40}", inventory["sourceBaselineCommit"]), "invalid inventory source baseline")
    lite, onnx = component(inventory, "litert-lm-apple"), component(inventory, "onnxruntime-apple")
    require(lite.get("version") == "0.20.0" and lite.get("archiveSha256Pin") == LITERT[1], "LiteRT inventory pin mismatch")
    require(lite.get("compressedArchiveSizeBytes") == LITERT[0], "LiteRT inventory size mismatch")
    require(onnx.get("version") == "1.24.3" and expected_bytes(onnx.get("outerArchive"), ONNX[0]) == ONNX,
            "ONNX inventory pin mismatch")
    slices = lite.get("slices")
    require(isinstance(slices, list) and len(slices) == 2 and all(isinstance(s, dict) for s in slices) and
            Counter(s.get("id") for s in slices) == Counter(SLICE_COUNTS.keys()),
            "unexpected LiteRT slice inventory")
    for s in slices:
        expected_bytes(s.get("license"), MAX_TEXT)
        expected_bytes(s.get("noticesArchive"), MAX_OSS_ARCHIVE)
        entries = s.get("noticeEntries")
        require(isinstance(entries, list) and len(entries) == s.get("entryCount") == SLICE_COUNTS[s["id"]],
                "unexpected LiteRT notice inventory count")
        counts = Counter()
        for entry in entries:
            require(isinstance(entry, dict), "invalid nested notice inventory")
            name = safe_member(entry.get("name"))
            require(name.endswith(".html") or name == "oss_licenses_index.txt", "unexpected notice inventory extension")
            counts[name] += 1
            require(type(entry.get("occurrence")) is int and entry["occurrence"] == counts[name],
                    "invalid notice occurrence inventory")
            expected_bytes(entry, MAX_TEXT)
        require(len(counts) == s.get("uniqueEntryNameCount"), "notice unique-name count mismatch")
    retained = onnx.get("retainedNotices")
    require(isinstance(retained, list) and len(retained) == 2 and all(isinstance(x, dict) for x in retained) and
            Counter(x.get("outerArchiveMember") for x in retained) == Counter(["LICENSE", "ThirdPartyNotices.txt"]),
            "unexpected ONNX notice inventory")
    for entry in retained:
        expected_bytes(entry, MAX_TEXT)
    return lite, onnx


@contextmanager
def pinned_archive(path, pin):
    """Keep the verified descriptor open while selected ZIP members are read."""
    path = Path(path)
    require(not path.is_symlink() and path.is_file(), "archive must be a regular non-symlink file")
    with path.open("rb") as handle:
        info = handle.fileno()
        require(stat.S_ISREG(os.fstat(info).st_mode) and os.fstat(info).st_size == pin[0], "archive size mismatch")
        digest = hashlib.sha256()
        total = 0
        for data in iter(lambda: handle.read(1024 * 1024), b""):
            total += len(data)
            require(total <= pin[0], "archive exceeds pinned size")
            digest.update(data)
        require(total == pin[0] and digest.hexdigest() == pin[1], "archive digest mismatch")
        handle.seek(0)
        yield handle


def add_record(records, objects, data, *, component_id, version, member, kind, slice_id=None, occurrence=None):
    suffix = ".zip" if kind == "supplied_oss_archive" else ".html" if kind == "embedded_notice" and member.endswith(".html") else ".txt"
    digest = sha256(data)
    path = "objects/" + digest + suffix
    require(path not in objects or objects[path] == data, "content-addressed object conflict")
    objects[path] = data
    record = {"component": component_id, "version": version, "kind": kind, "sourceMember": member,
              "sizeBytes": len(data), "sha256": digest, "path": path}
    if slice_id is not None:
        record["slice"] = slice_id
    if occurrence is not None:
        record["occurrence"] = occurrence
    records.append(record)


def notice_plan(lite_source, onnx_source, inventory):
    """Build an in-memory bounded plan; outer pin verification belongs to collect."""
    lite, onnx = validate_inventory(inventory)
    records, objects = [], {}
    with zipfile.ZipFile(lite_source) as source:
        infos = zip_members(source)
        for s in lite["slices"]:
            prefix = "CLiteRTLM.xcframework/" + s["id"] + "/CLiteRTLM.framework/"
            for name, key, kind, limit in [("LICENSE", "license", "supplied_license", MAX_TEXT),
                                            ("third_party_licenses.bundle/oss_licenses.zip", "noticesArchive", "supplied_oss_archive", MAX_OSS_ARCHIVE)]:
                member = prefix + name
                data = read_member(source, unique_member(infos, member), s[key], limit)
                add_record(records, objects, data, component_id=lite["id"], version=lite["version"],
                           member=member, kind=kind, slice_id=s["id"])
                if kind == "supplied_oss_archive":
                    with zipfile.ZipFile(io.BytesIO(data)) as nested:
                        entries = zip_members(nested, nested=True)
                        require(len(entries) == len(s["noticeEntries"]), "nested notice count mismatch")
                        counts = Counter()
                        for info, expected in zip(entries, s["noticeEntries"]):
                            counts[info.filename] += 1
                            require(info.filename == expected["name"] and counts[info.filename] == expected["occurrence"],
                                    "nested notice identity mismatch")
                            text = read_member(nested, info, expected, MAX_TEXT)
                            add_record(records, objects, text, component_id=lite["id"], version=lite["version"],
                                       member=info.filename, kind="embedded_notice", slice_id=s["id"], occurrence=counts[info.filename])
    with zipfile.ZipFile(onnx_source) as source:
        infos = zip_members(source)
        for expected in onnx["retainedNotices"]:
            member = expected["outerArchiveMember"]
            data = read_member(source, unique_member(infos, member), expected, MAX_TEXT)
            add_record(records, objects, data, component_id=onnx["id"], version=onnx["version"], member=member, kind="supplied_notice")
    require(len(records) == 361 and sum(len(value) for value in objects.values()) <= 8 * 1024 * 1024,
            "unexpected native notice output bounds")
    return records, objects


def markdown(records):
    lines = ["# Native notice evidence", "", "Exact bytes retained from pinned LiteRT-LM 0.20.0 and ONNX Runtime 1.24.3 archives.",
             "The supplied OSS ZIPs remain intact; duplicate nested names retain their occurrence numbers.", "",
             "This is an evidence bundle, not legal clearance or proof of linked components, corresponding-source completeness, or final consumer packaging.",
             "SDK binaries, complete SDK archives, model weights, validation tools, OS frameworks and hosted services are excluded.", "",
             "See [manifest.json](manifest.json) for source-archive pins, member identities and exact content hashes.", ""]
    for record in records:
        label = record["component"] + " " + record.get("slice", "") + " — " + record["sourceMember"]
        if "occurrence" in record:
            label += " (occurrence " + str(record["occurrence"]) + ")"
        for value in ("\\", "[", "]", "<", ">", "*", "_"):
            label = label.replace(value, "\\" + value)
        lines.append("- [" + label + "](" + record["path"] + ")")
    return "\n".join(lines) + "\n"


def collect(litert_archive, onnx_archive, inventory, output):
    """Verify explicit inputs and write a new directory containing only notices."""
    output, inventory = Path(output), Path(inventory)
    require(not output.exists() and not output.is_symlink(), "output directory must be new")
    for parent in output.absolute().parents:
        require(not parent.is_symlink(), "output parent must not be a symlink")
    require(not inventory.is_symlink() and inventory.is_file() and inventory.stat().st_size <= MAX_INVENTORY,
            "inventory must be a bounded regular file")
    with inventory.open("rb") as handle:
        data = handle.read(MAX_INVENTORY + 1)
    require(len(data) <= MAX_INVENTORY, "inventory exceeds size limit")
    parsed = json.loads(data)
    validate_inventory(parsed)
    with pinned_archive(litert_archive, LITERT) as lite_source, pinned_archive(onnx_archive, ONNX) as onnx_source:
        records, objects = notice_plan(lite_source, onnx_source, parsed)
    manifest = {"schemaVersion": 1, "scope": "exact upstream native notice evidence; no legal or distribution clearance",
                "inventorySha256": sha256(data), "sourceBaselineCommit": parsed.get("sourceBaselineCommit"),
                "sourceArchives": [{"name": "CLiteRTLM.xcframework.zip", "sizeBytes": LITERT[0], "sha256": LITERT[1]},
                                   {"name": "Microsoft.ML.OnnxRuntime.1.24.3.nupkg", "sizeBytes": ONNX[0], "sha256": ONNX[1]}],
                "legalClearance": False, "sourceMappingComplete": False, "finalDistributionVerified": False,
                "recordCount": len(records), "objectCount": len(objects),
                "nestedNoticeCount": sum(r["kind"] == "embedded_notice" for r in records), "records": records}
    output.mkdir(parents=True, mode=0o700)
    (output / "objects").mkdir(mode=0o700)
    for path, content in sorted(objects.items()):
        with (output / path).open("xb") as handle:
            handle.write(content)
    with (output / "manifest.json").open("x", encoding="utf-8", newline="\n") as handle:
        json.dump(manifest, handle, indent=2, ensure_ascii=True)
        handle.write("\n")
    with (output / "index.md").open("x", encoding="utf-8", newline="\n") as handle:
        handle.write(markdown(records))
    return {key: manifest[key] for key in ("recordCount", "objectCount", "nestedNoticeCount", "legalClearance")}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--litert-archive", type=Path, required=True)
    parser.add_argument("--onnx-archive", type=Path, required=True)
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        print(json.dumps(collect(args.litert_archive, args.onnx_archive, args.inventory, args.output), sort_keys=True))
    except NoticeError as error:
        print("Native notice collection failed: " + str(error), file=sys.stderr)
        return 1
    except OSError:
        print("Native notice collection failed: input/output access failed", file=sys.stderr)
        return 1
    except (zipfile.BadZipFile, RuntimeError):
        print("Native notice collection failed: archive validation failed", file=sys.stderr)
        return 1
    except (ValueError, KeyError, TypeError):
        print("Native notice collection failed: input validation failed", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
