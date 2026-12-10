#!/usr/bin/env python3
"""Prepare/check independent Central consumer inputs; never resolves or builds them."""

import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import sys


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "validation/releases"))
import prepare_bundle as bounds
import signing_workspace as directories


CENTRAL = "https://repo.maven.apache.org/maven2"
SOURCE_REPOSITORY = "https://github.com/sirKings/ondevice-ai"
POLICY_NAME, PLAN_NAME = "release-policy.json", "central-consumer-inputs.json"
SELF_PATH = "validation/consumers/prepare_central.py"
MAX_FILE_BYTES, MAX_TOTAL_BYTES, MAX_FILES = 2 * 1024 * 1024, 8 * 1024 * 1024, 64
PROJECTS = ("jvm", "android", "kmp")
WRAPPER_FILES = ("gradlew", "gradlew.bat", "gradle/wrapper/gradle-wrapper.jar", "gradle/wrapper/gradle-wrapper.properties")
SOURCES = {
    "jvm": ("src/main/kotlin/consumer/jvm/Main.kt",),
    "android": ("src/main/AndroidManifest.xml", "src/main/kotlin/consumer/android/ConsumerApplication.kt"),
    "kmp": ("src/commonMain/kotlin/consumer/shared/ConsumerWorkflow.kt",),
}
TASKS = {
    "jvm": ["run"],
    "android": ["assembleDebug", "verifyPatchedGuava"],
    "kmp": ["compileCommonMainKotlinMetadata", "compileKotlinJvm", "compileKotlinIosArm64", "compileKotlinIosSimulatorArm64"],
}
COORDINATE_COUNTS = {"jvm": 2, "android": 4, "kmp": 4}
POLICY_KEYS = {"schemaVersion", "allowedBranch", "group", "version", "primaryFingerprint", "producerWorkflow",
               "publicCertificate", "publicCertificateSha256", "repository"}
CONTROLS = {"dependenciesResolved": False, "buildExecuted": False, "networkAccess": False,
            "publicArtifactAcceptanceEstablished": False, "sdkSourceFallback": False}
require = bounds.require


def read_file(path, maximum=MAX_FILE_BYTES):
    path = bounds.safe_path(path, existing=True)
    with directories.Directory(path.parent) as parent:
        row, raw = parent.read_file(path.name, maximum, collect=True)
        parent.recheck()
    return raw, {"sizeBytes": row["sizeBytes"], "sha256": row["sha256"]}


def policy_identity(raw):
    policy = bounds.strict_json(raw)
    require(isinstance(policy, dict) and set(policy) == POLICY_KEYS and type(policy["schemaVersion"]) is int
            and policy["schemaVersion"] == 1 and policy["repository"] == "sirKings/ondevice-ai"
            and policy["allowedBranch"] == "main" and policy["producerWorkflow"] == ".github/workflows/ci.yml"
            and policy["publicCertificate"] == "validation/releases/keys/sirkings.asc",
            "invalid_consumer_release_policy")
    require(isinstance(policy["group"], str) and re.fullmatch(r"[a-z][a-z0-9]*(?:\.[a-z][a-z0-9]*)+", policy["group"])
            and isinstance(policy["version"], str)
            and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?", policy["version"])
            and not policy["version"].upper().endswith("-SNAPSHOT")
            and isinstance(policy["primaryFingerprint"], str) and re.fullmatch(r"[0-9A-F]{40}", policy["primaryFingerprint"])
            and isinstance(policy["publicCertificateSha256"], str) and re.fullmatch(r"[0-9a-f]{64}", policy["publicCertificateSha256"]),
            "invalid_consumer_release_identity")
    return policy["group"], policy["version"]


def settings(project, group):
    jvm_alias = '\n            plugin("kotlin-jvm", "org.jetbrains.kotlin.jvm").versionRef("kotlin")' if project == "jvm" else ""
    return ('''pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                maven {
                    name = "publishedOnDeviceAi"
                    url = uri("''' + CENTRAL + '''")
                }
            }
            filter { includeGroup("''' + group + '''") }
        }
        google()
        mavenCentral()
    }
    versionCatalogs {
        create("libs") {
            from(files("version-catalog.toml"))''' + jvm_alias + '''
        }
    }
}

rootProject.name = "ondevice-ai-''' + project + '''-central-consumer"
''').encode()


