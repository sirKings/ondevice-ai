#!/usr/bin/env python3
"""Package already-built, encapsulated LiteRT CPU slices; never build or fetch.

All producer inputs are explicit local paths. Public metadata uses repository
identities and relative source paths; full producer logs remain outside this
bundle. Original license/notice files are copied without text conversion.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil

from encapsulate import PUBLIC_HEADERS, digest


COMMIT = "95df4c2a932b4917ace66fcfef6c154e8d2a6699"
SOURCE_SHA = "51f33f79eb963d9ca41e2b98c3b1f9d4968c947107dfb9986539dd5b46f5cdd2"
BAZEL_SHA = "45cca81a839d7495258b19ee8371c7b891f350586ef37b9940f7b531eb654cc8"
PROFILE = ["--enable_bzlmod=false", "--config=ios", "--config=monolithic",
           "--dynamic_mode=off", "--jobs=2", "--local_cpu_resources=2",
           "--local_ram_resources=4096", "--//build_config:enable_fst_constraints=false",
           "--//build_config:enable_llguidance=true",
           "--//build_config:enable_constrained_decoding=true",
           "//ondeviceai_static:CLiteRTLMCPU"]


def require(value, message):
    if not value:
        raise ValueError(message)


def load(path):
    return json.loads(path.read_text())


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n")


def package(task, source, execution_root, output):
    task, source, execution_root, output = [Path(p).resolve() for p in (task, source, execution_root, output)]
    require(not output.exists(), "Bundle output must be a new directory")
    preparation = load(task / "preparation.json")
    build = load(task / "build-03.json")
    toolchain = load(task / "toolchain.json")
    require(preparation["sourceCommit"] == COMMIT and build["sourceCommit"] == COMMIT,
            "Unexpected source commit")
    require(preparation["sourceArchive"]["sha256"] == SOURCE_SHA
            and digest(task / Path(preparation["sourceArchive"]["path"]).name)["sha256"] == SOURCE_SHA,
            "Source archive differs from the pinned input")
    require(preparation["tool"]["sha256"] == BAZEL_SHA
            and digest(task / Path(preparation["tool"]["path"]).name)["sha256"] == BAZEL_SHA,
            "Bazel tool differs from its verified official checksum")
    require(build["exitCode"] == 0 and all(flag in build["command"] for flag in PROFILE),
            "The supported static CPU profile was not built successfully")
    require((source / "ondeviceai_static/BUILD.bazel").read_bytes() ==
            Path(__file__).with_name("BUILD.bazel.overlay").read_bytes(), "Build overlay changed")
    output.mkdir(parents=True)

    def copy_member(path, relative):
        require(path.is_file() and not path.is_symlink(), "A required original input is not a regular file")
        destination = output / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, destination)
        require(destination.read_bytes() == path.read_bytes(), "Original bytes changed while copying")
        return {"path": relative, **digest(destination)}

    headers = [copy_member(source / "c" / name, "include/" + name) for name in PUBLIC_HEADERS]
    targets, transforms, params_records, repositories = {}, {}, [], set()
    native_options = ["-lc++", "-framework", "Foundation", "-framework", "AVFAudio",
                      "-framework", "AudioToolbox", "-framework", "Metal"]
    for target, suffix in [("iosArm64", ""), ("iosSimulatorArm64", "-simulator")]:
        encapsulation = task / ("encapsulation-" + target + "-corrected-01")
        metadata = load(encapsulation / "encapsulation.json")
        require(metadata["onlyDeclaredAbiDefinedGlobalsRemain"] and metadata["debugStripped"]
                and metadata["embeddedLlvmSectionCountAfterPrelink"] == 0
                and not metadata["declaredButNotDefinedApi"]
                and not metadata["duplicateSymbolSuppressionUsed"]
                and not metadata["privateExternalModeUsed"], "A slice is not fully encapsulated")
        archive = encapsulation / "libLiteRTLMCPU.a"
        require(digest(archive) == {k: metadata["finalArchive"][k] for k in ("sizeBytes", "sha256")},
                "An encapsulated archive changed")
        raw = archive.read_bytes()
        require(raw.startswith(b"!<arch>\n") and b"/Users/" not in raw and b"/private/tmp/" not in raw,
                "A static slice contains an unexpected publisher path or format")
        targets[target] = {"minimumOs": "15.0", "linkerOpts": native_options,
                           "archive": copy_member(archive, target + "/libLiteRTLMCPU.a")}
        transforms[target] = metadata
        params = execution_root / ("bazel-out/darwin_arm64-opt/bin/ondeviceai_static/"
                                   "CLiteRTLMCPU-arm64-apple-ios15.0" + suffix + "-fl.a-2.params")
        params_raw = params.read_text()
        require("/Users/" not in params_raw and "/private/tmp/" not in params_raw,
                "Private producer paths occur in archive input metadata")
        repositories.update(re.findall(r"/external/([^/\s]+)/", params_raw))
        params_records.append(copy_member(params, "provenance/" + target + "-archive-inputs.params"))

    # These are actual static input repositories. Eigen is additionally retained
    # because its template headers compile into consumers of LiteRT, without a
    # standalone archive row. This does not claim per-symbol source attribution.
    archive_repositories = set(repositories)
    header_repositories = {"eigen_archive", "FP16", "FXdiv", "SafeInt", "gemmlowp",
                           "nlohmann_json", "opencl_headers", "org_tensorflow", "tsl", "xla"}
    configured_closure = task / "configured-closure-01.txt"
    configured_repositories = set(re.findall(r"@@?([^/\s]+)//", configured_closure.read_text()))
    require(header_repositories <= configured_repositories,
            "A retained header-source repository is not in the actual configured dependency closure")
    repositories.update(header_repositories)
    external = execution_root.parent.parent / "external"
    notice_records = []
    notice_objects = {}

    def notice(path, identity, relative, scope="original_license_or_notice"):
        require(path.is_file() and not path.is_symlink(), "Missing original notice: " + identity + "/" + relative)
        raw = path.read_bytes()
        require(b"/Users/" not in raw and b"/private/tmp/" not in raw, "Private path in a notice input")
        sha = hashlib.sha256(raw).hexdigest()
        object_path = "notices/objects/" + sha + path.suffix
        if object_path not in notice_objects:
            notice_objects[object_path] = copy_member(path, object_path)
        notice_records.append({"repository": identity, "sourcePath": relative,
                               "scope": scope, **notice_objects[object_path]})

    notice(source / "LICENSE", "LiteRT-LM", "LICENSE")
    for identity in sorted(repositories):
        root = external / identity
        require(root.is_dir(), "Missing linked source repository: " + identity)
        selected = []
        if identity.startswith("rust_macos_"):
            selected = [root / "share/doc/rust/COPYRIGHT-library.html"]
        else:
            for directory, children, files in os.walk(root, followlinks=False):
                children[:] = sorted(name for name in children if name not in {".git", "node_modules", "target", "testdata"})
                for name in sorted(files):
                    path = Path(directory) / name
                    if (not path.is_symlink() and path.is_file() and
                            (name.upper().startswith(("LICENSE", "LICENCE", "COPYING", "NOTICE", "COPYRIGHT"))
                             or "LICENSES" in path.relative_to(root).parts)):
                        selected.append(path)
        if identity == "fft2d":
            selected += [root / "readme.txt", root / "readme2d.txt"]
        if identity == "minizip":
            selected += [root / "minizip/unzip.h", root / "minizip/zip.h", root / "minizip/ioapi.h"]
        require(selected, "No original notice retained for linked repository: " + identity)
        for path in sorted(set(selected)):
            notice(path, identity, path.relative_to(root).as_posix())

    # KleidiAI uses SPDX license files with placeholder copyright fields. Keep
    # the original source copyright/SPDX lines alongside those license texts.
    copyright_lines = []
    kleidi = external / "KleidiAI"
    for path in sorted((kleidi / "kai").rglob("*")):
        if path.is_file() and not path.is_symlink() and path.stat().st_size <= 2 * 1024 * 1024:
            lines = [line for line in path.read_text(errors="replace").splitlines()
                     if "SPDX-FileCopyrightText:" in line or "SPDX-License-Identifier:" in line]
            if lines:
                copyright_lines += [path.relative_to(kleidi).as_posix(), *lines, ""]
    require(copyright_lines, "KleidiAI source copyright notices are missing")
    copyright_path = output / "notices/KleidiAI-source-copyrights.txt"
    copyright_path.write_text("\n".join(copyright_lines))
    notices = {"schemaVersion": 1, "kind": "source-built-litert-static-notices",
               "scope": "Original notice files from actual static archive input repositories, plus identified configured header-source repositories; not a per-symbol or legal-clearance claim.",
               "archiveInputRepositories": sorted(archive_repositories),
               "additionalConfiguredHeaderRepositories": sorted(header_repositories - archive_repositories),
               "repositories": sorted({"LiteRT-LM", *repositories}), "records": notice_records,
               "additionalCopyrights": {"path": copyright_path.relative_to(output).as_posix(), **digest(copyright_path)}}
    write_json(output / "notices/manifest.json", notices)
    index = ["# Source-built LiteRT CPU notices", "",
             "Original files are retained byte for byte in `objects/`. `manifest.json` maps every object to its source repository and path.", "",
             "The native runtime is built from LiteRT-LM 0.20.0 using LLGuidance constraints. It is a derivative of the pinned source, not the original dynamic release binary.", "",
             "Read `../source-information.md` for source archives, build configuration and the Eigen MPL source-availability route.", ""]
    for row in notice_records:
        index.append("- `" + row["repository"] + "/" + row["sourcePath"] + "`: [original file](../" + row["path"] + ")")
    (output / "notices/index.md").write_text("\n".join(index) + "\n")

    # Recipes and patches are source material; no private producer command line
    # or user-home path is copied into the public bundle.
    recipes = []
    for root, identity, names in [
        (source, "LiteRT-LM", ["WORKSPACE", "Cargo.lock", "cargo-bazel-lock.json",
                              "build_config/BUILD", "third_party/sentencepiece/sentencepiece.patch"]),
        (external / "litert", "LiteRT", ["litert_workspace.bzl", "third_party/eigen3/eigen_archive.BUILD"]),
    ]:
        for name in names:
            recipes.append(copy_member(root / name, "provenance/recipes/" + identity + "/" + name))
    recipes.append(copy_member(Path(__file__).with_name("BUILD.bazel.overlay"), "provenance/BUILD.bazel.overlay"))
    source_information = """# Source information for the source-built LiteRT CPU runtime

