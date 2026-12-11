#!/usr/bin/env python3
"""Build producer-only static iOS bridges for cinterop; never downloads or publishes."""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile


TARGETS = {
    "iosArm64": ("iphoneos", "arm64-apple-ios17.0", "ios-arm64"),
    "iosSimulatorArm64": (
        "iphonesimulator", "arm64-apple-ios17.0-simulator", "ios-arm64_x86_64-simulator"
    ),
}
SWIFT_SOURCES = (
    "BridgeABI.swift", "FoundationModelConstraint.swift",
    "FoundationModelsEngine.swift",
)


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def digest(path: Path) -> str:
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def regular(path: Path) -> None:
    metadata = path.lstat()
    require(stat.S_ISREG(metadata.st_mode), f"Expected a regular, non-symlink file: {path}")


def run(arguments: list[str], cwd: Path) -> None:
    subprocess.run(arguments, cwd=cwd, check=True, env={**os.environ, "ZERO_AR_DATE": "1"})


def definition(kind: str, library_path: str, linker_options: list[str] | None = None) -> str:
    path = Path(library_path)
    require(not path.is_absolute() and ".." not in path.parts,
            "Native library path must be producer-relative")
    require("\n" not in library_path and "\r" not in library_path and " " not in library_path,
            "Native output path must not contain whitespace")
    if kind == "apple":
        header = "OnDeviceAIAppleBridge.h"
        libraries = "libOnDeviceAIAppleBridge.a"
        package = "dev.ondevice.ai.apple.cinterop"
        linker = "-weak_framework FoundationModels"
    elif kind == "onnx":
        header = "OnnxBridge.h"
        libraries = "libOnDeviceAIOnnxBridge.a libonnxruntime.a"
        package = "dev.ondevice.ai.onnx.cinterop"
        linker = "-lc++ -framework Foundation -framework CoreML -framework Accelerate"
    else:
        require(kind == "litert", "Unknown bridge kind")
        header = "engine.h conversation.h error_reporter.h"
        libraries = "libLiteRTLMCPU.a"
        package = "dev.ondevice.ai.litert.cinterop"
        linker = " ".join(litert_linker_options(linker_options or []))
    return (
        f"headers = {header}\nheaderFilter = {header}\npackage = {package}\n"
        f"staticLibraries = {libraries}\nlibraryPaths = {library_path}\n"
        f"linkerOpts = {linker}\n"
    )


def litert_linker_options(options: list[str]) -> list[str]:
    require(isinstance(options, list) and len(options) <= 48 and all(isinstance(item, str) for item in options),
            "Invalid LiteRT system linker options")
    libraries = {"-lc++", "-lc++abi", "-lz", "-liconv", "-lm", "-ldl", "-lSystem", "-lobjc", "-lsqlite3", "-lbz2"}
    frameworks = {"Foundation", "Accelerate", "CoreML", "Metal", "MetalKit", "CoreVideo", "CoreMedia", "AVFAudio",
                  "CoreGraphics", "AudioToolbox", "CoreAudio", "Security", "IOSurface", "OpenGLES", "QuartzCore"}
    position = 0
    while position < len(options):
        value = options[position]
        if value in libraries:
            position += 1
        else:
            require(value in ("-framework", "-weak_framework") and position + 1 < len(options)
                    and options[position + 1] in frameworks, "LiteRT linker options must name reviewed system libraries/frameworks only")
            position += 2
    return options