def validate_build(raw, project, group, version):
    text = raw.decode("utf-8")
    require(not re.search(r"\b(?:project|includeBuild|mavenLocal|flatDir|dependencySubstitution|apply)\s*\(", text)
            and not re.search(r"\b(?:repositories|buildscript)\s*\{", text)
            and "../" not in text and "maven-staging" not in text and "SNAPSHOT" not in text.upper()
            and '"dev.ondevice.ai:' not in text
            and text.count('"' + group + ':') == COORDINATE_COUNTS[project], "consumer_sdk_fallback_or_identity_mismatch")
    for coordinate in re.findall('"' + re.escape(group) + r':([^"\n]+)"', text):
        require(coordinate.endswith(":" + version) or (project == "android" and coordinate == "$adapter:$publishedSdkVersion"),
                "consumer_sdk_version_mismatch")
    if project == "android":
        require(text.count('val publishedSdkVersion = "' + version + '"') == 1
                and text.count('it.group == "' + group + '"') == 1 and "stagedSdkVersion" not in text
                and 'dependencies.add(isolated.name, "' + group + ':$adapter:$publishedSdkVersion")' in text
                and "it.version == publishedSdkVersion" in text, "consumer_guava_graph_identity_mismatch")


def build_script(raw, project, group, version):
    text = raw.decode("utf-8")
    require(text.count('"dev.ondevice.ai:') == COORDINATE_COUNTS[project], "consumer_fixture_identity_changed")
    if project == "android":
        require(text.count('val stagedSdkVersion = "0.1.0-SNAPSHOT"') == 1
                and text.count('it.group == "dev.ondevice.ai"') == 1, "consumer_fixture_guava_identity_changed")
        text = text.replace('it.group == "dev.ondevice.ai"', 'it.group == "' + group + '"')
        text = re.sub(r"\bstagedSdkVersion\b", "publishedSdkVersion", text)
        text = text.replace("staged SDK", "published SDK").replace("staged Android", "published Android").replace("Isolated staged ", "Isolated published ")
    text = text.replace('"dev.ondevice.ai:', '"' + group + ':').replace("0.1.0-SNAPSHOT", version)
    result = text.encode()
    validate_build(result, project, group, version)
    return result


def output_path(value, new):
    path, build = bounds.safe_path(value), bounds.safe_path(ROOT / "build", existing=True)
    require(path != build and path.is_relative_to(build), "consumer_output_must_be_below_build")
    require(not path.exists() if new else path.is_dir(), "consumer_output_must_be_new" if new else "consumer_output_missing")
    return path


def expected_names():
    return {POLICY_NAME, *(project + "/" + name for project in PROJECTS
                          for name in ("build.gradle.kts", "settings.gradle.kts", "version-catalog.toml",
                                       *SOURCES[project], *WRAPPER_FILES))}


@contextlib.contextmanager
def new_output(output):
    output = output_path(output, True)
    build = bounds.safe_path(ROOT / "build", existing=True)
    with directories.Directory(build) as root:
        with root.parent(output.relative_to(build).as_posix(), create=True) as (parent, leaf):
            os.mkdir(leaf, mode=0o700, dir_fd=parent)
            owned = os.stat(leaf, dir_fd=parent, follow_symlinks=False)
            parent_fd = os.dup(parent)
        try:
            with directories.Directory(output) as destination:
                yield destination
                destination.recheck()
            root.recheck()
        except BaseException:
            try:
                current = os.stat(leaf, dir_fd=parent_fd, follow_symlinks=False)
                if (current.st_dev, current.st_ino) == (owned.st_dev, owned.st_ino):
                    shutil.rmtree(leaf, dir_fd=parent_fd)
            except OSError:
                pass
            raise
        finally:
            os.close(parent_fd)