This bundle contains a source-built static derivative of LiteRT-LM 0.20.0 at
commit `95df4c2a932b4917ace66fcfef6c154e8d2a6699`. It does not contain the
official release's dynamic CLiteRTLM framework. No source file was patched for
symbol encapsulation; the added static-XCFramework build target is retained in
`provenance/BUILD.bazel.overlay`. The linker then prelinks every archive member,
localizes internal symbols, removes debug metadata and rearchives native code.

- Source: https://github.com/google-ai-edge/LiteRT-LM/tree/95df4c2a932b4917ace66fcfef6c154e8d2a6699
- Archive: https://codeload.github.com/google-ai-edge/LiteRT-LM/tar.gz/95df4c2a932b4917ace66fcfef6c154e8d2a6699
- Source archive SHA-256: `51f33f79eb963d9ca41e2b98c3b1f9d4968c947107dfb9986539dd5b46f5cdd2`
- The original `WORKSPACE`, Cargo lockfiles, build configuration and relevant
  dependency recipes/patches are retained under `provenance/recipes/`.
- The CPU configuration uses `enable_fst_constraints=false`,
  `enable_llguidance=true`, `enable_constrained_decoding=true`. This uses the
  upstream LLGuidance branch and does not use a dynamic FST provider or a stub.
- LiteRT source revision: `bf49eb62406d15948261a840c9dcd8e4f13b478c`.
  https://github.com/google-ai-edge/LiteRT/archive/bf49eb62406d15948261a840c9dcd8e4f13b478c.tar.gz
  SHA-256: `f5ee44f21843bc6634c02d20d5abb2e4dc0feb83d702b73b5073f10c008231ba`.

