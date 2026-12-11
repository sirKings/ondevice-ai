#!/usr/bin/env python3
"""Stage a new, offline Apple distribution candidate; never build or publish.

The producer's RELEASE assertion is bound to the exact framework tree. Object
metadata proves architecture/platform and static linkage, not optimization or
source provenance. All distribution/legal/security clearance remains open.
"""

import argparse
from contextlib import ExitStack
import hashlib
import importlib.util
import json
import os
from pathlib import Path, PurePosixPath
import plistlib
import re
import shutil
import stat
import struct
import tempfile
from urllib.parse import urlsplit
import zipfile


REPO = Path(__file__).resolve().parents[2]
VERSION = "0.1.0-alpha1"
APPROVED_VERSIONS = ("0.1.0-alpha1", "0.1.0-alpha2")
GROUP = "io.github.sirkings.ondeviceai"
PLATFORMS = ["ios-arm64", "ios-arm64-simulator"]
ONNX_PIN = (125168387, "e4ab3b236c1b803e1e7167fe9a75caa1b82a2fd4ae82abbd130937c07517bcdb")
ONNX_INNER = (50209008, "c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142")
LITERT_PIN = (94534683, "ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7")
ONNX_MEMBER = "runtimes/ios/native/onnxruntime.xcframework.zip"
MAX_FILE = 128 * 1024 * 1024
MAX_TREE = 256 * 1024 * 1024
HOME_PATH = re.compile(rb"(?:/Users/|/home/|[A-Za-z]:[\\/]Users[\\/])[^\x00\s\"<>]{1,200}")


class DistributionError(ValueError):
    """An input is outside the deliberately narrow candidate contract."""


def require(condition, message):
    if not condition:
        raise DistributionError(message)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, ensure_ascii=True, sort_keys=True, separators=(",", ":")).encode("utf-8")


def safe_path(name):
    require(isinstance(name, str) and 0 < len(name) <= 512 and name.isascii(), "invalid relative path")
    require(re.fullmatch(r"[A-Za-z0-9_./-]+", name), "non-portable relative path")
    require(not any(ord(c) < 32 or ord(c) == 127 for c in name) and "\\" not in name and ":" not in name,
            "non-portable relative path")
    path = PurePosixPath(name)
    require(not path.is_absolute() and all(p not in ("", ".", "..") for p in name.split("/")), "unsafe relative path")
    return name


def regular_bytes(path, maximum=MAX_FILE):
    path = Path(path)
    require(not path.is_symlink(), "input must not be a symlink")
    with path.open("rb") as handle:
        info = os.fstat(handle.fileno())
        require(stat.S_ISREG(info.st_mode) and 0 <= info.st_size <= maximum, "input must be a bounded regular file")
        data = handle.read(maximum + 1)
        require(len(data) == info.st_size <= maximum, "input changed or exceeded its bound")
    return data


def file_hash(path):
    with Path(path).open("rb") as handle:
        digest = hashlib.sha256()
        size = 0
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            size += len(chunk)
            require(size <= MAX_FILE, "input exceeds file bound")
            digest.update(chunk)
    return size, digest.hexdigest()


def framework_tree(framework):
    """Return file records and their canonical digest, shared with the producer.

    Records are sorted by relative POSIX path and contain exactly path,
    sizeBytes, sha256, and integer stat.S_IMODE(mode). Directories are omitted.
    """
    framework = Path(framework)
    require(not framework.is_symlink() and framework.is_dir(), "framework must be a real directory")
    records, names, total = [], set(), 0
    for path in sorted(framework.rglob("*")):
        relative = safe_path(path.relative_to(framework).as_posix())
        require(not any(part.startswith(".") for part in PurePosixPath(relative).parts), "hidden framework member")
        require(relative.casefold() not in names, "colliding framework member")
        names.add(relative.casefold())
        info = path.lstat()
        require(stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode), "framework link or special member")
        if stat.S_ISDIR(info.st_mode):
            continue
        size, digest = file_hash(path)
        total += size
        require(total <= MAX_TREE and len(records) < 2048, "framework tree exceeds bounds")
        records.append({"path": relative, "sizeBytes": size, "sha256": digest, "mode": stat.S_IMODE(info.st_mode)})
    require(records, "empty framework")
    return records, sha256(canonical(records))


