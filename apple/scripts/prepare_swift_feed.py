#!/usr/bin/env python3
"""Prepare an unapplied SwiftPM source overlay; perform no remote action."""

import argparse
import hashlib
import importlib.util
import json
from pathlib import Path, PurePosixPath
import re
import stat
import sys
import tempfile
import zipfile

import package_distribution as packager


REPO = Path(__file__).resolve().parents[2]
TRUSTED_RELEASE_PREFIX = "https://github.com/sirKings/ondevice-ai/releases/download/"
TARGETS = {"OnDeviceAIApple", "OnDeviceAIConstraints", "OnDeviceAILiteRT", "COnnxBridge", "OnDeviceAIOnnx"}
NOTICE_ROOT = "Sources/OnDeviceAINotices/Resources/NoticeEvidence/"
NOTICE_ACCESSOR = (
    'import Foundation\n\n/// Candidate notice evidence; component mapping and distribution review remain open.\n'
    'public enum OnDeviceAINotices {\n'
    '    public static var directoryURL: URL {\n'
    '        Bundle.module.url(forResource: "NoticeEvidence", withExtension: nil)!\n'
    '    }\n}\n'
).encode()
APPROVALS = ("sourceOverlayApplication", "remotePublication", "tagCreation", "releaseUpload",
             "publicVisibility", "legalClearance", "securityComplete", "finalSignedAppVerified")
ACTIONS = ("overlayApplied", "repositoryCreated", "branchCreated", "commitCreated", "pushPerformed",
           "tagCreated", "assetsUploaded", "downloadsPerformed", "assetUrlsChecked", "signingPerformed",
           "inferencePerformed", "physicalDeviceUsed")
DRAFT_CONTROLS = {"publicationAuthorized", "legalClearance", "securityComplete", "sourceMappingComplete",
                  "finalSignedAppVerified", "intrinsicReleaseAttested"}