## Eigen source availability

Eigen template code retains its applicable licenses, including MPL-2.0. Its
source is available without charge from this project from the immutable archive:

https://gitlab.com/libeigen/eigen/-/archive/ea13a98decd497a8c5588fb5de71b57bcf10d864/eigen-ea13a98decd497a8c5588fb5de71b57bcf10d864.tar.gz

SHA-256: `35c6126e246585d9cf6600b65471582c2701aae64b784a6fd19168a90cfc841e`.
The pinned LiteRT `litert_workspace.bzl` declares that exact source and digest.
It applies no Eigen source patch; `third_party/eigen3/eigen_archive.BUILD` adds
Bazel targets and compile definitions. Both original recipes and original Eigen
license files, including `COPYING.MPL2`, are retained here. This project's
Apache-2.0 license does not replace any third-party license.

## Scope and original notices

`notices/manifest.json` maps original notices to the repositories actually
listed in each static archive's input parameters and separately lists retained
configured header-source repositories. Rust's standard-library copyright/license
document and Eigen's template-header notices are included.
KleidiAI source copyright lines accompany its SPDX license texts. Recipe files
and lockfiles identify pinned upstream dependency sources; archive inputs are
retained as relative paths. This is conservative repository-level retention,
not an assertion that every mentioned file is used by every final application,
an overall legal-clearance conclusion, or a claim of a hermetic rebuild.

