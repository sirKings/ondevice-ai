#!/usr/bin/env python3
"""Retain exact runtime terms and bind them to the selected native input graph.

Offline only: no SDK execution, dependency resolution, downloads or publication.
Resolved-input coverage is not an assertion about every optimized native symbol.
"""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import sys
import tomllib


REPO = Path(__file__).resolve().parents[2]
SOURCE = Path("validation/notices/runtime")
MAX_TEXT = 256 * 1024
MAX_JSON = 8 * 1024 * 1024
MAX_RECORDS = 64
CONFIGURATIONS = {"iosArm64CompileKlibraries", "iosSimulatorArm64CompileKlibraries"}


class RuntimeNoticeError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise RuntimeNoticeError(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":")).encode()


def relative_path(value):
    require(isinstance(value, str) and 0 < len(value) <= 256, "invalid runtime path")
    path = PurePosixPath(value)
    require(not path.is_absolute() and str(path) == value and
            all(part not in {"", ".", ".."} for part in value.split("/")) and
            re.fullmatch(r"[A-Za-z0-9_./-]+", value), "unsafe runtime path")
    return path


def no_links(path):
    path = Path(path).absolute()
    require(not path.is_symlink() and not any(parent.is_symlink() for parent in path.parents),
            "runtime path has a symlink")


def read(path, maximum=MAX_TEXT):
    path = Path(path)
    no_links(path)
    require(path.is_file() and stat.S_ISREG(path.stat().st_mode), "runtime input is not regular")
    require(path.stat().st_size <= maximum, "runtime input exceeds bound")
    with path.open("rb") as handle:
        data = handle.read(maximum + 1)
    require(0 < len(data) <= maximum and b"\0" not in data, "invalid runtime text")
    try:
        data.decode("utf-8")
    except UnicodeDecodeError as error:
        raise RuntimeNoticeError("runtime text is not UTF-8") from error
    return data


def json_value(data):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "duplicate runtime JSON field")
            result[key] = value
        return result
    try:
        return json.loads(data, object_pairs_hook=unique)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise RuntimeNoticeError("invalid runtime JSON") from error


def index_text(manifest):
    lines = ["# Kotlin and native runtime notices", "", manifest["scope"], "",
             "Original texts are preserved below. Repeated links can share identical bytes.",
             "The source attribution index includes compiler/test data for context; those sections",
             "are not an assertion that compiler or test dependencies ship in this package.", ""]
    for component in manifest["components"]:
        lines += ["## " + component["id"] + " " + component["version"], ""]
        for record in manifest["records"]:
            if record["componentId"] == component["id"]:
                lines += ["- [" + record["path"].rsplit("/", 1)[-1] + "](" + record["objectPath"] +
                          ") — " + record["role"] + ". " + record["applicability"]]
        lines.append("")
    lines += ["## Scope", ""] + ["- " + note for note in manifest["limitations"]]
    return ("\n".join(lines) + "\n").encode()


