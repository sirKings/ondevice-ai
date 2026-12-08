#!/usr/bin/env python3
"""Convert resolved production Gradle graphs into a scoped CycloneDX 1.6 SBOM.

No network access or third-party Python package is needed for conversion.
"""

import argparse
from collections import defaultdict
import hashlib
import ipaddress
import json
from pathlib import Path, PurePosixPath
import re
import sys
from urllib.parse import quote, urlsplit
import xml.etree.ElementTree as ET

MAX_INPUT = 32 * 1024 * 1024
MAX_POM = 1024 * 1024
COORD = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,199}")
VERSION = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
SHA256 = re.compile(r"[a-f0-9]{64}")


class InventoryError(ValueError):
    """Content-free validation errors keep untrusted input out of diagnostics."""


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def digest(value):
    return hashlib.sha256(canonical(value)).hexdigest()


def _object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise InventoryError("Duplicate metadata key")
        result[key] = value
    return result


def load_json(path):
    path = Path(path)
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_INPUT:
        raise InventoryError("A bounded regular metadata file is required")
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=_object,
                      parse_constant=lambda _: (_ for _ in ()).throw(InventoryError("Nonfinite JSON")))


def gav(component):
    if not isinstance(component, dict):
        raise InventoryError("A Maven component object is required")
    values = tuple(component.get(key) for key in ("group", "name", "version"))
    if (not all(isinstance(value, str) for value in values)
            or not COORD.fullmatch(values[0]) or not COORD.fullmatch(values[1])
            or not VERSION.fullmatch(values[2])
            or values[2].lower().startswith(("latest.", "release."))
            or values[2].lower() in ("latest", "release", "unspecified")
            or "SNAPSHOT" in values[2].upper()):
        raise InventoryError("Fixed public Maven coordinates are required")
    return values


def purl(component):
    group, name, version = gav(component)
    return "pkg:maven/" + quote(group, safe="") + "/" + quote(name, safe="") + "@" + quote(version, safe="")


def _safe_url(value):
    if not isinstance(value, str) or len(value) > 2048 or any(ord(c) < 33 for c in value):
        return None
    try:
        parsed = urlsplit(value)
        if (parsed.scheme not in ("http", "https") or not parsed.hostname or parsed.username
                or parsed.password or parsed.query or parsed.fragment
                or parsed.port not in (None, 80, 443)
                or parsed.hostname == "localhost" or "." not in parsed.hostname
                or parsed.hostname.endswith((".local", ".internal"))):
            return None
        try:
            if not ipaddress.ip_address(parsed.hostname).is_global:
                return None
        except ValueError:
            pass
    except ValueError:
        return None
    return value


