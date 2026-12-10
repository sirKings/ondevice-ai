#!/usr/bin/env python3
"""Offline source-map attribution evidence for byte-matched Dokka frontend assets."""

import argparse
import base64
from collections import Counter
import hashlib
import gzip
import io
import json
import math
from pathlib import Path
import re
import tarfile
import zipfile
import zlib


BASE_SHA256 = "25f9cce85729aa04d5f906cd67cbac3cdf43e144899cd5344b31355e4700c397"
SOURCE_SHA256 = "3679f3ca52c3d13d0fcec4f6af8837f616b78f637502d97407e0ae6f07556fed"
SOURCE_PREFIX = "dokka-c6cd48aeb43513a45dfe81bcbc8e4a59972fd627/dokka-subprojects/plugin-base-frontend/"
ASSETS = {"main.js": "dokka/scripts/main.js", "main.css": "dokka/styles/main.css"}
MAX_INPUT = 32 * 1024 * 1024
MAX_SOURCES = 10000
MAX_SEGMENTS = 2000000
MAX_TAR_EXPANDED = 128 * 1024 * 1024
BASE64 = {character: index for index, character in enumerate("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/")}


class FrontendError(ValueError):
    pass


def require(condition, code):
    if not condition:
        raise FrontendError(code)


def sha256(raw):
    return hashlib.sha256(raw).hexdigest()


def record(raw):
    return {"sha256": sha256(raw), "sizeBytes": len(raw)}


def regular(path, maximum=MAX_INPUT):
    path = Path(path).absolute()
    require(not any(item.is_symlink() for item in (path, *path.parents)) and path.is_file(), "unsafe_input_file")
    require(path.stat().st_size <= maximum, "input_exceeds_bound")
    with path.open("rb") as source:
        raw = source.read(maximum + 1)
    require(len(raw) <= maximum, "input_exceeds_bound")
    return raw


def strict_json(raw):
    def unique(pairs):
        value = {}
        for key, item in pairs:
            require(key not in value, "duplicate_json_key")
            value[key] = item
        return value
    def finite(value):
        number = float(value)
        require(math.isfinite(number), "nonfinite_json")
        return number
    return json.loads(raw, object_pairs_hook=unique, parse_float=finite,
                      parse_constant=lambda _: (_ for _ in ()).throw(FrontendError("nonfinite_json")))


def package_members(raw, requested):
    require(all(name.startswith("package/") and all(part not in {"", ".", ".."} for part in name.split("/"))
                for name in requested), "unsafe_package_member_name")
    with gzip.GzipFile(fileobj=io.BytesIO(raw)) as compressed:
        expanded = compressed.read(MAX_TAR_EXPANDED + 1)
    require(len(expanded) <= MAX_TAR_EXPANDED, "package_expansion_bound")
    found, total, seen, count = {}, 0, set(), 0
    with tarfile.open(fileobj=io.BytesIO(expanded), mode="r:") as contents:
        for count, member in enumerate(contents, 1):
            total += member.size
            require(count <= 10000 and total <= 128 * 1024 * 1024 and 0 <= member.size <= MAX_INPUT,
                    "package_inventory_bound")
            name = member.name.rstrip("/")
            require(not name.startswith("/") and all(part not in {"", ".", ".."} for part in name.split("/"))
                    and name.split("/")[0] == "package" and "\\" not in name
                    and not any(ord(character) < 32 for character in name), "unsafe_package_inventory_path")
            require(name not in seen and (member.isfile() or member.isdir()), "unsafe_or_duplicate_package_member")
            seen.add(name)
            if name in requested:
                require(member.isfile(), "unsafe_or_duplicate_package_member")
                found[name] = contents.extractfile(member).read()
    return {"members": found, "expandedBytes": len(expanded), "declaredFileBytes": total, "memberCount": count}


def package_member(raw, name):
    return package_members(raw, {name})["members"].get(name)


def package_identity(raw, name, version):
    value = strict_json(raw)
    require(isinstance(value, dict) and value.get("name") == name and value.get("version") == version,
            "package_identity_mismatch")


