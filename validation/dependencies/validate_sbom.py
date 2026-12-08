#!/usr/bin/env python3
"""Validate an SBOM using pinned official schemas and an isolated validator environment.

This command performs no network access. See README.md for tool/schema preparation.
"""

import argparse
import hashlib
import importlib.metadata
import json
from pathlib import Path
import sys

from sbom import InventoryError, load_json

HERE = Path(__file__).resolve().parent


def validate(bom, schema_directory):
    from jsonschema import Draft7Validator, FormatChecker
    from referencing import Registry, Resource

    tools = load_json(HERE / "schema-tools.lock.json")
    for item in tools["files"]:
        if importlib.metadata.version(item["name"]) != item["version"]:
            raise InventoryError("Validator package version differs from its lock")
    lock = load_json(HERE / "schema.lock.json")
    resources, schemas = [], {}
    for item in lock["files"]:
        path = Path(schema_directory) / item["name"]
        if path.is_symlink() or not path.is_file() or path.stat().st_size != item["sizeBytes"]:
            raise InventoryError("Pinned schema input is missing or changed")
        raw = path.read_bytes()
        if hashlib.sha256(raw).hexdigest() != item["sha256"]:
            raise InventoryError("Pinned schema digest differs")
        if item["name"].endswith(".json"):
            schema = json.loads(raw)
            schemas[item["name"]] = schema
            resource = Resource.from_contents(schema)
            identity = schema.get("$id", schema.get("id"))
            if identity:
                resources.append((identity, resource))
                if identity.startswith("http://"):
                    resources.append(("https://" + identity.removeprefix("http://"), resource))
    registry = Registry().with_resources(resources)
    schema = schemas["bom-1.6.schema.json"]
    Draft7Validator.check_schema(schema)
    validator = Draft7Validator(schema, registry=registry, format_checker=FormatChecker())
    errors = list(validator.iter_errors(bom))
    report = {"schemaVersion": 1, "status": "failed" if errors else "passed",
              "standard": "CycloneDX", "specVersion": "1.6",
              "officialSchemaSha256": next(item["sha256"] for item in lock["files"]
                                           if item["name"] == "bom-1.6.schema.json"),
              "validatorVersion": importlib.metadata.version("jsonschema"),
              "schemaErrorCount": len(errors), "semanticErrors": [],
              "componentReferenceCount": 0, "networkUsed": False,
              "scope": "Official Draft-7 schema plus unique component and closed dependency references; available format checkers only."}
    if errors:
        return report
    refs = []

    def components(items):
        for item in items:
            if "bom-ref" in item:
                refs.append(item["bom-ref"])
            components(item.get("components", []))

    components([bom.get("metadata", {}).get("component", {})])
    components(bom.get("components", []))
    semantic = []
    if len(refs) != len(set(refs)):
        semantic.append("DUPLICATE_COMPONENT_REFERENCE")
    available = set(refs)
    dependency_refs = set()
    for item in bom.get("dependencies", []):
        ref = item.get("ref")
        if ref in dependency_refs:
            semantic.append("DUPLICATE_DEPENDENCY_REFERENCE")
        dependency_refs.add(ref)
        if ref not in available or any(child not in available for child in item.get("dependsOn", [])):
            semantic.append("DANGLING_DEPENDENCY_REFERENCE")
    report.update(status="failed" if semantic else "passed", semanticErrors=sorted(set(semantic)),
                  componentReferenceCount=len(refs))
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bom", required=True, type=Path)
    parser.add_argument("--schema-directory", default=HERE / "build/schema", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args(argv)
    try:
        bom = load_json(args.bom)
        report = validate(bom, args.schema_directory)
        report["sbomFileSha256"] = hashlib.sha256(args.bom.read_bytes()).hexdigest()
        with args.output.open("x", encoding="utf-8") as destination:
            json.dump(report, destination, indent=2, allow_nan=False)
            destination.write("\n")
        print("Saved offline CycloneDX schema validation result")
        return 0 if report["status"] == "passed" else 1
    except (OSError, ValueError, KeyError, TypeError, ImportError, importlib.metadata.PackageNotFoundError):
        print("SBOM validation could not complete; no raw metadata was printed", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