The local native acceptance probe linked these static bytes with unchanged
ONNX Runtime 1.24.3 and ran on iOS Simulator 27.2: LiteRT C API version and CPU
configuration succeeded and ONNX executed an authored graph. It did not load
or generate text with a LiteRT language model, test physical Apple hardware,
or establish performance, energy use or minimum-OS qualification.
"""
    (output / "source-information.md").write_text(source_information)
    probe = load(task / "combined-probe-01/run-01.json")
    require(probe["passed"] and "LiteRT C API 1.1.0 configuration OK" in probe["output"],
            "Combined static native acceptance probe has not passed")
    manifest = {
        "schemaVersion": 1, "kind": "ondevice-ai-litert-static-bundle",
        "sdkVersion": "0.20.0", "cApiVersion": "1.1.0", "sourceCommit": COMMIT,
        "sourceBuiltDerivative": True, "headers": headers, "targets": targets,
        "notices": [{"path": "notices/manifest.json", **digest(output / "notices/manifest.json")},
                    {"path": "notices/index.md", **digest(output / "notices/index.md")},
                    notices["additionalCopyrights"], *notice_objects.values()],
        "sourceInformation": {"path": "source-information.md", **digest(output / "source-information.md")},
        "provenance": {
            "sourceArchive": {k: preparation["sourceArchive"][k] for k in ("url", "sizeBytes", "sha256")},
            "bazel": {"version": "7.6.1", **{k: preparation["tool"][k] for k in ("url", "sizeBytes", "sha256")}},
            "toolchain": {"xcode": toolchain["tools"]["xcode"]["output"],
                          "clang": toolchain["tools"]["clang"]["output"].splitlines()[0],
                          "sdkVersion": "27.2"},
            "buildFlags": PROFILE, "hostJvmMaximumHeap": "2g", "hermeticBuildClaimed": False,
            "configuredDependencyClosure": digest(configured_closure),
            "rawXcframework": {k: build["artifact"][k] for k in ("sizeBytes", "sha256")},
            "sliceTransforms": transforms, "staticArchiveInputParameters": params_records,
            "dependencyRecipes": recipes,
            "acceptance": {"combinedSimulatorLinkAndRun": True, "runtimeVersion": probe["selection"]["runtimeVersion"],
                           "scope": probe["scope"], "output": probe["output"], "binary": probe["binary"],
                           "liteRtLanguageModelInferencePerformed": False,
                           "unchangedOnnxRuntime": "1.24.3", "physicalDeviceTestPerformed": False},
        },
    }
    write_json(output / "manifest.json", manifest)
    for path in output.rglob("*"):
        if path.is_file() and path.suffix != ".a":
            raw = path.read_bytes()
            require(b"/Users/" not in raw and b"/private/tmp/" not in raw,
                    "A private producer path entered public metadata")
    return {"manifest": digest(output / "manifest.json"), "noticeRecords": len(notice_records),
            "noticeObjects": len(notice_objects), "targets": targets}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--task-directory", required=True, type=Path)
    parser.add_argument("--source", required=True, type=Path)
    parser.add_argument("--execution-root", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    arguments = parser.parse_args()
    print(json.dumps(package(arguments.task_directory, arguments.source,
                             arguments.execution_root, arguments.output), sort_keys=True))


if __name__ == "__main__":
    main()