def litert_bundle(directory: Path, target: str) -> dict[str, object]:
    require(not directory.is_symlink() and directory.is_dir(), "Select a reviewed local LiteRT static bundle")
    directory = directory.resolve()
    manifest = directory / "manifest.json"
    regular(manifest)
    require(0 < manifest.stat().st_size <= 2 * 1024 * 1024, "LiteRT bundle manifest size is out of bounds")
    raw = manifest.read_bytes()
    value = json.loads(raw)
    require(isinstance(value, dict), "LiteRT bundle manifest must be an object")
    require(type(value.get("schemaVersion")) is int and value["schemaVersion"] == 1
            and value.get("kind") == "ondevice-ai-litert-static-bundle"
            and value.get("sdkVersion") == "0.20.0" and value.get("cApiVersion") == "1.1.0"
            and value.get("sourceCommit") == "95df4c2a932b4917ace66fcfef6c154e8d2a6699",
            "LiteRT bundle does not match the reviewed source SDK/C API")
    require(isinstance(value.get("targets"), dict), "LiteRT bundle must declare target slices")
    selected = value["targets"][target]
    require(isinstance(selected, dict), "Invalid LiteRT target slice")
    require(selected.get("minimumOs") == "15.0", "Unexpected LiteRT minimum iOS version")
    linker = litert_linker_options(selected["linkerOpts"])

    def member(row: dict[str, object], maximum: int) -> Path:
        require(isinstance(row, dict), "Invalid LiteRT bundle member")
        name = row["path"]
        require(isinstance(name, str), "Invalid LiteRT bundle member path")
        path = PurePosixPath(name)
        require(path.parts and not path.is_absolute() and ".." not in path.parts and "\\" not in name
                and path.as_posix() == name, "Unsafe LiteRT bundle member path")
        result = directory / name
        for parent in (result, *result.parents):
            if parent == directory:
                break
            require(not parent.is_symlink(), "LiteRT bundle members must not use symlinks")
        regular(result)
        require(type(row["sizeBytes"]) is int and 0 < row["sizeBytes"] <= maximum
                and result.stat().st_size == row["sizeBytes"] and digest(result) == row["sha256"],
                "LiteRT bundle member differs from its reviewed manifest")
        return result

    require(selected["archive"]["path"] == f"{target}/libLiteRTLMCPU.a", "Unexpected target LiteRT archive")
    archive = member(selected["archive"], 512 * 1024 * 1024)
    with archive.open("rb") as stream:
        require(stream.read(8) == b"!<arch>\n", "LiteRT input must be a static ar archive; dynamic fallback is disabled")
    rows = value["headers"]
    require(isinstance(rows, list) and 4 <= len(rows) <= 16, "Invalid LiteRT C header inventory")
    headers = []
    for row in rows:
        path = PurePosixPath(row["path"])
        require(len(path.parts) == 2 and path.parts[0] == "include" and path.suffix == ".h",
                "LiteRT headers must be direct include/*.h members")
        headers.append(member(row, 2 * 1024 * 1024))
    require(len(set(headers)) == len(headers) and
            {"engine.h", "conversation.h", "error_reporter.h", "api_export.h"}.issubset({p.name for p in headers}),
            "LiteRT bundle lacks the required C ABI headers")
    return {"archive": archive, "archiveSha256": selected["archive"]["sha256"],
            "archiveSizeBytes": selected["archive"]["sizeBytes"], "headers": headers,
            "headerPins": {Path(row["path"]).name: row for row in rows}, "linkerOpts": linker,
            "manifestSha256": hashlib.sha256(raw).hexdigest(), "sdkVersion": value["sdkVersion"],
            "cApiVersion": value["cApiVersion"], "sourceCommit": value["sourceCommit"]}


def onnx_inputs(repository: Path, selected: Path) -> tuple[bytes, dict[str, object]]:
    regular(selected)
    entry, notices = onnx_notices(repository)
    outer, inner = entry["outerArchive"], entry["innerArchive"]
    selected_size, selected_digest = selected.stat().st_size, digest(selected)
    if (selected_size, selected_digest) == (inner["sizeBytes"], inner["sha256"]):
        raw = selected.read_bytes()
    else:
        require((selected_size, selected_digest) == (outer["sizeBytes"], outer["sha256"]),
                "ONNX input does not match the pinned official NuGet or XCFramework archive")
        with zipfile.ZipFile(selected) as package:
            require(package.getinfo(inner["member"]).file_size == inner["sizeBytes"],
                    "ONNX inner archive size mismatch")
            raw = package.read(inner["member"])
    require(len(raw) == inner["sizeBytes"] and hashlib.sha256(raw).hexdigest() == inner["sha256"],
            "ONNX XCFramework archive checksum mismatch")
    return raw, {"version": entry["version"], "sha256": inner["sha256"],
                 "sizeBytes": inner["sizeBytes"], "notices": notices}