def prepare(policy_file, output):
    output = output_path(output, True)
    policy_file = bounds.safe_path(policy_file, existing=True)
    require(policy_file.is_relative_to(ROOT), "consumer_policy_must_be_in_repository")
    raw_policy, _ = read_file(policy_file)
    group, version = policy_identity(raw_policy)
    originals, copies = {}, {}

    def source(name, path=None):
        raw, row = read_file(path or ROOT / name)
        originals[name] = {"path": name, **row}
        return raw

    def copy(name, raw, origin, mode=0o600):
        require(name not in copies and len(copies) < MAX_FILES, "consumer_file_bound_exceeded")
        directories.components(name)
        copies[name] = {"raw": raw, "path": name, "sourcePath": origin, "mode": mode,
                        "sizeBytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}

    policy_path = policy_file.relative_to(ROOT).as_posix()
    copy(POLICY_NAME, source(policy_path), policy_path)
    require(copies[POLICY_NAME]["raw"] == raw_policy, "consumer_policy_changed_during_preparation")
    source(SELF_PATH, Path(__file__))
    catalog = source("gradle/libs.versions.toml")
    wrappers = {name: source(name) for name in WRAPPER_FILES}
    for project in PROJECTS:
        prefix = "validation/consumers/" + project + "/"
        origin = prefix + "build.gradle.kts"
        copy(project + "/build.gradle.kts", build_script(source(origin), project, group, version), origin)
        copy(project + "/settings.gradle.kts", settings(project, group), SELF_PATH)
        copy(project + "/version-catalog.toml", catalog, "gradle/libs.versions.toml")
        for name in SOURCES[project]:
            copy(project + "/" + name, source(prefix + name), prefix + name)
        for name, raw in wrappers.items():
            copy(project + "/" + name, raw, name, 0o700 if name == "gradlew" else 0o600)
    require(sum(row["sizeBytes"] for row in copies.values()) <= MAX_TOTAL_BYTES, "consumer_total_bound_exceeded")
    plan = {"schemaVersion": 1, "kind": "maven-central-consumer-inputs", "status": "prepared_not_executed",
            "sourceRepository": SOURCE_REPOSITORY, "sdkRepository": CENTRAL, "group": group, "version": version,
            "policySnapshot": POLICY_NAME, "projects": [{"directory": p, "tasks": TASKS[p]} for p in PROJECTS],
            "sourceBindings": [originals[name] for name in sorted(originals)],
            "files": [{k: row[k] for k in ("path", "sourcePath", "mode", "sizeBytes", "sha256")}
                      for _, row in sorted(copies.items())], "controls": dict(CONTROLS)}
    encoded = bounds.json_bytes(plan)
    require(len(encoded) <= MAX_FILE_BYTES, "consumer_plan_bound_exceeded")
    with new_output(output) as destination:
        for name, row in sorted(copies.items()):
            with destination.create_file(name) as target:
                target.write(row["raw"])
                os.fchmod(target.fileno(), row["mode"])
        with destination.create_file(PLAN_NAME) as target:
            target.write(encoded)
        for name, row in originals.items():
            _, current = read_file(Path(__file__) if name == SELF_PATH else ROOT / name)
            require(current == {k: row[k] for k in ("sizeBytes", "sha256")}, "consumer_source_changed_during_preparation")
        check(output, hashlib.sha256(encoded).hexdigest())
    return plan


def check(directory, expected_plan_sha256=None):
    directory = output_path(directory, False)
    with directories.Directory(directory) as prepared:
        before = prepared.inventory()
        _, raw = prepared.read_file(PLAN_NAME, MAX_FILE_BYTES, collect=True)
        if expected_plan_sha256 is not None:
            require(isinstance(expected_plan_sha256, str) and re.fullmatch(r"[0-9a-f]{64}", expected_plan_sha256)
                    and hashlib.sha256(raw).hexdigest() == expected_plan_sha256, "consumer_plan_digest_mismatch")
        plan = bounds.strict_json(raw)
        require(isinstance(plan, dict) and set(plan) == {"schemaVersion", "kind", "status", "sourceRepository", "sdkRepository", "group", "version", "policySnapshot", "projects", "sourceBindings", "files", "controls"}
                and raw == bounds.json_bytes(plan) and type(plan["schemaVersion"]) is int and plan["schemaVersion"] == 1
                and plan["kind"] == "maven-central-consumer-inputs" and plan["status"] == "prepared_not_executed"
                and plan["sourceRepository"] == SOURCE_REPOSITORY and plan["sdkRepository"] == CENTRAL
                and plan["policySnapshot"] == POLICY_NAME and plan["controls"] == CONTROLS
                and all(type(value) is bool for value in plan["controls"].values())
                and plan["projects"] == [{"directory": p, "tasks": TASKS[p]} for p in PROJECTS], "invalid_consumer_plan")
        rows = plan["files"]
        require(isinstance(rows, list) and 0 < len(rows) <= MAX_FILES, "invalid_consumer_file_inventory")
        for row in rows:
            require(isinstance(row, dict) and set(row) == {"path", "sourcePath", "mode", "sizeBytes", "sha256"}
                    and type(row["sizeBytes"]) is int and 0 < row["sizeBytes"] <= MAX_FILE_BYTES
                    and type(row["mode"]) is int and row["mode"] == (0o700 if row["path"].endswith("/gradlew") else 0o600)
                    and isinstance(row["sha256"], str) and re.fullmatch(r"[0-9a-f]{64}", row["sha256"]), "invalid_consumer_file_inventory")
            directories.components(row["path"])
            directories.components(row["sourcePath"])
        names = [row["path"] for row in rows]
        require(names == sorted(expected_names()) and sum(row["sizeBytes"] for row in rows) <= MAX_TOTAL_BYTES,
                "invalid_consumer_file_inventory")
        directories.assert_inventory(before, {*names, PLAN_NAME})
        sources = plan["sourceBindings"]
        require(isinstance(sources, list) and 0 < len(sources) <= MAX_FILES, "invalid_consumer_source_bindings")
        for row in sources:
            require(isinstance(row, dict) and set(row) == {"path", "sizeBytes", "sha256"}
                    and type(row["sizeBytes"]) is int and 0 < row["sizeBytes"] <= MAX_FILE_BYTES
                    and isinstance(row["sha256"], str) and re.fullmatch(r"[0-9a-f]{64}", row["sha256"]), "invalid_consumer_source_bindings")
            directories.components(row["path"])
        source_names = [row["path"] for row in sources]
        require(source_names == sorted(set(source_names)), "invalid_consumer_source_bindings")
        source_rows = {row["path"]: row for row in sources}
        contents = {}
        for row in rows:
            require(row["sourcePath"] in source_rows, "invalid_consumer_source_bindings")
            if not row["path"].endswith(("/build.gradle.kts", "/settings.gradle.kts")):
                require(all(row[key] == source_rows[row["sourcePath"]][key] for key in ("sizeBytes", "sha256")),
                        "consumer_copy_source_binding_mismatch")
            observed, data = prepared.read_file(row["path"], MAX_FILE_BYTES, collect=True)
            require(observed["sizeBytes"] == row["sizeBytes"] and observed["sha256"] == row["sha256"]
                    and stat.S_IMODE(before[row["path"]][2]) == row["mode"], "consumer_file_binding_mismatch")
            contents[row["path"]] = data
        group, version = policy_identity(contents[POLICY_NAME])
        require((group, version) == (plan["group"], plan["version"]), "consumer_policy_identity_mismatch")
        for project in PROJECTS:
            require(contents[project + "/settings.gradle.kts"] == settings(project, group), "consumer_public_repository_mismatch")
            validate_build(contents[project + "/build.gradle.kts"], project, group, version)
        require(prepared.inventory() == before, "consumer_inputs_changed_during_check")
        prepared.recheck()
    return plan


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare_parser = commands.add_parser("prepare")
    prepare_parser.add_argument("--policy", default=str(ROOT / "validation/releases/signing-policy.json"))
    prepare_parser.add_argument("--output", required=True)
    check_parser = commands.add_parser("check")
    check_parser.add_argument("--directory", required=True)
    check_parser.add_argument("--expected-plan-sha256")
    args = parser.parse_args(argv)
    try:
        plan = prepare(args.policy, args.output) if args.command == "prepare" else check(args.directory, args.expected_plan_sha256)
        result = {"status": "prepared_not_executed" if args.command == "prepare" else "prepared_inputs_checked",
                  "group": plan["group"], "version": plan["version"], "sdkRepository": CENTRAL,
                  "fileCount": len(plan["files"]), "planSha256": hashlib.sha256(bounds.json_bytes(plan)).hexdigest(),
                  "controls": plan["controls"]}
    except Exception as error:
        result = {"status": "failed", "classification": error.classification if isinstance(error, bounds.BundleError)
                  else "invalid_or_unreadable_consumer_inputs"}
        print(json.dumps(result, sort_keys=True))
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