def validate_lock(original, built):
    require(isinstance(original, dict) and original.get("lockfileVersion") == 3
            and isinstance(original.get("packages"), dict), "unsupported_lock")
    require(isinstance(built, dict) and isinstance(built.get("packages"), dict)
            and set(built["packages"]) == set(original["packages"]), "build_lock_graph_changed")
    overlay = []
    normalized = json.loads(json.dumps(built))
    for path, row in original["packages"].items():
        candidate = normalized["packages"][path]
        if path and "resolved" not in row and "integrity" not in row:
            require(isinstance(candidate.get("resolved"), str)
                    and candidate["resolved"].startswith("https://registry.npmjs.org/")
                    and re.fullmatch(r"sha512-[A-Za-z0-9+/]+={0,2}", candidate.get("integrity", "")),
                    "supplemental_integrity_missing")
            require(len(base64.b64decode(candidate["integrity"][7:], validate=True)) == 64,
                    "invalid_supplemental_integrity")
            del candidate["resolved"]
            del candidate["integrity"]
            overlay.append(path)
    require(normalized == original, "build_lock_graph_or_pins_changed")
    return sorted(overlay)


def unique_zip_member(archive, name):
    entries = [row for row in archive.infolist() if row.filename == name]
    require(len(entries) == 1 and not entries[0].is_dir() and entries[0].file_size <= MAX_INPUT,
            "missing_ambiguous_or_large_zip_member")
    return archive.read(entries[0])


def build_proof(raw, expected_sha256, bindings, assets, overlay):
    require(isinstance(expected_sha256, str) and re.fullmatch(r"[0-9a-f]{64}", expected_sha256)
            and sha256(raw) == expected_sha256, "build_proof_digest_mismatch")
    proof = strict_json(raw)
    require(isinstance(proof, dict) and proof.get("schemaVersion") == 1
            and proof.get("kind") == "operator-recorded-dokka-frontend-reconstruction"
            and proof.get("status") == "passed" and proof.get("independentBuildAttestation") is False,
            "unsupported_build_proof")
    require(proof.get("inputs") == bindings and proof.get("assets") == assets
            and proof.get("supplementedOriginalLockPaths") == overlay, "build_proof_input_or_output_mismatch")
    versions = proof.get("toolVersions")
    require(isinstance(versions, dict) and re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", versions.get("nodeObserved", ""))
            and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", versions.get("npmObserved", ""))
            and versions.get("webpack") == "5.94.0" and versions.get("dokkaSourceExpectedNode") == "20.16.0",
            "invalid_build_tool_versions")
    return proof


def decode_segment(segment):
    require(isinstance(segment, str) and 0 < len(segment) <= 64, "invalid_mapping_segment")
    fields, value, shift = [], 0, 0
    for character in segment:
        require(character in BASE64, "invalid_vlq_character")
        digit = BASE64[character]
        value |= (digit & 31) << shift
        require(value < 2 ** 32 and shift <= 30, "vlq_exceeds_bound")
        if digit & 32:
            shift += 5
        else:
            fields.append(-(value >> 1) if value & 1 else value >> 1)
            value, shift = 0, 0
    require(shift == 0 and len(fields) in {1, 4, 5}, "invalid_mapping_fields")
    return fields


