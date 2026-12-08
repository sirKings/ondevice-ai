#!/usr/bin/env python3
"""Verify pinned documentation assets and exact delivered notice resources offline.

This verifies retained bytes and correspondence declarations, not legal clearance
or a complete inventory of code inside compiled frontend bundles. Never renders
or executes HTML, JavaScript or fonts, and never downloads or signs anything.
"""

import argparse
import hashlib
import html
import io
import json
import math
from pathlib import Path, PurePosixPath
import re
import stat
import sys
import zipfile


DEFAULT_BUNDLE = Path(__file__).resolve().parent / "documentation"
PREFIX = "META-INF/documentation-notices/"
ASSET_ROOTS = {"images", "scripts", "styles", "ui-kit"}
ASSET_SUFFIXES = {".js", ".css", ".map", ".woff", ".woff2", ".ttf", ".otf", ".svg", ".png", ".jpg", ".jpeg", ".gif", ".ico", ".webp", ".wasm"}
GENERATED = {"scripts/pages.json", "scripts/sourceset_dependencies.js"}
BASE_SHA256 = "25f9cce85729aa04d5f906cd67cbac3cdf43e144899cd5344b31355e4700c397"
MAX_FILE = 16 * 1024 * 1024
MAX_TOTAL = 128 * 1024 * 1024
MAX_BUNDLE = 4 * 1024 * 1024


class NoticeError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise NoticeError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def render_notice_page(components, resources):
    """Render retained licence texts as text, without scripts or remote assets."""
    parts = ["<!doctype html>\n<html lang=\"en\"><meta charset=\"utf-8\">",
             "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">",
             "<title>Documentation third-party notices</title>",
             "<style>body{font-family:system-ui,sans-serif;max-width:72rem;margin:2rem auto;padding:0 1rem}"
             "pre{white-space:pre-wrap;overflow-wrap:anywhere}section{margin:2rem 0}</style>",
             "<h1>Documentation third-party notices</h1>",
             "<p>Original retained licence and notice texts for pinned documentation assets and conservative "
             "dependency candidates. Inclusion does not establish that every candidate occurs in compiled "
             "bundles or that dependency attribution and source mapping are complete.</p>"]
    seen = set()
    for component in sorted(components, key=lambda item: item["id"]):
        parts.append("<section><h2>" + html.escape(component.get("name", component["id"])) + " " +
                     html.escape(component.get("version", "")) + "</h2>")
        for name in sorted(component["noticePaths"]):
            parts.append("<h3>" + html.escape(name) + "</h3>")
            if name in seen:
                parts.append("<p>The identical retained file is included in a preceding section.</p>")
            else:
                parts.append("<pre>" + html.escape(resources[name].decode("utf-8")) + "</pre>")
                seen.add(name)
        parts.append("</section>")
    parts.append("</html>\n")
    return "\n".join(parts).encode("utf-8")


def safe_path(value):
    require(isinstance(value, str) and 0 < len(value) <= 512, "invalid_relative_path")
    require(not any(ord(c) < 32 or ord(c) == 127 for c in value) and "\\" not in value and ":" not in value,
            "invalid_relative_path")
    path = PurePosixPath(value)
    require(not path.is_absolute() and all(part not in {"", ".", "..", ".git"} for part in value.split("/")),
            "unsafe_relative_path")
    return value


def regular(path, maximum=MAX_FILE):
    path = Path(path).absolute()
    require(not any(p.is_symlink() for p in (path, *path.parents)), "symlink_input")
    require(path.is_file(), "regular_file_required")
    with path.open("rb") as source:
        require(path.stat().st_size <= maximum, "file_bound_exceeded")
        data = source.read(maximum + 1)
    require(len(data) <= maximum, "file_bound_exceeded")
    return data


def strict_json(data):
    def pairs(items):
        result = {}
        for key, value in items:
            require(key not in result, "duplicate_json_key")
            result[key] = value
        return result

    def constant(_):
        raise NoticeError("nonfinite_json")

    def finite(value):
        number = float(value)
        require(math.isfinite(number), "nonfinite_json")
        return number

    return json.loads(data.decode("utf-8"), object_pairs_hook=pairs, parse_constant=constant, parse_float=finite)


def record(row):
    require(isinstance(row, dict) and {"path", "sizeBytes", "sha256"} <= row.keys(), "invalid_digest_record")
    safe_path(row["path"])
    require(type(row["sizeBytes"]) is int and 0 < row["sizeBytes"] <= MAX_FILE, "invalid_digest_size")
    require(isinstance(row["sha256"], str) and re.fullmatch(r"[a-f0-9]{64}", row["sha256"]), "invalid_digest")
    return row