def onnx_notices(repository: Path) -> tuple[dict[str, object], list[Path]]:
    inventory = json.loads((repository / "validation/dependencies/native-components.json").read_text())
    # The inventory is an object with a components array; tolerate no alternate version.
    components = inventory["components"]
    entry = next(item for item in components if item["id"] == "onnxruntime-apple")
    require(entry["version"] == "1.24.3", "Update the native build after reviewing the ONNX version")
    notices = []
    for notice in entry["retainedNotices"]:
        source = repository / notice["retainedPath"]
        regular(source)
        require(source.stat().st_size == notice["sizeBytes"] and digest(source) == notice["sha256"],
                "Retained ONNX Runtime notice differs from its pinned original bytes")
        notices.append(source)
    return entry, notices


def kotlin_string(text: str) -> str:
    return json.dumps(text, ensure_ascii=True).replace("$", "\\$")


def retained_litert_notices(repository: Path) -> tuple[dict[str, object], dict[str, bytes]]:
    inventory = repository / "build-support/ios-interop/litert-notices/inventory.json"
    regular(inventory)
    require(inventory.stat().st_size <= 256 * 1024, "LiteRT notice inventory is out of bounds")
    plan = json.loads(inventory.read_bytes())
    require(plan.get("schemaVersion") == 1 and plan.get("kind") == "retained-source-built-litert-ios-notices"
            and plan.get("sdkVersion") == "0.20.0" and plan.get("cApiVersion") == "1.1.0"
            and plan.get("sourceCommit") == "95df4c2a932b4917ace66fcfef6c154e8d2a6699",
            "Unexpected retained LiteRT notice identity")
    require(isinstance(plan.get("bundleManifestSha256"), str) and len(plan["bundleManifestSha256"]) == 64
            and all(value in "0123456789abcdef" for value in plan["bundleManifestSha256"]),
            "Invalid reviewed LiteRT manifest checksum")
    rows = plan["files"]
    require(isinstance(rows, list) and 0 < len(rows) <= 256, "LiteRT notice file count is out of bounds")
    result = {}
    total = 0
    for row in rows:
        name, source_name = row["path"], row["sourcePath"]
        for value in (name, source_name):
            require(isinstance(value, str), "Invalid retained LiteRT notice path")
            path = PurePosixPath(value)
            require(path.parts and not path.is_absolute() and ".." not in path.parts and "\\" not in value
                    and path.as_posix() == value, "Unsafe retained LiteRT notice path")
        require(source_name.startswith("build-support/ios-interop/litert-notices/objects/"),
                "LiteRT notice source is outside retained notice objects")
        source = repository / source_name
        for parent in (source, *source.parents):
            if parent == repository:
                break
            require(not parent.is_symlink(), "Retained LiteRT notices must not use symlinks")
        regular(source)
        require(type(row["sizeBytes"]) is int and 0 < row["sizeBytes"] <= 2 * 1024 * 1024,
                "LiteRT notice size is out of bounds")
        total += row["sizeBytes"]
        require(total <= 4 * 1024 * 1024, "Retained LiteRT notice set is oversized")
        raw = source.read_bytes()
        require(name not in result and len(raw) == row["sizeBytes"]
                and hashlib.sha256(raw).hexdigest() == row["sha256"], "Retained LiteRT notice differs from its original bytes")
        raw.decode("utf-8")
        result[name] = raw
    require(total <= 4 * 1024 * 1024 and plan["noticeManifestPath"] in result
            and plan["sourceInformationPath"] in result, "Retained LiteRT notice set is incomplete or oversized")
    return plan, result