def licenses(component, directory):
    """Read only direct license declarations; never infer inheritance or legal clearance."""
    pom = component.get("pom", {})
    if not isinstance(pom, dict):
        raise InventoryError("POM provenance must be an object")
    if pom.get("status") != "RESOLVED":
        return [], "POM_UNAVAILABLE"
    relative = pom.get("relativePath")
    if not isinstance(relative, str):
        raise InventoryError("Resolved POM provenance is incomplete")
    parts = PurePosixPath(relative)
    if parts.is_absolute() or ".." in parts.parts or str(parts) != relative or "\\" in relative:
        raise InventoryError("POM must remain within the inventory directory")
    base = Path(directory).resolve()
    path = base / relative
    if path.is_symlink() or not path.is_file() or not path.resolve().is_relative_to(base):
        raise InventoryError("POM must be a regular local inventory file")
    if path.stat().st_size > MAX_POM:
        raise InventoryError("POM exceeds the metadata bound")
    raw = path.read_bytes()
    if (not raw or len(raw) > MAX_POM or type(pom.get("sizeBytes")) is not int
            or len(raw) != pom["sizeBytes"]
            or not SHA256.fullmatch(str(pom.get("sha256", "")))
            or hashlib.sha256(raw).hexdigest() != pom["sha256"]):
        raise InventoryError("POM bytes disagree with bounded provenance")
    try:
        text = raw.decode("utf-8-sig")
    except UnicodeError:
        raise InventoryError("Only UTF-8 POM evidence is supported") from None
    if "\x00" in text or "<!DOCTYPE" in text.upper() or "<!ENTITY" in text.upper():
        raise InventoryError("POM declarations are outside supported evidence")
    try:
        root = ET.fromstring(text)
    except ET.ParseError:
        raise InventoryError("POM is not valid XML") from None
    namespace = {"m": "http://maven.apache.org/POM/4.0.0"}
    if root.tag == "{http://maven.apache.org/POM/4.0.0}project":
        entries = root.findall("m:licenses/m:license", namespace)
        name_tag, url_tag = "m:name", "m:url"
    elif root.tag == "project":
        entries = root.findall("licenses/license")
        name_tag, url_tag = "name", "url"
    else:
        raise InventoryError("POM has an unsupported root")
    result, incomplete = [], False
    for entry in entries:
        name = (entry.findtext(name_tag, default="", namespaces=namespace) or "").strip()
        url = (entry.findtext(url_tag, default="", namespaces=namespace) or "").strip()
        if not name or len(name) > 512 or any(ord(c) < 32 for c in name):
            incomplete = True
            continue
        value = {"name": name}
        if url:
            safe = _safe_url(url)
            if safe:
                value["url"] = safe
            else:
                incomplete = True
        result.append({"license": value})
    unique = {canonical(item): item for item in result}
    values = [unique[key] for key in sorted(unique)]
    if not values:
        return [], "NO_DIRECT_LICENSE_DECLARATION"
    return values, "DECLARED_WITH_GAPS" if incomplete else "DECLARED_NOT_LEGALLY_REVIEWED"


def _text(value):
    if (not isinstance(value, str) or not value or len(value) > 512
            or any(ord(c) < 32 for c in value) or "/" in value or "\\" in value or "@" in value):
        raise InventoryError("Invalid graph identity")
    return value