def load_bundle(directory=DEFAULT_BUNDLE):
    directory = Path(directory).absolute()
    raw = regular(directory / "manifest.json", MAX_BUNDLE)
    manifest = strict_json(raw)
    require(isinstance(manifest, dict) and type(manifest.get("schemaVersion")) is int and
            manifest["schemaVersion"] == 1 and manifest.get("dokkaVersion") == "2.3.0", "unsupported_notice_manifest")
    require(manifest.get("baseArchiveSha256") == BASE_SHA256, "dokka_archive_pin_mismatch")
    controls = manifest.get("controls")
    require(isinstance(controls, dict) and set(controls) ==
            {"legalClearance", "sourceMappingComplete", "completeDependencyAttribution", "publicationAuthorized"} and
            all(value is False for value in controls.values()), "unsupported_clearance_claim")
    components = manifest.get("components")
    require(isinstance(components, list) and 0 < len(components) <= 128, "invalid_component_inventory")
    identities = [item.get("id") for item in components if isinstance(item, dict)]
    require(len(identities) == len(components) and all(isinstance(x, str) and re.fullmatch(r"[a-z0-9][a-z0-9_.-]*", x)
            for x in identities) and len(set(identities)) == len(identities), "invalid_component_identity")
    assets = manifest.get("assets")
    files = manifest.get("files")
    require(isinstance(assets, list) and 0 < len(assets) <= 256 and isinstance(files, list) and
            0 < len(files) <= 512, "invalid_notice_inventory")
    expected_assets, resources = {}, {"manifest.json": raw}
    for item in assets:
        row = record(item)
        name = row["path"]
        require(name not in expected_assets and name.split("/")[0] in ASSET_ROOTS and name not in GENERATED,
                "invalid_asset_inventory")
        ids = row.get("componentIds")
        require(isinstance(ids, list) and ids and len(ids) == len(set(ids)) and set(ids) <= set(identities),
                "invalid_asset_component_mapping")
        expected_assets[name] = row
    for item in files:
        row = record(item)
        name = row["path"]
        require(name not in resources, "duplicate_notice_resource")
        data = regular(directory / name, MAX_BUNDLE)
        require(len(data) == row["sizeBytes"] and digest(data) == row["sha256"], "notice_resource_digest_mismatch")
        require(b"\0" not in data, "binary_notice_resource")
        data.decode("utf-8")
        resources[name] = data
    require({"index.md", "third-party-notices.html"} <= resources.keys() and
            sum(map(len, resources.values())) <= MAX_BUNDLE, "notice_bundle_bound_or_index")
    for component in components:
        names = component.get("noticePaths")
        require(isinstance(names, list) and names and len(set(names)) == len(names) and
                all(name.startswith("licenses/") and name in resources for name in names), "component_notice_missing")
    require(resources["third-party-notices.html"] == render_notice_page(components, resources), "notice_page_does_not_match_retained_texts")
    actual = set()
    for path in directory.rglob("*"):
        require(not path.is_symlink() and (path.is_dir() or path.is_file()), "unsafe_notice_bundle_entry")
        if path.is_file():
            actual.add(safe_path(path.relative_to(directory).as_posix()))
    require(actual == set(resources), "notice_bundle_file_inventory_mismatch")
    return manifest, expected_assets, resources


def generated_metadata(name, data, module):
    require(0 < len(data) <= MAX_FILE, "generated_metadata_bound")
    if name == "scripts/pages.json":
        rows = strict_json(data)
        require(isinstance(rows, list) and 0 < len(rows) <= 100000 and all(isinstance(row, dict) for row in rows),
                "invalid_generated_search_metadata")
    else:
        prefix, suffix = b"sourceset_dependencies='", b"'"
        require(data.startswith(prefix) and data.endswith(suffix), "unexpected_generated_script")
        require(all(terminator not in data for terminator in (b"\n", b"\r", b"\xe2\x80\xa8", b"\xe2\x80\xa9")),
                "generated_script_contains_literal_line_terminator")
        rows = strict_json(data[len(prefix):-len(suffix)])
        require(isinstance(rows, dict) and 0 < len(rows) <= 64, "invalid_generated_sourcesets")
        expected_prefix = ":" + module + "/"
        for source, targets in rows.items():
            require(isinstance(source, str) and source.startswith(expected_prefix) and
                    re.fullmatch(r":[a-z0-9-]+/[A-Za-z0-9_]+", source) and isinstance(targets, list) and
                    len(targets) <= 64 and all(isinstance(target, str) and target in rows for target in targets),
                    "invalid_generated_sourceset_reference")