def prepare_litert_notices(repository: Path, project: Path, output: Path) -> dict[str, object]:
    require(not output.is_symlink(), "Native notice output must not be a symlink")
    repository, project, output = repository.resolve(), project.resolve(), output.resolve()
    require(project == repository / "adapter-litert-ios" and
            output == project / "build/generated/litert-native-notices/iosMain", "Unexpected LiteRT native notice output")
    for path in (project / "build", project / "build/generated", output.parent):
        require(not path.is_symlink(), "Native notice output parents must not be symlinks")
    plan, files = retained_litert_notices(repository)
    source_name = plan["sourceInformationPath"]
    manifest_name = plan["noticeManifestPath"]
    lines = [
        '@file:Suppress("ktlint:standard:max-line-length")', "", "package dev.ondevice.ai.litert", "",
        "/** Original notice bytes and source availability for the bundled source-built iOS CPU runtime. */",
        "public object LiteRtIosRuntimeNotices {",
    ]
    for property_name, value in (("runtimeVersion", plan["sdkVersion"]), ("cApiVersion", plan["cApiVersion"]),
                                 ("sourceCommit", plan["sourceCommit"]), ("bundleManifestSha256", plan["bundleManifestSha256"])):
        lines.append(f"    public val {property_name}: String get() = {kotlin_string(value)}")
    lines += [
        "    public val paths: List<String>", "        get() =", "            listOf(",
        *(f"                {kotlin_string(name)}," for name in sorted(files)), "            )", "",
        f"    public val sourceInformation: String get() = checkNotNull(text({kotlin_string(source_name)}))",
        f"    public val sourceInformationSha256: String get() = checkNotNull(sha256({kotlin_string(source_name)}))",
        f"    public val noticeManifestJson: String get() = checkNotNull(text({kotlin_string(manifest_name)}))",
        f"    public val noticeManifestSha256: String get() = checkNotNull(sha256({kotlin_string(manifest_name)}))",
        "", "    public fun bytes(path: String): ByteArray? = text(path)?.encodeToByteArray()",
        "", "    public fun text(path: String): String? = content(sha256(path))",
        "", "    public fun sha256(path: String): String? =", "        when (path) {",
        *(f"            {kotlin_string(name)} -> {kotlin_string(hashlib.sha256(raw).hexdigest())}" for name, raw in sorted(files.items())),
        "            else -> null", "        }", "", "    private fun content(sha256: String?): String? =", "        when (sha256) {",
    ]
    objects = {hashlib.sha256(raw).hexdigest(): raw for raw in files.values()}
    lines += [*(f"            {kotlin_string(checksum)} -> {kotlin_string(raw.decode('utf-8'))}" for checksum, raw in sorted(objects.items())),
              "            else -> null", "        }", "}", ""]
    source = "\n".join(lines).encode()
    require(len(source) <= 8 * 1024 * 1024, "Generated native notice source is out of bounds")
    destination = output / "dev/ondevice/ai/litert/LiteRtIosRuntimeNotices.kt"
    destination.parent.mkdir(parents=True, exist_ok=True)
    require(not destination.is_symlink(), "Generated native notice source must not be a symlink")
    destination.write_bytes(source)
    return {"sourceSha256": hashlib.sha256(source).hexdigest(), "fileCount": len(files),
            "originalBytes": sum(len(raw) for raw in files.values()),
            "bundleManifestSha256": plan["bundleManifestSha256"]}


