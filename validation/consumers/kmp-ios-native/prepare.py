#!/usr/bin/env python3
"""Copy a self-contained iOS native SDK consumer; never resolves or builds it."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from urllib.parse import unquote, urlparse


ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "validation/consumers"))
import prepare_central as safe


PREFIX = "validation/consumers/kmp-ios-native/"
PLAN = "consumer-inputs.json"
OWN_FILES = (
    "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
    "src/commonMain/kotlin/consumer/RuntimeSetup.kt",
    "src/iosMain/kotlin/consumer/IosConsumer.kt", "swift/main.swift",
)
COPIES = {
    **{name: PREFIX + name for name in OWN_FILES},
    "version-catalog.toml": "gradle/libs.versions.toml",
    "assets/tokens.onnx": "native-test-fixtures/onnx/tokens.onnx",
    **{name: name for name in safe.WRAPPER_FILES},
}
LITERT_COPIES = {
    "src/iosMain/kotlin/consumer/TrainedLiteRtConsumer.kt": PREFIX + "acceptance/litert/TrainedLiteRtConsumer.kt",
    "swift/main.swift": PREFIX + "acceptance/litert/main.swift",
    "assets/qwen2.5-1.5b-int8.lock.json": "validation/text-models/qwen2.5-1.5b-int8.lock.json",
    "run_trained.py": PREFIX + "acceptance/litert/run_trained.py",
}
CONTROLS = {
    "dependenciesResolved": False, "buildExecuted": False, "networkAccess": False,
    "physicalDeviceAccess": False, "cloudInference": False, "sdkSourceFallback": False,
}


def require(condition: bool, reason: str) -> None:
    if not condition:
        raise ValueError(reason)


def repository_uri(value: str) -> str:
    parsed = urlparse(value)
    if not parsed.scheme:
        result = Path(value).resolve().as_uri()
    elif parsed.scheme == "file":
        require(parsed.netloc == "" and parsed.path.startswith("/") and not parsed.query and not parsed.fragment,
                "Use an absolute local Maven repository path or a credential-free HTTPS URL")
        result = Path(unquote(parsed.path)).resolve().as_uri()
    else:
        require(parsed.scheme == "https" and parsed.hostname and not parsed.username and not parsed.password
                and not parsed.query and not parsed.fragment,
                "Use an absolute local Maven repository path or a credential-free HTTPS URL")
        result = value.rstrip("/")
    require(re.fullmatch(r"[A-Za-z0-9._~:/%+-]+", result) is not None, "Repository URL contains unsupported characters")
    return result


def identity(group: str, version: str) -> None:
    require(re.fullmatch(r"[a-z][a-z0-9]*(?:\.[a-z][a-z0-9]*)+", group) is not None, "Invalid SDK group")
    require(re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?", version) is not None,
            "Invalid SDK version")


def encoded(value: object) -> bytes:
    return (json.dumps(value, sort_keys=True, indent=2) + "\n").encode()


def prepare(group: str, version: str, repository: str, output: Path, with_litert: bool = False) -> dict[str, object]:
    identity(group, version)
    selected = repository_uri(repository)
    output = safe.output_path(output, True)
    source_info, source_pin = safe.read_file(ROOT / "validation/notices/native-source-information.md")
    substitutions = {
        "@@SDK_GROUP@@": group, "@@SDK_VERSION@@": version, "@@SDK_REPOSITORY@@": selected,
        "@@NATIVE_SOURCE_INFORMATION_SHA256@@": hashlib.sha256(source_info).hexdigest(),
        "@@LITERT_MODULE@@": ', "adapter-litert-ios"' if with_litert else "",
    }
    originals = {"validation/notices/native-source-information.md": source_pin}
    files = {}
    copies = {**COPIES, **(LITERT_COPIES if with_litert else {})}
    for name, origin in copies.items():
        raw, pin = safe.read_file(ROOT / origin)
        originals[origin] = pin
        if name.endswith((".gradle.kts", ".kt")):
            text = raw.decode()
            for token, replacement in substitutions.items():
                text = text.replace(token, replacement)
            require("@@" not in text, "Unsubstituted consumer template token")
            raw = text.encode()
        files[name] = {"raw": raw, "path": name, "sourcePath": origin,
                       "sizeBytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest(),
                       "mode": 0o700 if name == "gradlew" else 0o600}
    _, preparer_pin = safe.read_file(Path(__file__))
    originals[PREFIX + "prepare.py"] = preparer_pin
    require(len(files) <= 32 and sum(row["sizeBytes"] for row in files.values()) <= 2 * 1024 * 1024,
            "Consumer input size bound exceeded")
    plan = {
        "schemaVersion": 1, "kind": "independent-kmp-ios-native-consumer", "status": "prepared_not_executed",
        "group": group, "version": version, "sdkRepository": selected,
        "sourceRepository": "https://github.com/sirKings/ondevice-ai",
        "frameworkName": "ConsumerCore", "frameworkIsStatic": False,
        "trainedLiteRtAcceptance": with_litert,
        "nativeSourceInformationSha256": substitutions["@@NATIVE_SOURCE_INFORMATION_SHA256@@"],
        "tasks": ["linkDebugFrameworkIosArm64", "linkDebugFrameworkIosSimulatorArm64"],
        "files": [{key: row[key] for key in ("path", "sourcePath", "sizeBytes", "sha256", "mode")}
                  for _, row in sorted(files.items())],
        "sourceBindings": [{"path": name, **row} for name, row in sorted(originals.items())],
        "controls": CONTROLS,
    }
    with safe.new_output(output) as directory:
        for name, row in sorted(files.items()):
            with directory.create_file(name) as stream:
                stream.write(row["raw"])
                os.fchmod(stream.fileno(), row["mode"])
        with directory.create_file(PLAN) as stream:
            stream.write(encoded(plan))
        for origin, pin in originals.items():
            _, current = safe.read_file(ROOT / origin)
            require(current == pin, "Consumer source changed during preparation")
        check(output, hashlib.sha256(encoded(plan)).hexdigest())
    return plan


def check(directory: Path, expected_plan_sha256: str) -> dict[str, object]:
    directory = safe.output_path(directory, False)
    raw, _ = safe.read_file(directory / PLAN)
    require(re.fullmatch(r"[0-9a-f]{64}", expected_plan_sha256) is not None and
            hashlib.sha256(raw).hexdigest() == expected_plan_sha256, "Consumer plan digest mismatch")
    plan = json.loads(raw)
    require(raw == encoded(plan) and plan["schemaVersion"] == 1 and
            plan["kind"] == "independent-kmp-ios-native-consumer" and plan["controls"] == CONTROLS,
            "Invalid consumer plan")
    identity(plan["group"], plan["version"])
    require(repository_uri(plan["sdkRepository"]) == plan["sdkRepository"], "Consumer repository identity mismatch")
    require(plan["frameworkName"] == "ConsumerCore" and plan["frameworkIsStatic"] is False,
            "Consumer framework ownership changed")
    require(type(plan.get("trainedLiteRtAcceptance")) is bool, "Missing consumer profile")
    copies = {**COPIES, **(LITERT_COPIES if plan["trainedLiteRtAcceptance"] else {})}
    require([row["path"] for row in plan["files"]] == sorted(copies), "Consumer input inventory mismatch")
    for row in plan["files"]:
        safe.directories.components(row["path"])
        _, observed = safe.read_file(directory / row["path"])
        require(observed == {key: row[key] for key in ("sizeBytes", "sha256")}, "Consumer input changed")
    # Generated Gradle state is allowed after a build; additional source/build
    # inputs are not. No original SDK source file is consulted during this check.
    names = []
    for parent, directories, leaves in os.walk(directory, followlinks=False):
        relative = Path(parent).relative_to(directory)
        directories[:] = [name for name in directories
                          if relative.parts or name not in {"build", ".gradle", ".kotlin"}]
        for name in [*directories, *leaves]:
            require(not (Path(parent) / name).is_symlink(), "Consumer inputs must not contain symlinks")
        names.extend((relative / name).as_posix() for name in leaves)
    require(set(names) == {*copies, PLAN}, "Unexpected consumer input")
    settings = (directory / "settings.gradle.kts").read_text()
    build = (directory / "build.gradle.kts").read_text()
    require('url = uri("' + plan["sdkRepository"] + '")' in settings and
            'includeGroup("' + plan["group"] + '")' in settings and "exclusiveContent" in settings,
            "SDK repository exclusivity changed")
    require(not re.search(r"\b(?:includeBuild|mavenLocal|project|dependencySubstitution|flatDir)\s*\(", settings + build)
            and "../" not in settings + build and "isStatic = false" in build and "export(" not in build,
            "Consumer gained an SDK source/manual framework fallback")
    return plan


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    create = commands.add_parser("prepare")
    create.add_argument("--sdk-group", required=True)
    create.add_argument("--sdk-version", required=True)
    create.add_argument("--sdk-repository", required=True)
    create.add_argument("--output", type=Path, required=True)
    create.add_argument("--with-litert", action="store_true",
                        help="Include opt-in trained LiteRT + ONNX acceptance; never copies or downloads model weights")
    verify = commands.add_parser("check")
    verify.add_argument("--directory", type=Path, required=True)
    verify.add_argument("--expected-plan-sha256", required=True)
    args = parser.parse_args()
    try:
        if args.command == "prepare":
            plan = prepare(args.sdk_group, args.sdk_version, args.sdk_repository, args.output, args.with_litert)
        else:
            plan = check(args.directory, args.expected_plan_sha256)
    except Exception as error:
        print(json.dumps({"status": "failed", "reason": str(error)}))
        return 2
    print(json.dumps({"status": "prepared_not_executed" if args.command == "prepare" else "inputs_verified",
                      "group": plan["group"], "version": plan["version"], "sdkRepository": plan["sdkRepository"],
                      "fileCount": len(plan["files"]), "planSha256": hashlib.sha256(encoded(plan)).hexdigest(),
                      "controls": plan["controls"]}, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main())