def build(inventory, directory):
    if (not isinstance(inventory, dict) or inventory.get("schemaVersion") != 1
            or inventory.get("status") != "RESOLVED" or inventory.get("failures")
            or not isinstance(inventory.get("graphs"), list) or not inventory["graphs"]
            or not isinstance(inventory.get("components"), list)):
        raise InventoryError("A nonempty resolved inventory is required")
    if inventory.get("unresolved"):
        raise InventoryError("Unresolved dependencies prevent inventory conversion")
    coverage = inventory.get("coverage")
    if not isinstance(coverage, list) or not coverage:
        raise InventoryError("Explicit configuration coverage is required")
    expected_contexts = set()
    for selected in coverage:
        if not isinstance(selected, dict) or selected.get("status") != "SELECTED":
            raise InventoryError("Configuration coverage is incomplete")
        context = tuple(_text(selected.get(k)) for k in ("project", "target", "role", "configuration"))
        if context in expected_contexts:
            raise InventoryError("Configuration coverage is duplicated")
        expected_contexts.add(context)
    project = inventory.get("project", {})
    if not isinstance(project, dict):
        raise InventoryError("Project metadata must be an object")
    project_name, project_version = _text(project.get("name")), _text(project.get("version"))
    external, license_values, license_status = {}, {}, {}
    for component in inventory["components"]:
        group, name, version = gav(component)
        identity = "maven:" + ":".join((group, name, version))
        if component.get("id") != identity or identity in external:
            raise InventoryError("Duplicate or inconsistent external component")
        external[identity] = component
        license_values[identity], license_status[identity] = licenses(component, directory)
    if not external:
        raise InventoryError("An external production dependency set is required")
    product_ref = "urn:ondevice-ai:suite:" + digest({"name": project_name, "version": project_version})
    result_components, result_dependencies, roots = [], [], []
    graph_ids, contexts, seen_external, license_uses = set(), set(), set(), defaultdict(set)
    graph_summary = []
    for graph in inventory["graphs"]:
        if not isinstance(graph, dict):
            raise InventoryError("Graph must be an object")
        graph_id = _text(graph.get("id"))
        project_path = _text(graph.get("project"))
        target, role = _text(graph.get("target")), _text(graph.get("role"))
        configuration = _text(graph.get("configuration"))
        if (not re.fullmatch(r":[A-Za-z0-9_-]+", project_path)
                or target not in ("common", "android", "jvm", "iosArm64", "iosSimulatorArm64")
                or role not in ("compile", "runtime", "metadata_compile_fallback", "native_compile_fallback")
                or not re.fullmatch(r"[A-Za-z][A-Za-z0-9]*", configuration)):
            raise InventoryError("Unsupported production graph context")
        context = (project_path, target, role, configuration)
        if context in contexts:
            raise InventoryError("Configuration graphs are duplicated")
        contexts.add(context)
        if graph_id in graph_ids:
            raise InventoryError("Duplicate graph")
        graph_ids.add(graph_id)
        graph_key = digest(graph_id)
        nodes = graph.get("components")
        edges, artifacts = graph.get("edges"), graph.get("artifacts")
        if (not isinstance(nodes, list) or not nodes or not isinstance(edges, list)
                or not isinstance(artifacts, list)):
            raise InventoryError("Graph records are incomplete")
        refs, node_values = {}, {}
        for node in nodes:
            if not isinstance(node, dict):
                raise InventoryError("Graph component must be an object")
            identity = _text(node.get("id"))
            if identity in refs:
                raise InventoryError("Duplicate graph component")
            ref = "urn:ondevice-ai:graph:" + graph_key + ":" + digest(identity)
            refs[identity] = ref
            value = {"type": "library", "bom-ref": ref, "properties": [
                {"name": "dev.ondevice.ai:graph", "value": graph_id},
                {"name": "dev.ondevice.ai:role", "value": role},
            ]}
            if node.get("kind") in ("external", "external_module"):
                if identity not in external or gav(node) != gav(external[identity]):
                    raise InventoryError("Graph component differs from external inventory")
                group, name, version = gav(node)
                value.update(group=group, name=name, version=version, purl=purl(node))
                if license_values[identity]:
                    value["licenses"] = license_values[identity]
                value["properties"].append({"name": "dev.ondevice.ai:pom-license-status",
                                            "value": license_status[identity]})
                license_uses[identity].add(graph_id)
                seen_external.add(identity)
            elif node.get("kind") == "project":
                path = _text(node.get("projectPath"))
                if not re.fullmatch(r":[A-Za-z0-9_-]+", path):
                    raise InventoryError("Only explicit SDK project paths are supported")
                value.update(name=path[1:], version=project_version)
                value["licenses"] = [{"license": {"id": "Apache-2.0"}}]
            else:
                raise InventoryError("Unsupported component kind")
            node_values[identity] = value
        root = graph.get("rootComponentId")
        if root not in refs:
            raise InventoryError("Graph root is missing")
        roots.append(refs[root])
        dependencies = {identity: set() for identity in refs}
        for edge in edges:
            if not isinstance(edge, dict):
                raise InventoryError("Dependency edge must be an object")
            if edge.get("from") not in refs or edge.get("to") not in refs or type(edge.get("constraint")) is not bool:
                raise InventoryError("Graph has dangling or incomplete dependency edges")
            if not edge["constraint"]:
                dependencies[edge["from"]].add(refs[edge["to"]])
        artifact_keys = set()
        for artifact in artifacts:
            if not isinstance(artifact, dict):
                raise InventoryError("Artifact provenance must be an object")
            identity, sha = artifact.get("componentId"), artifact.get("sha256")
            size = artifact.get("sizeBytes")
            if (identity not in refs or not isinstance(sha, str) or not SHA256.fullmatch(sha)
                    or type(size) is not int or size < 0):
                raise InventoryError("Artifact has invalid provenance")
            artifact_type = _text(artifact.get("type"))
            key = (identity, sha, artifact_type)
            if key in artifact_keys:
                continue
            artifact_keys.add(key)
            value = {"type": "file", "bom-ref": refs[identity] + ":artifact:" + digest(key),
                     "name": artifact_type + "-" + sha[:16],
                     "hashes": [{"alg": "SHA-256", "content": sha}],
                     "properties": [{"name": "dev.ondevice.ai:artifact-type", "value": artifact_type},
                                    {"name": "dev.ondevice.ai:size-bytes", "value": str(size)}]}
            node_values[identity].setdefault("components", []).append(value)
        for identity in sorted(refs):
            value = node_values[identity]
            if "components" in value:
                value["components"].sort(key=lambda item: item["bom-ref"])
            result_components.append(value)
            result_dependencies.append({"ref": refs[identity], "dependsOn": sorted(dependencies[identity])})
        graph_summary.append({"id": graph_id, "project": project_path,
                              "target": target, "configuration": configuration,
                              "role": role, "componentCount": len(refs),
                              "artifactCount": len(artifact_keys),
                              "constraintEdgesExcludedFromDependencies": sum(edge["constraint"] for edge in edges)})
    if seen_external != set(external):
        raise InventoryError("External inventory contains unrepresented components")
    if contexts != expected_contexts:
        raise InventoryError("Resolved graphs disagree with selected configuration coverage")
    result_dependencies.append({"ref": product_ref, "dependsOn": sorted(roots)})
    bom = {"$schema": "http://cyclonedx.org/schema/bom-1.6.schema.json", "bomFormat": "CycloneDX",
           "specVersion": "1.6", "version": 1,
           "metadata": {"lifecycles": [{"phase": "pre-build"}],
                        "component": {"type": "framework", "bom-ref": product_ref,
                                      "name": project_name, "version": project_version},
                        "properties": [
                            {"name": "dev.ondevice.ai:scope", "value": "Selected resolved production Gradle configurations; graph instances remain distinct."},
                            {"name": "dev.ondevice.ai:exclusions", "value": "Build tools, tests, samples, OS frameworks, optional downloaded models, and native binaries bundled inside external artifacts."},
                            {"name": "dev.ondevice.ai:inventory-sha256", "value": digest(inventory)},
                        ]},
           "components": sorted(result_components, key=lambda item: item["bom-ref"]),
           "dependencies": sorted(result_dependencies, key=lambda item: item["ref"]),
           "compositions": [{"aggregate": "incomplete", "assemblies": [product_ref]}]}
    summary = {"schemaVersion": 1, "status": "generated_scoped_inventory", "securityComplete": False,
               "inventoryCanonicalSha256": digest(inventory), "sbomCanonicalSha256": digest(bom),
               "graphCount": len(graph_ids), "externalMavenCoordinateCount": len(external),
               "componentGraphInstanceCount": len(result_components),
               "artifactGraphInstanceCount": sum(item["artifactCount"] for item in graph_summary),
               "graphs": sorted(graph_summary, key=lambda item: item["id"]),
               "licenseDeclarations": [
                   {"id": identity, "purl": purl(external[identity]),
                    "status": license_status[identity], "licenses": license_values[identity],
                    "graphs": sorted(license_uses[identity]),
                    "pomSha256": external[identity].get("pom", {}).get("sha256")}
                   for identity in sorted(external)],
               "licenseReviewComplete": False, "transitiveNativeComponentsAssessed": False,
               "dependencyLockingEnabled": False, "gradleVerificationEnabled": False}
    queries = [{"group": item["group"], "name": item["name"], "version": item["version"]}
               for _, item in sorted(external.items())]
    return bom, summary, queries


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path, help="A new output directory")
    args = parser.parse_args(argv)
    try:
        inventory = load_json(args.inventory)
        bom, summary, queries = build(inventory, args.inventory.parent)
        args.output.mkdir(parents=True, exist_ok=False)
        for name, value in (("bom.cdx.json", bom), ("summary.json", summary),
                            ("maven-components.json", queries)):
            (args.output / name).write_text(json.dumps(value, indent=2, sort_keys=True, allow_nan=False) + "\n")
        print("Generated scoped CycloneDX inventory; license and security review remain separate")
        return 0
    except (OSError, ValueError, TypeError, KeyError):
        print("Dependency inventory conversion failed; no raw metadata was printed", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