def load_preflight():
    spec = importlib.util.spec_from_file_location("swift_feed_preflight", REPO / "validation/consumers/apple-swift/prepare.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


preflight = load_preflight()


class FeedError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise FeedError(message)


def identity(data):
    return {"sizeBytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


def regular_bytes(path, limit=2 * 1024 * 1024):
    require(not path.is_symlink() and path.is_file() and path.stat().st_size <= limit, "invalid_source_file")
    data = path.read_bytes()
    require(len(data) <= limit, "source_file_bound_exceeded")
    return data


def safe_relative(value):
    require(isinstance(value, str), "invalid_relative_path")
    path = PurePosixPath(value)
    require(not path.is_absolute() and path.parts and ".." not in path.parts and "\\" not in value and
            str(path) == value and not any(part in {".git", ".swiftpm", ".build"} for part in path.parts),
            "unsafe_relative_path")
    return path


def no_path_links(path):
    require(not path.is_symlink() and not any(parent.is_symlink() for parent in path.absolute().parents),
            "symlink_path_rejected")


def validate_candidate_tree(candidate, metadata=None):
    directories = set()
    for path in candidate.rglob("*"):
        relative = str(safe_relative(path.relative_to(candidate).as_posix()))
        mode = path.lstat().st_mode
        require(stat.S_ISREG(mode) or stat.S_ISDIR(mode), "candidate_contains_link_or_special_file")
        if stat.S_ISDIR(mode):
            directories.add(relative)
    if metadata is not None:
        expected = {str(parent) for record in metadata["files"]
                    for parent in safe_relative(record["path"]).parents if str(parent) != "."}
        require(directories == expected, "candidate_directory_not_manifest_bound")


def repository_sources(repo):
    expected = {}
    for target in sorted(TARGETS):
        directory = repo / "apple/Sources" / target
        no_path_links(directory)
        require(directory.is_dir(), "missing_repository_source_target")
        for path in sorted(directory.rglob("*")):
            require(not path.is_symlink(), "repository_source_symlink")
            if path.is_dir():
                continue
            relative = path.relative_to(repo).as_posix()
            if "/Resources/" in relative:
                require(target == "OnDeviceAIOnnx" and path.name in {"LICENSE", "ThirdPartyNotices.txt"},
                        "unexpected_repository_resource")
                continue
            require(path.suffix in {".swift", ".c", ".h"}, "unexpected_repository_source")
            data = regular_bytes(path)
            expected["Sources/" + path.relative_to(repo / "apple/Sources").as_posix()] = {
                "source": relative, "output": "Sources/" + path.relative_to(repo / "apple/Sources").as_posix(),
                **identity(data),
            }
    return expected


def notice_archive(path):
    """Classify bounded upstream notice archives without rewriting their bytes."""
    with zipfile.ZipFile(path) as archive:
        members = archive.infolist()
        require(0 < len(members) <= 512, "invalid_notice_archive_inventory")
        require(sum(item.file_size for item in members) <= 8 * 1024 * 1024, "notice_archive_bound_exceeded")
        count = 0
        for item in members:
            entry = safe_relative(item.filename.rstrip("/"))
            require(not stat.S_ISLNK(item.external_attr >> 16), "notice_archive_symlink")
            if item.is_dir():
                continue
            require(entry.suffix.lower() in {".html", ".txt", ".md"} and item.file_size <= 2 * 1024 * 1024,
                    "notice_archive_contains_nontext_payload")
            data = archive.read(item)
            require(b"\0" not in data, "notice_archive_contains_nontext_payload")
            data.decode("utf-8")
            count += 1
    distinct = len({item.filename for item in members})
    return {"path": path.name, "entryCount": count, "distinctNameCount": distinct,
            "duplicateNameOccurrenceCount": len(members) - distinct,
            "scope": "upstream notice text archive; every occurrence inspected and bytes retained unchanged"}


def classify_candidate_files(candidate, metadata, expected, runtime_resources, source_information):
    bindings = metadata.get("sourceBindings")
    require(isinstance(bindings, list) and len(bindings) == len(expected), "source_binding_inventory_mismatch")
    supplied = {}
    for binding in bindings:
        require(isinstance(binding, dict) and set(binding) == {"source", "output", "sizeBytes", "sha256"},
                "invalid_source_binding")
        output = str(safe_relative(binding["output"]))
        require(output not in supplied and binding == expected.get(output), "repository_source_binding_mismatch")
        require(identity(regular_bytes(candidate / output)) == {"sizeBytes": binding["sizeBytes"], "sha256": binding["sha256"]},
                "candidate_source_binding_mismatch")
        supplied[output] = binding
    copied, archives = {}, []
    artifact_paths = {artifact["path"] for artifact in metadata["artifacts"]}
    for record in metadata["files"]:
        relative = str(safe_relative(record["path"]))
        if relative in artifact_paths or relative in {"Package.swift", "Package.remote.swift"}:
            continue
        data = regular_bytes(candidate / relative, 8 * 1024 * 1024)
        if relative in expected:
            kind = "repository_source"
        elif relative == "LICENSE":
            kind = "project_license"
        elif relative == "Sources/OnDeviceAINotices/OnDeviceAINotices.swift":
            require(data == NOTICE_ACCESSOR, "generated_notice_accessor_mismatch")
            kind = "generated_notice_accessor"
        elif relative in runtime_resources:
            require(data == runtime_resources[relative], "runtime_notice_resource_mismatch")
            kind = "runtime_notice_resource"
        elif relative == NOTICE_ROOT + "Native/source-information.md":
            require(data == source_information, "native_source_information_mismatch")
            kind = "native_source_information"
        elif relative in {"Sources/OnDeviceAIOnnx/Resources/LICENSE", "Sources/OnDeviceAIOnnx/Resources/ThirdPartyNotices.txt",
                          NOTICE_ROOT + "FirstPartyLICENSE", NOTICE_ROOT + "Native/index.md", NOTICE_ROOT + "Native/manifest.json"}:
            kind = "notice_resource"
        elif relative.startswith(NOTICE_ROOT + "Native/objects/"):
            name = PurePosixPath(relative).name
            require(re.fullmatch(r"[0-9a-f]{64}\.[A-Za-z0-9]+", name) and name.split(".", 1)[0] == record["sha256"],
                    "invalid_notice_object_identity")
            if name.endswith(".zip"):
                archives.append(notice_archive(candidate / relative))
            else:
                require(PurePosixPath(name).suffix.lower() in {".txt", ".html", ".md", ".json"}, "unexpected_notice_object_type")
                require(b"\0" not in data, "notice_object_contains_nontext_payload")
                data.decode("utf-8")
            kind = "notice_resource"
        else:
            raise FeedError("unexpected_candidate_payload")
        copied[relative] = (data, kind)
    require(set(expected) <= set(copied), "missing_candidate_source")
    require(set(runtime_resources) <= set(copied), "missing_runtime_notice_resources")
    require({"Sources/OnDeviceAINotices/OnDeviceAINotices.swift", NOTICE_ROOT + "FirstPartyLICENSE",
             NOTICE_ROOT + "Native/manifest.json", NOTICE_ROOT + "Native/index.md",
             NOTICE_ROOT + "Native/source-information.md",
             "Sources/OnDeviceAIOnnx/Resources/LICENSE", "Sources/OnDeviceAIOnnx/Resources/ThirdPartyNotices.txt"} <= set(copied),
            "missing_notice_resources")
    return copied, archives


def vendor_release_base(value, core_base):
    if value is None:
        return None
    base = packager.release_base(value)
    for selected in (core_base, base):
        require(selected.startswith(TRUSTED_RELEASE_PREFIX) and
                selected.removeprefix(TRUSTED_RELEASE_PREFIX) in packager.APPROVED_VERSIONS,
                "vendor_reuse_requires_same_trusted_repository_release")
    return base


def asset_base(artifact, base, vendor_base):
    return vendor_base if vendor_base is not None and artifact["module"] in preflight.NATIVE_PINS else base


def remote_manifest(artifacts, base, layout, vendor_base=None):
    text = packager.manifest("standalone", artifacts, base).decode("utf-8")
    if vendor_base is not None:
        for artifact in artifacts:
            selected = asset_base(artifact, base, vendor_base)
            if selected == base:
                continue
            name = PurePosixPath(artifact["path"]).name
            original = 'url: "' + base + '/' + name + '"'
            replacement = 'url: "' + selected + '/' + name + '"'
            require(text.count(original) == 1, "vendor_asset_url_generation_failed")
            text = text.replace(original, replacement, 1)
    if layout == "monorepo":
        lines = []
        for line in text.splitlines():
            match = re.search(r'\.target\(name: "([A-Za-z0-9]+)"', line)
            if match:
                path = 'path: "apple/Sources/' + match[1] + '"'
                if "dependencies:" in line:
                    line, count = re.subn(r'(dependencies: \[[^\]]*\])', r'\1, ' + path, line, count=1)
                    require(count == 1, "target_path_generation_failed")
                else:
                    line = line.replace(match[0], match[0] + ", " + path, 1)
            lines.append(line)
        text = "\n".join(lines) + "\n"
    return text.encode()


def prepare(candidate, release_base_url, layout, output, repo=REPO, vendor_release_base_url=None):
    require(layout in {"monorepo", "standalone"}, "unsupported_feed_layout")
    base = packager.release_base(release_base_url)
    vendor_base = vendor_release_base(vendor_release_base_url, base)
    repo = Path(repo).resolve(strict=True)
    candidate, output = Path(candidate), Path(output)
    require(".." not in output.parts, "output_path_traversal_rejected")
    no_path_links(candidate)
    no_path_links(output)
    candidate = candidate.resolve(strict=True)
    output = output.resolve()
    require(output.is_relative_to(repo / "build") and output != repo / "build", "output_must_be_under_ignored_build_directory")
    require(not output.exists() and not output.is_symlink(), "output_must_be_new")
    require(candidate != output and candidate not in output.parents and output not in candidate.parents,
            "output_must_be_separate_from_candidate")
    validate_candidate_tree(candidate)
    candidate, input_report = preflight.inspect_package(candidate)
    metadata = json.loads((candidate / "distribution.json").read_text())
    if vendor_base is not None:
        require(base == TRUSTED_RELEASE_PREFIX + metadata["version"], "core_release_url_version_mismatch")
    validate_candidate_tree(candidate, metadata)
    controls = metadata.get("controls")
    require(isinstance(controls, dict) and set(controls) == DRAFT_CONTROLS | {"producerTreeBindingVerified"} and
            controls.get("producerTreeBindingVerified") is True,
            "candidate_producer_binding_missing")
    for key in DRAFT_CONTROLS:
        require(controls.get(key) is False, "candidate_approval_is_not_feed_authorization")
    expected = repository_sources(repo)
    runtime_plan = packager.runtime_resource_plan(repo)
    runtime_resources = {NOTICE_ROOT + "Kotlin/" + str(safe_relative(name)): data for name, data in runtime_plan.items()}
    source_information = regular_bytes(repo / "validation/notices/native-source-information.md", 128 * 1024)
    require(metadata.get("runtimeNoticeManifestSha256") == identity(runtime_plan["manifest.json"])["sha256"],
            "runtime_notice_manifest_binding_mismatch")
    require(metadata.get("nativeSourceInformationSha256") == identity(source_information)["sha256"],
            "native_source_information_binding_mismatch")
    copied, archives = classify_candidate_files(candidate, metadata, expected, runtime_resources, source_information)
    require("LICENSE" in copied and copied["LICENSE"][0] == regular_bytes(repo / "LICENSE", 128 * 1024) and
            copied[NOTICE_ROOT + "FirstPartyLICENSE"][0] == copied["LICENSE"][0], "repository_license_mismatch")
    files = {"Package.swift": (remote_manifest(metadata["artifacts"], base, layout, vendor_base), "remote_manifest")}
    source_bindings = []
    for relative, value in copied.items():
        destination = "apple/" + relative if layout == "monorepo" and relative.startswith("Sources/") else relative
        files[destination] = value
        if relative in expected:
            source_bindings.append({**expected[relative], "overlay": destination, "repositoryBytesEqual": True})
    plan = {"schemaVersion": 1, "classification": "local_swiftpm_feed_overlay", "status": "prepared_not_applied",
            "layout": layout, "version": metadata["version"], "releaseBaseUrl": base,
            "urlAvailability": "not_verified", "candidateControls": controls,
            "approvals": {key: False for key in APPROVALS}, "actions": {key: False for key in ACTIONS},
            "candidateDistributionSha256": input_report["distributionMetadataSha256"],
            "candidateManifestSha256": input_report["packageManifestSha256"],
            "runtimeNoticeManifestSha256": metadata["runtimeNoticeManifestSha256"],
            "nativeSourceInformationSha256": metadata["nativeSourceInformationSha256"],
            "assets": [{**artifact, "fileName": PurePosixPath(artifact["path"]).name,
                        "url": asset_base(artifact, base, vendor_base) + "/" + PurePosixPath(artifact["path"]).name,
                        "uploaded": False, "availabilityVerified": False} for artifact in metadata["artifacts"]],
            "sourceBindings": sorted(source_bindings, key=lambda record: record["overlay"]),
            "noticeArchives": archives,
            "files": [{"path": relative, "kind": kind, **identity(data)} for relative, (data, kind) in sorted(files.items())],
            "limitations": ["Unapplied local overlay; no repository, branch, commit, tag, upload or URL check is performed.",
                            "SDK XCFramework ZIPs are referenced remotely and are not copied into this overlay.",
                            "Hash-bound upstream notice text ZIP resources are retained unchanged.",
                            "Candidate draft controls do not establish publication, namespace, legal, security or signed-app approval."]}
    if vendor_base is not None:
        plan["vendorReleaseBaseUrl"] = vendor_base
        for artifact in plan["assets"]:
            reused = artifact["module"] in preflight.NATIVE_PINS
            artifact["deliveryMode"] = "reuse-existing-release-reference" if reused else "new-release-upload"
            artifact["uploadRequired"] = not reused
        plan["assetUploadsRequired"] = sum(artifact["uploadRequired"] for artifact in plan["assets"])
        plan["limitations"].append("Vendor reuse binds unchanged pinned bytes to the selected existing release URLs; their availability is not checked by preparation.")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".swift-feed-", dir=output.parent) as temporary:
        staged = Path(temporary) / "overlay"
        staged.mkdir()
        for relative, (data, _) in files.items():
            path = staged / safe_relative(relative)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        (staged / "delivery-plan.json").write_text(json.dumps(plan, indent=2, sort_keys=True) + "\n")
        require(repository_sources(repo) == expected, "repository_sources_changed_during_preparation")
        require(packager.runtime_resource_plan(repo) == runtime_plan, "runtime_notice_sources_changed_during_preparation")
        require(regular_bytes(repo / "validation/notices/native-source-information.md", 128 * 1024) == source_information,
                "native_source_information_changed_during_preparation")
        require(preflight.inspect_package(candidate)[1] == input_report, "candidate_changed_during_preparation")
        validate_candidate_tree(candidate, metadata)
        require(not output.exists() and not output.is_symlink(), "output_must_be_new")
        staged.rename(output)
    return plan


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--candidate", type=Path, required=True)
    parser.add_argument("--release-base-url", required=True)
    parser.add_argument("--vendor-release-base-url", help="reuse pinned vendor assets from an approved release of the same trusted repository")
    parser.add_argument("--layout", choices=["monorepo", "standalone"], required=True)
    parser.add_argument("--output", type=Path, required=True, help="new directory below this checkout's ignored build/")
    args = parser.parse_args(argv)
    try:
        plan = prepare(args.candidate, args.release_base_url, args.layout, args.output,
                       vendor_release_base_url=args.vendor_release_base_url)
    except (OSError, ValueError, KeyError, TypeError, UnicodeError, zipfile.BadZipFile):
        print(json.dumps({"status": "failed", "classification": "swift_feed_preparation_failed"}))
        return 1
    print(json.dumps({"status": plan["status"], "layout": plan["layout"],
                      "fileCount": len(plan["files"]), "assetCount": len(plan["assets"])}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
