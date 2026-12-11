#!/usr/bin/env python3
"""Build one fixed release framework and bind its inputs and output tree.

Build logs stay in the explicit new output directory. The small provenance file
contains public toolchain metadata and hashes, never local installation paths.
This is candidate evidence, not signing, namespace verification or publication.
"""

import argparse
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tomllib


REPO = Path(__file__).resolve().parents[2]
GROUP = "io.github.sirkings.ondeviceai"
VERSION = "0.1.0-alpha1"
APPROVED_VERSIONS = ("0.1.0-alpha1", "0.1.0-alpha2")
MODULES = {"core", "routing", "runtime", "apple-bindings", "adapter-apple", "local-resources",
           "adapter-litert", "retrieval", "embedding-tokenizer", "adapter-onnx", "sessions", "structured-output"}


class ProducerError(ValueError):
    pass


def canonical(value):
    return json.dumps(value, ensure_ascii=True, sort_keys=True, separators=(",", ":")).encode()


def plan(mode, repo=REPO, version=VERSION):
    if mode not in {"standalone", "kmp"}:
        raise ProducerError("Unsupported producer mode")
    if version not in APPROVED_VERSIONS:
        raise ProducerError("Unsupported release version")
    project = repo if mode == "standalone" else repo / "validation/consumers/apple-kmp"
    task = ":apple-bindings:assembleOnDeviceAIReleaseXCFramework" if mode == "standalone" else "assembleOnDeviceAIReleaseXCFramework"
    arguments = [str(repo / "gradlew"), "--offline", "--console=plain"]
    if mode == "standalone":
        arguments += ["-Prelease.group=" + GROUP, "-Prelease.version=" + version]
    else:
        arguments += ["-p", str(project), "-PconsumerSdkGroup=" + GROUP, "-PconsumerSdkVersion=" + version,
                      "-PconsumerStagingDirectory=" + str(repo / "build/maven-staging-alpha")]
    arguments.append(task)
    framework = (repo / "apple-bindings" if mode == "standalone" else project) / "build/XCFrameworks/release/OnDeviceAI.xcframework"
    return {"project": project, "task": task, "command": arguments, "framework": framework,
            "role": "standalone" if mode == "standalone" else "app-owned",
            "group": GROUP if mode == "standalone" else "dev.ondevice.ai.validation", "version": version}


def source_inputs(repo=REPO, mode="standalone"):
    # Physical source roots deliberately include files ignored by Git. This is
    # an input fingerprint for these reviewed builds, not a hermetic-build claim.
    paths = set()

    def add_tree(directory):
        if directory.is_symlink():
            raise ProducerError("Producer input directories cannot be symlinks")
        if not directory.exists():
            return
        for path in directory.rglob("*"):
            if path.is_symlink():
                raise ProducerError("Producer inputs cannot contain symlinks")
            if path.is_file():
                paths.add(path)

    for name in ["build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew", "LICENSE",
                 "apple/scripts/build_distribution_framework.py", "apple/scripts/package_distribution.py"]:
        path = repo / name
        if path.exists() or path.is_symlink():
            paths.add(path)
    add_tree(repo / "gradle")
    projects = [repo / module for module in MODULES]
    if mode == "kmp":
        projects.append(repo / "validation/consumers/apple-kmp")
        stage = repo / "build/maven-staging-alpha/io/github/sirkings/ondeviceai"
        if not stage.is_dir():
            raise ProducerError("Selected staged SDK artifacts are missing")
        add_tree(stage)
    for project in projects:
        for name in ["build.gradle.kts", "settings.gradle.kts", "gradle.properties"]:
            path = project / name
            if path.exists() or path.is_symlink():
                paths.add(path)
        source = project / "src"
        if source.is_symlink():
            raise ProducerError("Producer input roots cannot be symlinks")
        if source.is_dir():
            for source_set in source.iterdir():
                if source_set.name in {"commonMain", "nativeMain", "appleMain", "iosMain", "iosArm64Main", "iosSimulatorArm64Main"}:
                    add_tree(source_set)
    records, total = [], 0
    for path in sorted(paths):
        limit = 128 * 1024 * 1024 if path.is_relative_to(repo / "build") else 8 * 1024 * 1024
        if path.is_symlink() or not path.is_file() or path.stat().st_size > limit:
            raise ProducerError("Invalid producer input")
        data = path.read_bytes()
        total += len(data)
        if len(data) > limit or total > 512 * 1024 * 1024:
            raise ProducerError("Producer inputs exceed their bound")
        records.append({"path": path.relative_to(repo).as_posix(), "sizeBytes": len(data),
                        "sha256": hashlib.sha256(data).hexdigest()})
    if not records:
        raise ProducerError("Producer source inputs are missing")
    return records