def prepare_notices(repository: Path, project: Path, output: Path) -> dict[str, object]:
    require(not output.is_symlink(), "Native output must not be a symlink")
    repository, project, output = repository.resolve(), project.resolve(), output.resolve()
    require(project == repository / "adapter-onnx-ios", "Unexpected native notice project")
    require(output == project / "build/generated/onnx-native-notices/iosMain",
            "Native notices must use the adapter's generated source directory")
    for path in (project / "build", project / "build/generated",
                 project / "build/generated/onnx-native-notices", output):
        require(not path.is_symlink(), "Native notice output must not use symlinks")
    entry, notices = onnx_notices(repository)
    source_information = repository / "validation/notices/native-source-information.md"
    regular(source_information)
    require(source_information.stat().st_size <= 64 * 1024, "Native source information is out of bounds")
    fields = {
        "runtimeVersion": entry["version"],
        "license": notices[0].read_bytes().decode("utf-8"),
        "thirdPartyNotices": notices[1].read_bytes().decode("utf-8"),
        "licenseSha256": digest(notices[0]),
        "thirdPartyNoticesSha256": digest(notices[1]),
        "sourceInformation": (
            "ONNX Runtime source: https://github.com/microsoft/onnxruntime/tree/v1.24.3\n"
            f"Official binary distribution: {entry['url']}\n"
            "Original LICENSE and ThirdPartyNotices.txt are exposed without modification.\n"
        ),
        "nativeSourceInformation": source_information.read_bytes().decode("utf-8"),
        "nativeSourceInformationSha256": digest(source_information),
    }
    source = (
        '@file:Suppress("ktlint:standard:max-line-length")\n\n'
        "package dev.ondevice.ai.onnx\n\n"
        "/** Original notices for the native ONNX Runtime embedded in the iOS KLIB. */\n"
        "public object OnnxIosRuntimeNotices {\n" +
        "".join(f"    public val {name}: String get() = {kotlin_string(value)}\n"
                for name, value in fields.items()) + "}\n"
    )
    output.mkdir(parents=True, exist_ok=True)
    generated = output / "dev/ondevice/ai/onnx/OnnxIosRuntimeNotices.kt"
    generated.parent.mkdir(parents=True, exist_ok=True)
    require(not generated.is_symlink(), "Generated notice source must not be a symlink")
    generated.write_text(source)
    return {"runtimeVersion": entry["version"], "sourceSha256": digest(generated),
            "licenseSha256": fields["licenseSha256"],
            "thirdPartyNoticesSha256": fields["thirdPartyNoticesSha256"],
            "nativeSourceInformationSha256": fields["nativeSourceInformationSha256"]}


def extract_onnx(raw: bytes, slice_name: str, destination: Path) -> Path:
    prefix = f"onnxruntime.xcframework/{slice_name}/onnxruntime.framework/"
    with zipfile.ZipFile(io.BytesIO(raw)) as archive:
        members = {entry.filename: entry for entry in archive.infolist()}
        require(len(members) == len(archive.infolist()), "Duplicate ONNX archive members")
        binary = members.get(prefix + "onnxruntime")
        require(binary is not None and 0 < binary.file_size <= 150_000_000,
                "Pinned ONNX archive lacks the target static binary")
        headers = [entry for name, entry in members.items()
                   if name.startswith(prefix + "Headers/") and name.endswith(".h")]
        require(0 < len(headers) <= 100, "Pinned ONNX archive lacks bounded target headers")
        for entry in [binary, *headers]:
            require(stat.S_IFMT(entry.external_attr >> 16) in (0, stat.S_IFREG),
                    "ONNX archive member is not a regular file")
            require(0 < entry.file_size <= 150_000_000, "ONNX member size is out of bounds")
            leaf = Path(entry.filename).name
            if entry is binary:
                output = destination / "official-onnxruntime"
            else:
                output = destination / "include/onnxruntime" / leaf
                output.parent.mkdir(parents=True, exist_ok=True)
            with archive.open(entry) as source, output.open("xb") as target:
                shutil.copyfileobj(source, target)
            require(output.stat().st_size == entry.file_size, "ONNX member extraction was incomplete")
    return destination / "official-onnxruntime"