def no_private_paths(data):
    require(HOME_PATH.search(data) is None and str(REPO).encode() not in data,
            "first-party input contains a recognized absolute home/workspace path")


def json_object(data):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "duplicate JSON key")
            result[key] = value
        return result
    value = json.loads(data, object_pairs_hook=unique)
    require(isinstance(value, dict), "expected a JSON object")
    return value


def validate_provenance(path, tree_digest, kind, version):
    data = regular_bytes(path, 64 * 1024)
    no_private_paths(data)
    value = json_object(data)
    required = {"schemaVersion", "buildType", "role", "sourceRevision", "frameworkTreeSha256", "producerTask",
                "group", "version", "kotlinVersion", "xcodeBuild", "targetPlatforms", "sourceState", "sourceInputsSha256"}
    optional = {"buildLogSha256", "buildLogSizeBytes", "sdkCoordinates"}
    require(required <= value.keys() <= required | optional, "unexpected provenance fields")
    require(type(value["schemaVersion"]) is int and value["schemaVersion"] == 1, "unsupported provenance schema")
    role = "standalone" if kind == "standalone" else "app-owned"
    require(value["buildType"] == "RELEASE" and value["role"] == role, "provenance build type or role mismatch")
    require(value["frameworkTreeSha256"] == tree_digest, "framework does not match producer provenance")
    require(value["version"] == version and isinstance(value["group"], str) and
            re.fullmatch(r"[A-Za-z0-9_]+(?:\.[A-Za-z0-9_-]+)+", value["group"]) and
            (kind != "standalone" or value["group"] == GROUP), "provenance coordinate mismatch")
    if "sdkCoordinates" in value:
        require(value["sdkCoordinates"] == {"group": GROUP, "version": version}, "SDK coordinates mismatch")
    require(value["targetPlatforms"] == PLATFORMS, "provenance platform mismatch")
    require(value["sourceState"] == "worktree_candidate_over_revision", "unsupported source state")
    require(isinstance(value["sourceRevision"], str) and re.fullmatch(r"[0-9a-f]{40}", value["sourceRevision"]),
            "invalid source revision")
    for key in ["sourceInputsSha256"] + (["buildLogSha256"] if "buildLogSha256" in value else []):
        require(isinstance(value[key], str) and re.fullmatch(r"[0-9a-f]{64}", value[key]), "invalid provenance digest")
    require(("buildLogSha256" in value) == ("buildLogSizeBytes" in value), "incomplete build log binding")
    if "buildLogSizeBytes" in value:
        require(type(value["buildLogSizeBytes"]) is int and 0 < value["buildLogSizeBytes"] <= 64 * 1024 * 1024,
                "invalid build log size")
    for key in ["producerTask", "kotlinVersion", "xcodeBuild"]:
        require(isinstance(value[key], str) and re.fullmatch(r"[A-Za-z0-9_.: -]{1,160}", value[key]),
                "invalid producer metadata")
    require("ReleaseXCFramework" in value["producerTask"], "producer did not identify a Release XCFramework task")
    return value, {"sizeBytes": len(data), "sha256": sha256(data)}


def plist(path):
    try:
        data = regular_bytes(path, 1024 * 1024)
        no_private_paths(data)
        result = plistlib.loads(data)
    except (plistlib.InvalidFileException, ValueError, TypeError) as error:
        raise DistributionError("invalid framework plist") from error
    require(isinstance(result, dict), "invalid framework plist root")
    return result