def source_manifest(repo=REPO):
    repo = Path(repo)
    data = read(repo / SOURCE / "manifest.json")
    manifest = json_value(data)
    require(isinstance(manifest, dict) and type(manifest.get("schemaVersion")) is int and manifest.get("schemaVersion") == 1 and
            manifest.get("kind") == "kotlin_native_runtime_attribution", "unsupported runtime manifest")
    records = manifest.get("records")
    require(isinstance(records, list) and 0 < len(records) <= MAX_RECORDS, "invalid runtime record count")
    try:
        versions = tomllib.loads(read(repo / "gradle/libs.versions.toml").decode())["versions"]
    except (KeyError, tomllib.TOMLDecodeError) as error:
        raise RuntimeNoticeError("invalid runtime catalog") from error
    require(all(versions.get(key) == value for key, value in manifest["catalogVersions"].items()),
            "runtime dependency version changed")
    require(manifest.get("controls") == {"legalClearance": False, "completeBinarySourceAttestation": False,
                                        "publicationAuthorizedByThisBundle": False}, "invalid runtime scope controls")
    components = manifest.get("components")
    require(isinstance(components, list) and components and
            len({c["id"] for c in components}) == len(components), "invalid runtime component set")
    component_versions = {c["id"]: c["version"] for c in components}
    paths = set()
    for record in records:
        require(isinstance(record, dict), "invalid runtime record")
        path = relative_path(record["path"])
        require(str(path).startswith("licenses/") and str(path) not in paths, "duplicate runtime source path")
        paths.add(str(path))
        require(component_versions.get(record["componentId"]) == record["version"], "runtime component version mismatch")
        require(type(record["sizeBytes"]) is int and 0 < record["sizeBytes"] <= MAX_TEXT and
                re.fullmatch(r"[0-9a-f]{64}", record["sha256"]), "invalid runtime text binding")
        object_path = relative_path(record["objectPath"])
        require(re.fullmatch(r"objects/" + record["sha256"] + r"\.(txt|md)", str(object_path)),
                "invalid runtime object path")
        require(re.fullmatch(r"[0-9a-f]{40}", record["sourceCommit"]) and
                record["sourceUrl"].startswith("https://") and
                not any(c in record["sourceUrl"] for c in "\n\r<>\""), "invalid runtime origin")
        original = read(repo / SOURCE / path)
        require(len(original) == record["sizeBytes"] and digest(original) == record["sha256"],
                "runtime original text changed")
    actual = set()
    for path in (repo / SOURCE).rglob("*"):
        no_links(path)
        if path.is_file():
            actual.add(path.relative_to(repo / SOURCE).as_posix())
    require(actual == paths | {"manifest.json"}, "unexpected runtime source file")
    return manifest, data


def resource_plan(repo=REPO):
    manifest, data = source_manifest(repo)
    result = {"manifest.json": data, "index.md": index_text(manifest)}
    for record in manifest["records"]:
        original = read(Path(repo) / SOURCE / record["path"])
        previous = result.setdefault(record["objectPath"], original)
        require(previous == original, "conflicting runtime object")
    return result


def graph_projection(inventory):
    require(isinstance(inventory, dict) and not inventory.get("failures"), "incomplete runtime inventory")
    selected = [g for g in inventory.get("graphs", []) if g.get("project") == ":apple-bindings" and
                g.get("configuration") in CONFIGURATIONS]
    require(len(selected) == 2 and {g["configuration"] for g in selected} == CONFIGURATIONS,
            "missing runtime native graphs")
    result = []
    for graph in selected:
        coordinates = sorted({c["group"] + ":" + c["name"] + ":" + c["version"]
                              for c in graph["components"] if c["kind"] == "external_module"})
        artifacts = sorted([{key: artifact[key] for key in ("componentId", "sha256", "sizeBytes", "type")}
                            for artifact in graph["artifacts"]], key=lambda a: (a["componentId"], a["sha256"]))
        result.append({"configuration": graph["configuration"], "target": graph["target"],
                       "externalCoordinates": coordinates, "artifacts": artifacts})
    return sorted(result, key=lambda g: g["configuration"])


def verify_inputs(inventory, klib_manifests, repo=REPO):
    manifest, _ = source_manifest(repo)
    inventory_bytes = read(inventory, MAX_JSON)
    require(graph_projection(json_value(inventory_bytes)) == manifest["graphSnapshot"]["graphs"],
            "runtime resolved dependency graph changed")
    expected = {record["target"]: record for record in manifest["graphSnapshot"]["aggregateKlibManifests"]}
    require(len(klib_manifests) == 2, "require both aggregate KLIB manifests")
    observed = []
    for path in klib_manifests:
        data = read(path)
        fields = dict(line.split("=", 1) for line in data.decode().splitlines() if "=" in line)
        native = fields.get("native_targets")
        target = {"ios_arm64": "iosArm64", "ios_simulator_arm64": "iosSimulatorArm64"}.get(native)
        require(target in expected, "unexpected aggregate native target")
        dependencies = fields.get("depends", "").replace("\\:", ":").split()
        external = sorted(name for name in dependencies if name == "stdlib" or
                          not name.startswith(("io.github.sirkings.ondeviceai:", "dev.ondevice.ai:")))
        require(fields.get("compiler_version") == expected[target]["compilerVersion"] and
                external == expected[target]["externalDependencies"], "aggregate runtime dependency changed")
        require(target not in {record["target"] for record in observed}, "duplicate aggregate target")
        observed.append({"target": target, "sha256": digest(data), "sizeBytes": len(data)})
    return {"inventorySha256": digest(inventory_bytes), "nativeGraphs": 2,
            "aggregateKlibManifests": sorted(observed, key=lambda r: r["target"])}