def build(mode, output, repo=REPO, version=VERSION):
    output = Path(output)
    if output.exists() or output.is_symlink() or any(p.is_symlink() for p in output.absolute().parents):
        raise ProducerError("Producer output directory must be new with regular parents")
    selected = plan(mode, repo, version)
    inputs = source_inputs(repo, mode)
    revision = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], stderr=subprocess.DEVNULL,
                                       timeout=30, text=True).strip()
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ProducerError("A source revision is required")
    version_info = subprocess.check_output(["xcodebuild", "-version"], stderr=subprocess.DEVNULL, timeout=30, text=True)
    xcode = re.search(r"^Build version ([A-Za-z0-9._-]+)$", version_info, re.MULTILINE)
    if xcode is None:
        raise ProducerError("An active Xcode build version is required")
    kotlin = tomllib.loads((repo / "gradle/libs.versions.toml").read_text())["versions"]["kotlin"]
    if not isinstance(kotlin, str) or not re.fullmatch(r"[A-Za-z0-9._+-]+", kotlin):
        raise ProducerError("An exact Kotlin version is required")
    env = os.environ.copy()
    env["JAVA_HOME"] = subprocess.check_output(["/usr/libexec/java_home", "-v", "17"], stderr=subprocess.DEVNULL,
                                              timeout=30, text=True).strip()
    output.mkdir(parents=True, mode=0o700)
    log_path = output / "build.log"
    with log_path.open("xb") as log:
        result = subprocess.run(selected["command"], cwd=repo, env=env, stdout=log,
                                stderr=subprocess.STDOUT, timeout=1200, check=False)
    if result.returncode != 0:
        raise ProducerError("Release framework build failed; inspect the private build log")
    if inputs != source_inputs(repo, mode):
        raise ProducerError("Producer inputs changed during the release build")
    spec = importlib.util.spec_from_file_location("distribution_packager", repo / "apple/scripts/package_distribution.py")
    packager = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(packager)
    _, tree_hash = packager.framework_tree(selected["framework"])
    log = log_path.read_bytes()
    provenance = {"schemaVersion": 1, "buildType": "RELEASE", "role": selected["role"],
                  "sourceRevision": revision, "sourceState": "worktree_candidate_over_revision",
                  "sourceInputsSha256": hashlib.sha256(canonical(inputs)).hexdigest(),
                  "frameworkTreeSha256": tree_hash, "producerTask": selected["task"],
                  "group": selected["group"], "version": selected["version"], "kotlinVersion": kotlin,
                  "xcodeBuild": xcode[1], "targetPlatforms": ["ios-arm64", "ios-arm64-simulator"],
                  "buildLogSha256": hashlib.sha256(log).hexdigest(), "buildLogSizeBytes": len(log)}
    if mode == "kmp":
        provenance["sdkCoordinates"] = {"group": GROUP, "version": selected["version"]}
    with (output / "source-inputs.json").open("x") as target:
        json.dump(inputs, target, indent=2)
        target.write("\n")
    with (output / "provenance.json").open("x") as target:
        json.dump(provenance, target, indent=2)
        target.write("\n")
    return provenance


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["standalone", "kmp"])
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version", choices=APPROVED_VERSIONS, default=VERSION)
    args = parser.parse_args(argv)
    try:
        provenance = build(args.mode, args.output, version=args.version)
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
        print("Release framework production failed; retained local evidence is incomplete", file=sys.stderr)
        return 1
    print(json.dumps({"role": provenance["role"], "buildType": "RELEASE",
                      "frameworkTreeSha256": provenance["frameworkTreeSha256"]}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