def static_arm64_archive(data, platform):
    """Inspect Darwin archive members and Mach-O platform commands, without tools."""
    require(data.startswith(b"!<arch>\n"), "first-party framework must contain a static archive")
    offset, count = 8, 0
    while offset < len(data):
        header = data[offset:offset + 60]
        require(len(header) == 60 and header[58:] == b"`\n", "invalid static archive header")
        try:
            size = int(header[48:58].decode("ascii").strip())
            name = header[:16].decode("ascii").strip()
        except (ValueError, UnicodeError) as error:
            raise DistributionError("invalid static archive member") from error
        require(0 <= size <= len(data) - offset - 60, "invalid static archive member size")
        payload = data[offset + 60:offset + 60 + size]
        if name.startswith("#1/"):
            try:
                name_size = int(name[3:])
                require(0 < name_size <= len(payload), "invalid extended archive name")
                name = payload[:name_size].rstrip(b"\0").decode("ascii")
            except (ValueError, UnicodeError) as error:
                raise DistributionError("invalid extended archive name") from error
            payload = payload[name_size:]
        if not name.startswith("__.SYMDEF"):
            require(len(payload) >= 32 and payload[:4] == b"\xcf\xfa\xed\xfe", "non-Mach-O archive object")
            _, cpu, subtype, filetype, commands, command_bytes, _, _ = struct.unpack_from("<IiiIIIII", payload)
            require(cpu == 0x0100000c and subtype & 0x00ffffff in (0, 1) and filetype == 1 and 0 < commands <= 1024 and
                    0 < command_bytes <= len(payload) - 32, "non-arm64 or malformed archive object")
            cursor, platforms = 32, []
            for _ in range(commands):
                require(cursor + 8 <= 32 + command_bytes, "truncated Mach-O command")
                command, length = struct.unpack_from("<II", payload, cursor)
                require(length >= 8 and cursor + length <= 32 + command_bytes, "invalid Mach-O command size")
                if command == 0x32:
                    require(length >= 24, "truncated Mach-O platform command")
                    platforms.append(struct.unpack_from("<I", payload, cursor + 8)[0])
                    require(struct.unpack_from("<I", payload, cursor + 12)[0] <= 0x110000,
                            "archive object minimum OS exceeds package deployment target")
                cursor += length
            require(cursor == 32 + command_bytes and platforms == [platform], "archive object platform mismatch")
            count += 1
            require(count <= 20000, "too many archive objects")
        offset += 60 + size + size % 2
    require(offset == len(data) and count > 0, "empty or truncated static archive")
    return count