def collect(inventory, klib_manifests, output, repo=REPO):
    resources = resource_plan(repo)
    inputs = verify_inputs(inventory, klib_manifests, repo)
    output = Path(output)
    no_links(output)
    require(not output.exists() and output.parent.is_dir(), "runtime output must be new with existing parent")
    output.mkdir(mode=0o700)
    bindings = []
    for name, data in sorted(resources.items()):
        destination = output / relative_path(name)
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(data)
        bindings.append({"path": name, "sizeBytes": len(data), "sha256": digest(data)})
    receipt = {"schemaVersion": 1, "kind": "verified_runtime_notice_inputs", "status": "passed",
               "graphVerified": True, "inputs": inputs, "resources": bindings,
               "resourceSetSha256": digest(canonical(bindings)),
               "scope": "Exact original text retention and selected resolved native inputs, not per-symbol or legal attestation."}
    (output / "receipt.json").write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n")
    return receipt


def verify_bundle(directory, repo=REPO):
    resources = resource_plan(repo)
    directory = Path(directory)
    no_links(directory)
    receipt = json_value(read(directory / "receipt.json"))
    bindings = [{"path": name, "sizeBytes": len(data), "sha256": digest(data)} for name, data in sorted(resources.items())]
    require(type(receipt.get("schemaVersion")) is int and receipt.get("schemaVersion") == 1 and receipt.get("kind") == "verified_runtime_notice_inputs" and
            receipt.get("status") == "passed" and receipt.get("graphVerified") is True and
            receipt.get("resources") == bindings and receipt.get("resourceSetSha256") == digest(canonical(bindings)),
            "runtime notice receipt mismatch")
    inputs = receipt.get("inputs", {})
    manifests = inputs.get("aggregateKlibManifests", [])
    require(type(inputs.get("nativeGraphs")) is int and inputs.get("nativeGraphs") == 2 and
            len(manifests) == 2 and {record.get("target") for record in manifests} == {"iosArm64", "iosSimulatorArm64"} and
            re.fullmatch(r"[0-9a-f]{64}", inputs.get("inventorySha256", "")) and
            all(re.fullmatch(r"[0-9a-f]{64}", record.get("sha256", "")) and
                type(record.get("sizeBytes")) is int and 0 < record["sizeBytes"] <= MAX_TEXT for record in manifests),
            "runtime notice input coverage missing")
    actual = set()
    for path in directory.rglob("*"):
        no_links(path)
        require(path.is_file() or path.is_dir(), "runtime bundle special file")
        if path.is_file():
            actual.add(path.relative_to(directory).as_posix())
    require(actual == set(resources) | {"receipt.json"}, "unexpected runtime bundle file")
    for name, data in resources.items():
        require(read(directory / name) == data, "runtime bundle bytes changed")
    return resources


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--klib-manifest", type=Path, action="append", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        result = collect(args.inventory, args.klib_manifest, args.output)
    except (OSError, ValueError, KeyError, TypeError) as error:
        print("Runtime notice collection failed: " + str(error), file=sys.stderr)
        return 2
    print(json.dumps({"status": result["status"], "resourceCount": len(result["resources"]),
                      "resourceSetSha256": result["resourceSetSha256"]}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