def prepare(repository: Path, project: Path, kind: str, target: str, output: Path,
            onnx_archive: Path | None, litert_static_bundle: Path | None = None) -> dict[str, object]:
    require(sys.platform == "darwin", "iOS bridge producers require macOS and Xcode")
    require(not output.is_symlink(), "Native output must not be a symlink")
    repository, project, output = repository.resolve(), project.resolve(), output.resolve()
    require(project == repository / f"adapter-{kind}-ios", "Unexpected native adapter project")
    require(output == project / "build/ios-native-bridge" / target,
            "Native output must be the adapter's target-specific build directory")
    relative = output.relative_to(project).as_posix()
    definition(kind, relative)  # Validate before any compilation or output writes.
    for parent in (project / "build", output.parent):
        require(not parent.is_symlink(), "Native output parents must not be symlinks")
    require(not output.is_symlink(), "Native output must not be a symlink")
    output.parent.mkdir(parents=True, exist_ok=True)
    sdk_name, triple, slice_name = TARGETS[target]
    sdk = subprocess.check_output(
        ["xcrun", "--sdk", sdk_name, "--show-sdk-path"], text=True
    ).strip()
    with tempfile.TemporaryDirectory(prefix="native-bridge-", dir=output.parent) as temporary:
        scratch = Path(temporary)
        if kind == "apple":
            module = repository / "apple-bridge"
            inputs = [module / "Sources" / name for name in SWIFT_SOURCES]
            inputs.append(repository / "apple/Sources/OnDeviceAIConstraints/ConstraintSchema.swift")
            inputs.append(repository / "apple/Sources/OnDeviceAIConstraints/AppleModelReadiness.swift")
            for source in [*inputs, module / "include/OnDeviceAIAppleBridge.h", module / "include/module.modulemap"]:
                regular(source)
            archive = scratch / "libOnDeviceAIAppleBridge.a"
            run([
                "xcrun", "swiftc", "-target", triple, "-sdk", sdk, "-swift-version", "5",
                "-parse-as-library", "-O", "-whole-module-optimization",
                "-D", "ONDEVICE_AI_C_BRIDGE", "-package-name", "ondevice_ai_bridge",
                "-I", str(module / "include"), "-module-name", "OnDeviceAIAppleBridge",
                "-module-cache-path", str(scratch / "module-cache"),
                "-debug-prefix-map", f"{repository}=.",
                "-Xfrontend", "-disable-autolink-framework", "-Xfrontend", "FoundationModels",
                "-emit-library", "-static", *map(str, inputs), "-o", str(archive),
            ], scratch)
            archives = [archive]
            metadata: dict[str, object] = {"swiftModule": "OnDeviceAIAppleBridge"}
        elif kind == "onnx":
            require(onnx_archive is not None and onnx_archive.is_file(),
                    "Provide the pinned official ONNX archive with -Pios.onnx.archive=/path/to/archive. "
                    "See build-support/ios-interop/README.md; compilation never downloads it.")
            raw, metadata = onnx_inputs(repository, onnx_archive)
            official = extract_onnx(raw, slice_name, scratch)
            runtime = scratch / "libonnxruntime.a"
            with official.open("rb") as source:
                already_thin_archive = source.read(8) == b"!<arch>\n"
            if not already_thin_archive:
                run(["xcrun", "lipo", str(official), "-thin", "arm64", "-output", str(runtime)], scratch)
            else:
                shutil.copyfile(official, runtime)
            with runtime.open("rb") as source:
                require(source.read(8) == b"!<arch>\n", "Expected a static ONNX ar archive")
            bridge = repository / "apple/Sources/COnnxBridge"
            inputs = [bridge / "OnnxBridge.c", bridge / "include/OnnxBridge.h"]
            for source in inputs:
                regular(source)
            run([
                "xcrun", "--sdk", sdk_name, "clang", "-target", triple, "-isysroot", sdk,
                "-O2", "-fvisibility=hidden", f"-ffile-prefix-map={repository}=.",
                "-I", str(bridge / "include"), "-I", str(scratch / "include"),
                "-c", str(inputs[0]), "-o", str(scratch / "bridge.o"),
            ], scratch)
            archive = scratch / "libOnDeviceAIOnnxBridge.a"
            run(["xcrun", "libtool", "-static", "-o", str(archive), str(scratch / "bridge.o")], scratch)
            archives = [archive, runtime]
            notice_directory = scratch / "notices"
            notice_directory.mkdir()
            for notice in metadata.pop("notices"):
                shutil.copyfile(notice, notice_directory / notice.name)
        else:
            require(kind == "litert" and litert_static_bundle is not None,
                    "Set -Pios.litert.staticBundle to the reviewed local static bundle; dynamic fallback is disabled")
            selected = litert_bundle(litert_static_bundle, target)
            retained, _ = retained_litert_notices(repository)
            require(selected["manifestSha256"] == retained["bundleManifestSha256"],
                    "LiteRT bundle manifest differs from the reviewed notice/provenance binding")
            archive = scratch / "libLiteRTLMCPU.a"
            shutil.copyfile(selected["archive"], archive)
            require(archive.stat().st_size == selected["archiveSizeBytes"] and digest(archive) == selected["archiveSha256"],
                    "LiteRT archive changed while preparing the cinterop input")
            include = scratch / "include"
            include.mkdir()
            for header in selected["headers"]:
                shutil.copyfile(header, include / header.name)
                pin = selected["headerPins"][header.name]
                require((include / header.name).stat().st_size == pin["sizeBytes"]
                        and digest(include / header.name) == pin["sha256"],
                        "LiteRT header changed while preparing the cinterop input")
            inputs = []
            metadata = {key: selected[key] for key in
                        ("manifestSha256", "sdkVersion", "cApiVersion", "sourceCommit", "linkerOpts")}
            archives = [archive]
        for archive in archives:
            regular(archive)
        report = {
            "kind": kind, "target": target, "triple": triple,
            "inputSourceFiles": [{"path": path.relative_to(repository).as_posix(), "sha256": digest(path)}
                                 for path in inputs],
            "archives": [{"name": path.name, "sizeBytes": path.stat().st_size, "sha256": digest(path)}
                         for path in archives],
            "nativeDependency": metadata,
            "consumerPreparationRequired": False,
        }
        (scratch / "bridge.def").write_text(definition(kind, relative, metadata.get("linkerOpts")))
        (scratch / "producer-report.json").write_text(json.dumps(report, indent=2) + "\n")
        # Publish the complete producer-owned set after every compiler/check succeeds.
        if output.exists():
            require(output.is_dir(), "Native output must be a directory")
            shutil.rmtree(output)
        output.mkdir()
        for path in [*archives, scratch / "bridge.def", scratch / "producer-report.json"]:
            shutil.copyfile(path, output / path.name)
        if (scratch / "notices").exists():
            shutil.copytree(scratch / "notices", output / "notices")
        if kind == "litert":
            shutil.copytree(scratch / "include", output / "include")
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, required=True)
    parser.add_argument("--project", type=Path, required=True)
    parser.add_argument("--kind", choices=("apple", "onnx", "litert", "onnx-notices", "litert-notices"), required=True)
    parser.add_argument("--target", choices=tuple(TARGETS))
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--onnx-archive", type=Path)
    parser.add_argument("--litert-static-bundle", type=Path)
    args = parser.parse_args()
    try:
        if args.kind == "litert-notices":
            result = prepare_litert_notices(args.repository, args.project, args.output)
        elif args.kind == "onnx-notices":
            result = prepare_notices(args.repository, args.project, args.output)
        else:
            require(args.target is not None, "Native archive target is required")
            result = prepare(args.repository, args.project, args.kind, args.target,
                             args.output, args.onnx_archive, args.litert_static_bundle)
    except (ValueError, OSError, KeyError, StopIteration, zipfile.BadZipFile,
            subprocess.CalledProcessError) as error:
        print(f"Native iOS bridge preparation failed: {error}", file=sys.stderr)
        return 1
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