def framework_identity(framework, records):
    framework = Path(framework)
    root = plist(framework / "Info.plist")
    require(root.get("CFBundlePackageType") == "XFWK" and root.get("XCFrameworkFormatVersion") == "1.0",
            "invalid XCFramework metadata")
    libraries = root.get("AvailableLibraries")
    require(isinstance(libraries, list) and len(libraries) == 2 and all(isinstance(x, dict) for x in libraries),
            "expected two first-party framework slices")
    require(sorted(x.get("LibraryIdentifier", "") for x in libraries) == PLATFORMS, "unsupported first-party slices")
    identities = []
    for library in sorted(libraries, key=lambda x: x["LibraryIdentifier"]):
        identifier = library["LibraryIdentifier"]
        simulator = identifier.endswith("-simulator")
        require(library.get("SupportedArchitectures") == ["arm64"] and library.get("SupportedPlatform") == "ios" and
                library.get("SupportedPlatformVariant") == ("simulator" if simulator else None), "slice platform mismatch")
        require(library.get("LibraryPath") == "OnDeviceAI.framework" and
                library.get("BinaryPath") == "OnDeviceAI.framework/OnDeviceAI", "slice binary/module path mismatch")
        base = framework / identifier / "OnDeviceAI.framework"
        info = plist(base / "Info.plist")
        require(info.get("CFBundleExecutable") == info.get("CFBundleName") == "OnDeviceAI" and
                info.get("CFBundlePackageType") == "FMWK", "framework executable identity mismatch")
        require(info.get("CFBundleSupportedPlatforms") == (["iPhoneSimulator"] if simulator else ["iPhoneOS"]),
                "framework supported platform mismatch")
        bundle = info.get("CFBundleIdentifier")
        require(isinstance(bundle, str) and re.fullmatch(r"[A-Za-z0-9.-]{1,160}", bundle), "invalid framework bundle identity")
        for key in ["CFBundleVersion", "CFBundleShortVersionString", "MinimumOSVersion"]:
            require(isinstance(info.get(key), str) and re.fullmatch(r"[0-9]+(?:\.[0-9]+){0,2}", info[key]),
                    "invalid framework version metadata")
        minimum = [int(part) for part in info["MinimumOSVersion"].split(".")]
        require(tuple(minimum + [0] * (3 - len(minimum))) <= (17, 0, 0),
                "framework minimum OS exceeds package deployment target")
        module = regular_bytes(base / "Modules/module.modulemap", 64 * 1024).decode("utf-8")
        require(re.search(r'framework\s+module\s+"?OnDeviceAI"?\s*\{', module) and
                'umbrella header "OnDeviceAI.h"' in module, "framework module/header mismatch")
        header = regular_bytes(base / "Headers/OnDeviceAI.h", 4 * 1024 * 1024)
        require(all(('swift_name("' + name + '")').encode() in header
                    for name in ["OnDeviceAi", "AppleBackend", "JsonOutputConstraint"]), "missing companion API exports")
        binary = regular_bytes(base / "OnDeviceAI")
        for data in [binary, header, module.encode()]:
            no_private_paths(data)
        object_count = static_arm64_archive(binary, 7 if simulator else 2)
        identities.append({"slice": identifier, "module": "OnDeviceAI", "bundleIdentifier": bundle,
                           "bundleVersion": info.get("CFBundleVersion"), "shortVersion": info.get("CFBundleShortVersionString"),
                           "minimumOSVersion": info.get("MinimumOSVersion"), "staticObjectCount": object_count,
                           "headerSha256": sha256(header)})
    require(len({x["bundleIdentifier"] for x in identities}) == 1, "slice bundle identities differ")
    expected = {"Info.plist"} | {identifier + "/OnDeviceAI.framework/" + relative for identifier in PLATFORMS
                                  for relative in ["Info.plist", "OnDeviceAI", "Headers/OnDeviceAI.h", "Modules/module.modulemap"]}
    require({record["path"] for record in records} == expected, "unexpected or missing first-party framework member")
    return {"module": "OnDeviceAI", "linkage": "static", "slices": identities}