def verify_assets(names, read, module, expected):
    require(isinstance(module, str) and re.fullmatch(r"[a-z0-9][a-z0-9-]{0,100}", module), "invalid_module")
    actual = {name for name in names if not name.startswith(PREFIX) and
              (name.split("/")[0] in ASSET_ROOTS or PurePosixPath(name).suffix.lower() in ASSET_SUFFIXES)}
    require(actual == set(expected) | GENERATED, "documentation_asset_inventory_mismatch")
    for name, row in expected.items():
        data = read(name)
        require(len(data) == row["sizeBytes"] and digest(data) == row["sha256"], "documentation_asset_digest_mismatch")
    for name in GENERATED:
        generated_metadata(name, read(name), module)


def verify_directory(documentation, module, bundle=DEFAULT_BUNDLE):
    manifest, assets, resources = load_bundle(bundle)
    documentation = Path(documentation).absolute()
    names = set()
    for path in documentation.rglob("*"):
        require(not path.is_symlink() and (path.is_dir() or path.is_file()), "unsafe_documentation_entry")
        if path.is_file():
            names.add(safe_path(path.relative_to(documentation).as_posix()))
    verify_assets(names, lambda name: regular(documentation / name), module, assets)
    return result(module, manifest, assets, resources, "generated_directory_assets_verified")


def verify_archive(archive, module, bundle=DEFAULT_BUNDLE):
    manifest, assets, resources = load_bundle(bundle)
    data = regular(archive, MAX_TOTAL)
    with zipfile.ZipFile(io.BytesIO(data)) as source:
        infos = source.infolist()
        require(0 < len(infos) <= 30000 and len({i.filename for i in infos}) == len(infos) and
                sum(i.file_size for i in infos) <= MAX_TOTAL, "archive_inventory_bound")
        members = {}
        for item in infos:
            name = safe_path(item.filename.rstrip("/"))
            mode = stat.S_IFMT(item.external_attr >> 16)
            require(mode in {0, stat.S_IFREG, stat.S_IFDIR} and not item.flag_bits & 1 and
                    item.compress_type in {zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED} and item.file_size <= MAX_FILE,
                    "unsafe_archive_member")
            require(mode != stat.S_IFDIR or item.is_dir(), "inconsistent_archive_directory")
            if not item.is_dir():
                members[name] = item

        def read(name):
            item = members[name]
            with source.open(item) as handle:
                content = handle.read(MAX_FILE + 1)
            require(len(content) == item.file_size <= MAX_FILE, "archive_read_bound")
            return content

        verify_assets(set(members), read, module, assets)
        names = {name[len(PREFIX):] for name in members if name.startswith(PREFIX)}
        require(names == set(resources), "delivered_notice_inventory_mismatch")
        for name, expected in resources.items():
            require(read(PREFIX + name) == expected, "delivered_notice_bytes_mismatch")
        require("third-party-notices.html" in members and
                read("third-party-notices.html") == resources["third-party-notices.html"], "readable_notice_page_missing_or_changed")
    return result(module, manifest, assets, resources, "archive_notice_delivery_verified")


def result(module, manifest, assets, resources, status):
    return {"schemaVersion": 1, "status": status, "module": module, "dokkaVersion": manifest["dokkaVersion"],
            "pinnedStaticAssetCount": len(assets), "generatedMetadataFileCount": len(GENERATED),
            "noticeResourceCount": len(resources), "componentRecordCount": len(manifest["components"]),
            "noticeManifestSha256": digest(resources["manifest.json"]), "controls": manifest["controls"],
            "scope": "Exact asset/resource bytes and declared correspondence; compiled dependency inventory and legal sufficiency remain separate."}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--documentation", type=Path)
    inputs.add_argument("--archive", type=Path)
    parser.add_argument("--module", required=True)
    parser.add_argument("--bundle", type=Path, default=DEFAULT_BUNDLE)
    args = parser.parse_args(argv)
    try:
        report = (verify_archive(args.archive, args.module, args.bundle) if args.archive else
                  verify_directory(args.documentation, args.module, args.bundle))
    except (OSError, ValueError, TypeError, KeyError, AttributeError, RuntimeError, UnicodeError, RecursionError, zipfile.BadZipFile):
        print(json.dumps({"status": "failed", "classification": "documentation_notice_validation_failed"}))
        return 1
    print(json.dumps(report, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