def mapped_sources(source_map, generated):
    require(isinstance(source_map, dict) and source_map.get("version") == 3 and "sections" not in source_map,
            "unsupported_source_map")
    sources, contents = source_map.get("sources"), source_map.get("sourcesContent")
    names, mappings = source_map.get("names"), source_map.get("mappings")
    require(isinstance(sources, list) and 0 < len(sources) <= MAX_SOURCES
            and all(isinstance(name, str) and 0 < len(name) <= 2048 for name in sources), "invalid_sources")
    require(isinstance(contents, list) and len(contents) == len(sources)
            and all(isinstance(value, str) for value in contents), "complete_source_contents_required")
    require(isinstance(names, list) and all(isinstance(value, str) for value in names)
            and isinstance(mappings, str) and len(mappings) <= MAX_INPUT, "invalid_mapping_input")
    require(source_map.get("sourceRoot", "") == "", "unexpected_source_root")
    require(len(generated) <= MAX_INPUT and sum(len(value.encode("utf-8")) for value in contents) <= MAX_INPUT,
            "source_content_bound")
    generated_lengths = [len(line.encode("utf-16-le")) // 2 for line in generated.decode("utf-8").split("\n")]
    original_lengths = [[len(line.encode("utf-16-le")) // 2 for line in value.split("\n")] for value in contents]
    counts = Counter()
    source_index = original_line = original_column = name_index = total = 0
    for generated_line, line in enumerate(mappings.split(";")):
        require(generated_line < len(generated_lengths), "generated_line_out_of_bounds")
        generated_column = 0
        for segment in line.split(",") if line else []:
            total += 1
            require(total <= MAX_SEGMENTS, "mapping_segment_bound")
            fields = decode_segment(segment)
            require(fields[0] >= 0, "generated_columns_not_ordered")
            generated_column += fields[0]
            require(generated_column <= generated_lengths[generated_line],
                    "generated_column_out_of_bounds")
            if len(fields) == 1:
                continue
            source_index += fields[1]
            original_line += fields[2]
            original_column += fields[3]
            require(0 <= source_index < len(sources), "source_index_out_of_bounds")
            require(0 <= original_line < len(original_lengths[source_index]), "original_line_out_of_bounds")
            require(0 <= original_column <= original_lengths[source_index][original_line],
                    "original_column_out_of_bounds")
            if len(fields) == 5:
                name_index += fields[4]
                require(0 <= name_index < len(names), "name_index_out_of_bounds")
            counts[source_index] += 1
    return counts, total


def classify(source, packages):
    prefix = "webpack://search/"
    require(source.startswith(prefix) and not any(ord(character) < 32 for character in source), "unexpected_source_name")
    relative = source[len(prefix):]
    if relative.startswith("webpack/"):
        webpack = packages.get("node_modules/webpack")
        require(isinstance(webpack, dict) and isinstance(webpack.get("version"), str), "webpack_version_missing")
        return {"kind": "webpack-generated-runtime", "package": "webpack", "version": webpack["version"],
                "lockPath": "node_modules/webpack", "originalMember": None}
    require(relative.startswith("./"), "unexpected_source_name")
    relative = relative[2:].split("?", 1)[0]
    require(not relative.startswith("/") and all(part not in {"", ".", ".."} for part in relative.split("/")),
            "unsafe_source_name")
    if relative.startswith("src/main/"):
        return {"kind": "dokka-source", "package": "Dokka", "version": "2.3.0", "originalMember": relative}
    if relative.startswith("node_modules/"):
        keys = [key for key in packages if key and relative.startswith(key + "/")]
        if keys:
            key = max(keys, key=len)
            row = packages[key]
            return {"kind": "npm-package-source", "package": key.rsplit("node_modules/", 1)[1],
                    "version": row["version"], "lockPath": key,
                    "originalMember": "package/" + relative[len(key) + 1:]}
    return {"kind": "unclassified-source", "originalMember": None}


def analyze_asset(name, production, rebuilt, source_map_raw, packages, notice_components, original):
    result = {"asset": name, "production": record(production), "rebuilt": record(rebuilt),
              "bytesMatch": production == rebuilt, "sourceMap": record(source_map_raw), "sourceMapAnalyzed": False}
    if production != rebuilt:
        return result
    source_map = strict_json(source_map_raw)
    require(source_map.get("file") == name, "source_map_file_mismatch")
    require(("sourceMappingURL=" + name + ".map").encode() in rebuilt[-256:], "source_map_reference_missing")
    counts, segments = mapped_sources(source_map, rebuilt)
    rows = []
    for index, (source, content) in enumerate(zip(source_map["sources"], source_map["sourcesContent"])):
        classification = classify(source, packages)
        raw = content.encode("utf-8")
        row = {"index": index, "source": source, "mappedSegmentCount": counts[index],
               "sourceContent": record(raw), **classification}
        if classification.get("package"):
            row["retainedNoticeRecordFound"] = (classification["package"], classification["version"]) in notice_components
        if classification["originalMember"] is not None:
            candidate = original(classification)
            row["originalFileFound"] = candidate is not None
            if candidate is not None:
                row["originalFile"] = record(candidate)
                row["sourceContentMatchesOriginalFile"] = raw == candidate
        rows.append(row)
    result.update(sourceMapAnalyzed=True, sourceCount=len(rows), mappedSourceCount=len(counts),
                  unmappedSourceCount=len(rows) - len(counts), mappingSegmentCount=segments,
                  mappedKindCounts=dict(Counter(row["kind"] for row in rows if row["mappedSegmentCount"])), sources=rows)
    return result


def review(archive, source_archive, rebuilt_directory, lock_path, notice_manifest, package_cache,
           proof_path, expected_proof_sha256):
    archive_raw, source_raw = regular(archive), regular(source_archive)
    require(sha256(archive_raw) == BASE_SHA256 and sha256(source_raw) == SOURCE_SHA256, "dokka_input_pin_mismatch")
    lock_raw, notice_raw = regular(lock_path), regular(notice_manifest)
    lock, manifest = strict_json(lock_raw), strict_json(notice_raw)
    packages = lock["packages"]
    notice_components = {(row["name"], row["version"]) for row in manifest["components"]}
    cache = Path(package_cache)
    indexes, expanded_bytes = {}, 0
    with zipfile.ZipFile(io.BytesIO(archive_raw)) as production, zipfile.ZipFile(io.BytesIO(source_raw)) as dokka:
        original_lock_raw = unique_zip_member(dokka, SOURCE_PREFIX + "package-lock.json")
        overlay = validate_lock(strict_json(original_lock_raw), lock)
        observed_assets, asset_inputs, requested = {}, [], {}
        for name, member in ASSETS.items():
            production_raw = unique_zip_member(production, member)
            rebuilt_raw = regular(Path(rebuilt_directory) / name)
            map_raw = regular(Path(rebuilt_directory) / (name + ".map"))
            observed_assets[name] = {"production": record(production_raw), "rebuilt": record(rebuilt_raw), "sourceMap": record(map_raw)}
            asset_inputs.append((name, production_raw, rebuilt_raw, map_raw))
        bindings = {"dokkaArchive": record(archive_raw), "dokkaSourceArchive": record(source_raw),
                    "originalLock": record(original_lock_raw), "buildLock": record(lock_raw)}
        proof_raw = regular(proof_path)
        proof = build_proof(proof_raw, expected_proof_sha256, bindings, observed_assets, overlay)
        require(packages["node_modules/webpack"]["version"] == proof["toolVersions"]["webpack"], "webpack_version_mismatch")
        for name, production_raw, rebuilt_raw, map_raw in asset_inputs:
            if production_raw == rebuilt_raw:
                mapped = strict_json(map_raw)
                sources = mapped.get("sources")
                require(isinstance(sources, list) and 0 < len(sources) <= MAX_SOURCES, "invalid_sources")
                for source in sources:
                    require(isinstance(source, str) and len(source) <= 2048, "invalid_sources")
                    row = classify(source, packages)
                    if row["kind"] == "npm-package-source":
                        requested.setdefault(row["lockPath"], set()).add(row["originalMember"])

        def original(row):
            nonlocal expanded_bytes
            name = row["originalMember"]
            if row["kind"] == "dokka-source":
                if not any(item.filename == SOURCE_PREFIX + name for item in dokka.infolist()):
                    return None
                return unique_zip_member(dokka, SOURCE_PREFIX + name)
            lock_row = packages[row["lockPath"]]
            integrity = lock_row.get("integrity", "")
            require(isinstance(integrity, str) and re.fullmatch(r"sha512-[A-Za-z0-9+/]+={0,2}", integrity), "package_integrity_missing")
            expected = base64.b64decode(integrity[7:], validate=True)
            require(len(expected) == 64, "invalid_package_integrity")
            key = expected.hex()
            if key not in indexes:
                raw = regular(cache / "_cacache/content-v2/sha512" / key[:2] / key[2:4] / key[4:])
                require(hashlib.sha512(raw).digest() == expected, "package_archive_integrity_mismatch")
                names = {"package/package.json"}
                for lock_name, wanted in requested.items():
                    if packages[lock_name].get("integrity") == integrity:
                        names |= wanted
                indexes[key] = package_members(raw, names)
                expanded_bytes += indexes[key]["expandedBytes"]
                require(expanded_bytes <= 512 * 1024 * 1024, "aggregate_package_inventory_bound")
            package_raw = indexes[key]["members"].get("package/package.json")
            require(package_raw is not None, "package_identity_missing")
            package_identity(package_raw, row["package"], row["version"])
            return indexes[key]["members"].get(name)
        assets = []
        for name, production_raw, rebuilt_raw, map_raw in asset_inputs:
            assets.append(analyze_asset(name, production_raw, rebuilt_raw, map_raw, packages, notice_components, original))
    mapped = [row for asset in assets for row in asset.get("sources", []) if row["mappedSegmentCount"]]
    components = sorted({(row["package"], row["version"]) for row in mapped if row.get("package")})
    missing = [{"package": name, "version": version} for name, version in components if (name, version) not in notice_components]
    return {"schemaVersion": 1, "scope": "Source-map references from exact-byte reproduced Dokka assets; no universal surviving-module or legal-clearance claim.",
            "status": "byte-matched-source-maps-reviewed" if all(asset["bytesMatch"] for asset in assets) else "rebuilt-assets-do-not-match",
            "inputs": {**bindings, "noticeManifest": record(notice_raw), "operatorBuildProof": record(proof_raw)},
            "operatorBuildProofScope": "Operator-produced local provenance; not an independent build attestation.",
            "toolVersions": proof["toolVersions"], "supplementedOriginalLockPaths": overlay,
            "assets": assets, "mappedComponentCount": len(components),
            "mappedComponents": [{"package": name, "version": version} for name, version in components],
            "mappedComponentsWithoutRetainedNoticeRecord": missing,
            "unclassifiedMappedSourceCount": sum(row["kind"] == "unclassified-source" for row in mapped),
            "packageTarballsIndependentlyVerifiedWhileReadingSources": len(indexes),
            "packageSourceInventoryExpandedBytes": expanded_bytes,
            "controls": {"completeDependencyAttribution": False, "sourceMappingComplete": False,
                         "legalClearance": False, "publicationAuthorized": False},
            "limitations": ["A source-map source is called mapped only when a VLQ segment references its index; unmapped entries are retained separately.",
                            "Mapped source contents can be transformed/generated. Original-file byte comparisons are recorded individually.",
                            "Webpack bootstrap/runtime entries remain explicit generated contributors rather than being excluded as build tools.",
                            "This does not establish universal optimized-module survival, copyright applicability, license compatibility or legal sufficiency."]}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("archive", "source-archive", "rebuilt-directory", "lock", "notice-manifest", "package-cache", "build-proof", "output"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--expected-build-proof-sha256", required=True)
    args = parser.parse_args(argv)
    try:
        output_path = args.output.absolute()
        require(not any(path.is_symlink() for path in (output_path, *output_path.parents))
                and output_path.parent.is_dir(), "unsafe_output_path")
        result = review(args.archive, args.source_archive, args.rebuilt_directory, args.lock, args.notice_manifest,
                        args.package_cache, args.build_proof, args.expected_build_proof_sha256)
        with output_path.open("x") as output:
            json.dump(result, output, indent=2, sort_keys=True)
            output.write("\n")
    except FrontendError as error:
        print(json.dumps({"status": "rejected", "classification": str(error)}))
        return 2
    except (OSError, EOFError, ValueError, KeyError, TypeError, zipfile.BadZipFile, tarfile.TarError, zlib.error):
        print(json.dumps({"status": "rejected", "classification": "invalid-or-unavailable-evidence"}))
        return 2
    print(json.dumps({key: result[key] for key in ("status", "mappedComponentCount", "mappedComponentsWithoutRetainedNoticeRecord", "unclassifiedMappedSourceCount")}))
    return 0 if (result["status"] == "byte-matched-source-maps-reviewed"
                 and not result["mappedComponentsWithoutRetainedNoticeRecord"]
                 and result["unclassifiedMappedSourceCount"] == 0) else 1


if __name__ == "__main__":
    raise SystemExit(main())