def write_framework_zip(framework, records, output):
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for record in records:
            data = regular_bytes(Path(framework) / record["path"])
            no_private_paths(data)
            require(len(data) == record["sizeBytes"] and sha256(data) == record["sha256"], "framework changed during packaging")
            info = zipfile.ZipInfo("OnDeviceAI.xcframework/" + record["path"], date_time=(1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            info.external_attr = (stat.S_IFREG | record["mode"]) << 16
            archive.writestr(info, data, compresslevel=9)


def pinned_open(stack, path, expected):
    path = Path(path)
    require(not path.is_symlink(), "archive must not be a symlink")
    handle = stack.enter_context(path.open("rb"))
    info = os.fstat(handle.fileno())
    require(stat.S_ISREG(info.st_mode) and info.st_size == expected[0], "archive size mismatch")
    digest = hashlib.sha256()
    for chunk in iter(lambda: handle.read(1024 * 1024), b""):
        digest.update(chunk)
    require(digest.hexdigest() == expected[1], "archive checksum mismatch")
    handle.seek(0)
    return handle


def selected_member(archive, name, maximum):
    matches = [x for x in archive.infolist() if x.filename == name]
    require(len(matches) == 1 and not matches[0].is_dir() and matches[0].file_size <= maximum,
            "missing, duplicate or oversized selected SDK member")
    data = archive.read(matches[0])
    require(len(data) == matches[0].file_size, "truncated selected SDK member")
    return data


def notice_collector():
    spec = importlib.util.spec_from_file_location("distribution_native_notices", REPO / "validation/notices/native.py")
    collector = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(collector)
    return collector


def runtime_notice_collector():
    spec = importlib.util.spec_from_file_location("distribution_runtime_notices", REPO / "validation/notices/runtime.py")
    collector = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(collector)
    return collector


def runtime_resource_plan(repo=None):
    """Reconstruct original runtime attribution from pinned repository inputs."""
    try:
        return runtime_notice_collector().resource_plan(repo=Path(repo) if repo is not None else REPO)
    except ValueError:
        raise DistributionError("Kotlin runtime notice source validation failed") from None


def runtime_evidence(directory):
    """Require the exact current collector bundle before adding it to a package."""
    try:
        return runtime_notice_collector().verify_bundle(directory, repo=REPO)
    except ValueError:
        raise DistributionError("Kotlin runtime notice evidence validation failed") from None


def native_evidence(directory, lite_handle, onnx_handle):
    """Reconstruct the trusted collector plan and compare every supplied object."""
    collector = notice_collector()
    inventory_data = regular_bytes(REPO / "validation/dependencies/native-components.json", 2 * 1024 * 1024)
    inventory = json_object(inventory_data)
    records, objects = collector.notice_plan(lite_handle, onnx_handle, inventory)
    manifest_data = regular_bytes(Path(directory) / "manifest.json", 2 * 1024 * 1024)
    no_private_paths(manifest_data)
    manifest = json_object(manifest_data)
    require(set(manifest) == {"schemaVersion", "scope", "inventorySha256", "sourceBaselineCommit", "sourceArchives",
                             "legalClearance", "sourceMappingComplete", "finalDistributionVerified", "recordCount",
                             "objectCount", "nestedNoticeCount", "records"} and
            manifest["scope"] == "exact upstream native notice evidence; no legal or distribution clearance",
            "unexpected native manifest fields")
    require(manifest.get("schemaVersion") == 1 and manifest.get("inventorySha256") == sha256(inventory_data) and
            manifest.get("sourceBaselineCommit") == inventory["sourceBaselineCommit"] and
            manifest.get("records") == records and manifest.get("recordCount") == len(records) and
            manifest.get("objectCount") == len(objects) and
            manifest.get("nestedNoticeCount") == sum(r["kind"] == "embedded_notice" for r in records),
            "native notice evidence does not match pinned SDK archives")
    require(manifest.get("sourceArchives") == [
        {"name": "CLiteRTLM.xcframework.zip", "sizeBytes": LITERT_PIN[0], "sha256": LITERT_PIN[1]},
        {"name": "Microsoft.ML.OnnxRuntime.1.24.3.nupkg", "sizeBytes": ONNX_PIN[0], "sha256": ONNX_PIN[1]}],
        "native notice archive bindings differ")
    require(all(manifest.get(key) is False for key in ["legalClearance", "sourceMappingComplete", "finalDistributionVerified"]),
            "native evidence unexpectedly claims clearance")
    expected_index = collector.markdown(records).encode("utf-8")
    require(regular_bytes(Path(directory) / "index.md", 2 * 1024 * 1024) == expected_index, "native notice index mismatch")
    expected = {"manifest.json": manifest_data, "index.md": expected_index, **objects}
    root = Path(directory)
    require(not root.is_symlink() and root.is_dir(), "native evidence must be a real directory")
    seen = set()
    for path in root.rglob("*"):
        require(not path.is_symlink(), "native evidence link")
        if path.is_dir():
            continue
        relative = safe_path(path.relative_to(root).as_posix())
        require(relative in expected and regular_bytes(path, 2 * 1024 * 1024) == expected[relative],
                "unexpected or altered native notice object")
        seen.add(relative)
    require(seen == set(expected), "missing native notice evidence")
    return expected


def release_base(value):
    parsed = urlsplit(value)
    require(parsed.scheme == "https" and parsed.hostname and parsed.username is None and parsed.password is None and
            parsed.query == parsed.fragment == "" and parsed.netloc == parsed.hostname and
            all(p not in (".", "..") for p in parsed.path.split("/")) and
            re.fullmatch(r"https://[A-Za-z0-9./_-]+", value), "release base URL must be plain HTTPS without credentials or query")
    return value.rstrip("/")


def manifest(kind, artifacts, base=None):
    products = ["OnDeviceAIApple"] + (["OnDeviceAILiteRT", "OnDeviceAIOnnx"] if kind == "standalone" else [])
    lines = ["// swift-tools-version: 6.0", "import PackageDescription", "",
             "// Offline candidate. Remote distribution requires separate approval." if base is None else
             "// DRAFT remote manifest: these artifacts have not been uploaded.",
             'let package = Package(name: "OnDeviceAIApple", platforms: [.iOS(.v17)], products: [']
    lines += ['    .library(name: "' + name + '", targets: ["' + name + '"]),' for name in products + ["OnDeviceAINotices"]]
    lines += ["], targets: ["]
    for artifact in artifacts:
        name, path = artifact["module"], artifact["path"]
        args = 'path: "' + path + '"' if base is None else 'url: "' + base + '/' + Path(path).name + '", checksum: "' + artifact["sha256"] + '"'
        lines.append('    .binaryTarget(name: "' + name + '", ' + args + '),')
    lines += ['    .target(name: "OnDeviceAINotices", resources: [.copy("Resources/NoticeEvidence")]),',
              '    .target(name: "OnDeviceAIConstraints", dependencies: ["OnDeviceAI", "OnDeviceAINotices"]),',
              '    .target(name: "OnDeviceAIApple", dependencies: ["OnDeviceAI", "OnDeviceAIConstraints", "OnDeviceAINotices"]),']
    if kind == "standalone":
        lines += ['    .target(name: "OnDeviceAILiteRT", dependencies: ["OnDeviceAI", "CLiteRTLM", "OnDeviceAIConstraints", "OnDeviceAINotices"]),',
                  '    .target(name: "COnnxBridge", dependencies: ["onnxruntime"], publicHeadersPath: "include", linkerSettings: [.linkedLibrary("c++"), .linkedFramework("Foundation"), .linkedFramework("CoreML"), .linkedFramework("Accelerate")]),',
                  '    .target(name: "OnDeviceAIOnnx", dependencies: ["OnDeviceAI", "COnnxBridge", "OnDeviceAINotices"], resources: [.copy("Resources")]),']
    lines += ["], swiftLanguageModes: [.v5])", ""]
    return "\n".join(lines).encode()


def put(root, relative, data):
    destination = root / safe_path(relative)
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(data)


def source_plan(kind):
    targets = ["OnDeviceAIApple", "OnDeviceAIConstraints"]
    if kind == "standalone":
        targets += ["OnDeviceAILiteRT", "COnnxBridge", "OnDeviceAIOnnx"]
    files, bindings = {}, []
    for target in targets:
        directory = REPO / "apple/Sources" / target
        require(not directory.is_symlink() and directory.is_dir(), "missing companion source target")
        for path in sorted(directory.rglob("*")):
            require(not path.is_symlink(), "companion source link")
            if path.is_dir():
                continue
            relative = path.relative_to(REPO).as_posix()
            if "/Resources/" in relative:
                # The ONNX source checkout may have normalized CRLF notices.
                # Always replace resources with exact verified NuGet bytes below.
                require(target == "OnDeviceAIOnnx" and path.name in ["LICENSE", "ThirdPartyNotices.txt"], "unexpected source resource")
                continue
            require(path.suffix in [".swift", ".c", ".h"], "unexpected companion source file")
            data = regular_bytes(path, 2 * 1024 * 1024)
            no_private_paths(data)
            output = "Sources/" + path.relative_to(REPO / "apple/Sources").as_posix()
            files[output] = data
            bindings.append({"source": relative, "output": output, "sizeBytes": len(data), "sha256": sha256(data)})
    return files, bindings


def package(args):
    require(args.kind in ["standalone", "kmp-companion"] and args.version in APPROVED_VERSIONS,
            "unsupported distribution kind or version")
    if args.kind == "kmp-companion":
        require(args.backends == "apple", "KMP companion supports only the Apple backend")
    output = Path(args.output)
    require(not output.exists() and not output.is_symlink(), "output directory must be new")
    require(not any(parent.is_symlink() for parent in output.absolute().parents),
            "output ancestors must not be symlinks")
    require(output.parent.is_dir(), "output parent must already exist")
    output = output.parent.resolve() / output.name
    framework = Path(args.framework)
    records, tree_digest = framework_tree(framework)
    identity = framework_identity(framework, records)
    provenance, provenance_binding = validate_provenance(args.provenance, tree_digest, args.kind, args.version)
    base = release_base(args.release_base_url) if getattr(args, "release_base_url", None) else None
    files, bindings = source_plan(args.kind)
    license_data = regular_bytes(REPO / "LICENSE", 128 * 1024)
    no_private_paths(license_data)
    files["LICENSE"] = license_data
    notices_root = "Sources/OnDeviceAINotices/Resources/NoticeEvidence/"
    files[notices_root + "FirstPartyLICENSE"] = license_data
    kotlin_resources = runtime_evidence(args.kotlin_notices)
    require(isinstance(kotlin_resources, dict) and {"manifest.json", "index.md"} <= kotlin_resources.keys(),
            "missing Kotlin runtime notice resources")
    require(0 < len(kotlin_resources) <= 256 and all(isinstance(data, bytes) and len(data) <= 2 * 1024 * 1024
                                                  for data in kotlin_resources.values()),
            "invalid Kotlin runtime notice resources")
    require(sum(len(data) for data in kotlin_resources.values()) <= 16 * 1024 * 1024,
            "Kotlin runtime notice resources exceed bounds")
    for relative, data in kotlin_resources.items():
        files[notices_root + "Kotlin/" + safe_path(relative)] = data
    files["Sources/OnDeviceAINotices/OnDeviceAINotices.swift"] = (
        'import Foundation\n\n/// Candidate notice evidence; component mapping and distribution review remain open.\n'
        'public enum OnDeviceAINotices {\n'
        '    public static var directoryURL: URL {\n'
        '        Bundle.module.url(forResource: "NoticeEvidence", withExtension: nil)!\n'
        '    }\n}\n').encode()
    with ExitStack() as stack:
        lite_handle = onnx_handle = None
        if args.kind == "standalone":
            lite_handle = pinned_open(stack, args.litert_archive, LITERT_PIN)
            onnx_handle = pinned_open(stack, args.onnx_archive, ONNX_PIN)
            evidence = native_evidence(args.native_notices, lite_handle, onnx_handle)
            for relative, data in evidence.items():
                files[notices_root + "Native/" + relative] = data
            source_information = regular_bytes(REPO / "validation/notices/native-source-information.md", 128 * 1024)
            no_private_paths(source_information)
            files[notices_root + "Native/source-information.md"] = source_information
            onnx_handle.seek(0)
            with zipfile.ZipFile(onnx_handle) as sdk:
                inner = selected_member(sdk, ONNX_MEMBER, ONNX_INNER[0])
                require((len(inner), sha256(inner)) == ONNX_INNER, "ONNX inner archive checksum mismatch")
                files["Artifacts/onnxruntime.xcframework.zip"] = inner
                for name in ["LICENSE", "ThirdPartyNotices.txt"]:
                    files["Sources/OnDeviceAIOnnx/Resources/" + name] = selected_member(sdk, name, 512 * 1024)
        # Build in a private sibling; failures never leave a partial candidate.
        with tempfile.TemporaryDirectory(prefix=".apple-package-", dir=output.parent) as temporary:
            staged = Path(temporary) / "candidate"
            staged.mkdir()
            for relative, data in files.items():
                put(staged, relative, data)
            (staged / "Artifacts").mkdir(exist_ok=True)
            write_framework_zip(framework, records, staged / "Artifacts/OnDeviceAI.xcframework.zip")
            require(framework_tree(framework)[1] == tree_digest, "framework changed during packaging")
            require(runtime_evidence(args.kotlin_notices) == kotlin_resources, "runtime notice evidence changed during packaging")
            if lite_handle:
                lite_handle.seek(0)
                with (staged / "Artifacts/CLiteRTLM.xcframework.zip").open("wb") as destination:
                    shutil.copyfileobj(lite_handle, destination, 1024 * 1024)
                require(file_hash(staged / "Artifacts/CLiteRTLM.xcframework.zip") == LITERT_PIN,
                        "LiteRT archive changed during packaging")
            modules = ["OnDeviceAI"] + (["onnxruntime", "CLiteRTLM"] if args.kind == "standalone" else [])
            artifacts = []
            for module in modules:
                relative = "Artifacts/" + module + ".xcframework.zip"
                size, digest = file_hash(staged / relative)
                artifacts.append({"module": module, "path": relative, "sizeBytes": size, "sha256": digest})
            put(staged, "Package.swift", manifest(args.kind, artifacts))
            if base:
                put(staged, "Package.remote.swift", manifest(args.kind, artifacts, base))
            outputs = []
            for path in sorted(staged.rglob("*")):
                if path.is_file():
                    size, digest = file_hash(path)
                    outputs.append({"path": path.relative_to(staged).as_posix(), "sizeBytes": size, "sha256": digest})
            resources = [item for item in outputs if "/Resources/" in item["path"]]
            report = {"schemaVersion": 1, "kind": args.kind, "group": GROUP, "version": args.version,
                      "displayName": "sirKings", "provenance": provenance, "provenanceInput": provenance_binding,
                      "frameworkTreeSha256": tree_digest, "frameworkIdentity": identity,
                      "supportedPlatforms": PLATFORMS, "minimumIOS": "17.0", "artifacts": artifacts,
                      "sourceBindings": bindings, "resources": resources, "files": outputs,
                      "runtimeNoticeManifestSha256": sha256(kotlin_resources["manifest.json"]),
                      **({"nativeSourceInformationSha256": sha256(source_information)} if args.kind == "standalone" else {}),
                      "fileManifestScope": "all candidate files except this self-describing distribution.json",
                      "controls": {"publicationAuthorized": False, "legalClearance": False, "sourceMappingComplete": False,
                                   "securityComplete": False, "finalSignedAppVerified": False,
                                   "intrinsicReleaseAttested": False, "producerTreeBindingVerified": True},
                      "privacyScope": "first-party inputs checked for recognized absolute home/workspace paths; upstream notices retained unchanged",
                      "limitations": ["Producer metadata binds the supplied tree; it is not an independent build attestation.",
                                      "No build, signing, upload, device execution or model inference is performed.",
                                      "Final app embedding and readable notice delivery need separate consumer verification.",
                                      "Runtime attribution follows the recorded iOS dependencies and source ancestry; it is not per-symbol dead-code attribution."]}
            put(staged, "distribution.json", json.dumps(report, indent=2, sort_keys=True).encode() + b"\n")
            require(not output.exists() and not output.is_symlink(), "output appeared during packaging")
            staged.rename(output)
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="kind", required=True)
    for kind in ["standalone", "kmp-companion"]:
        command = commands.add_parser(kind)
        for name in ["framework", "provenance", "output", "kotlin-notices"]:
            command.add_argument("--" + name, type=Path, required=True)
        command.add_argument("--version", required=True)
        command.add_argument("--release-base-url")
        if kind == "standalone":
            for name in ["onnx-archive", "litert-archive", "native-notices"]:
                command.add_argument("--" + name, type=Path, required=True)
        else:
            command.add_argument("--backends", choices=["apple"], required=True)
    args = parser.parse_args()
    try:
        report = package(args)
    except DistributionError as error:
        parser.exit(1, "Distribution candidate rejected: " + str(error) + "\n")
    except OSError:
        parser.exit(1, "Distribution candidate rejected: input/output access failed\n")
    except (ValueError, zipfile.BadZipFile, struct.error):
        parser.exit(1, "Distribution candidate rejected: input validation failed\n")
    print("Prepared offline " + report["kind"] + " candidate; publication and clearance remain unapproved.")


if __name__ == "__main__":
    main()
