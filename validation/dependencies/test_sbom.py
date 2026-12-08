import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

import sbom


class SbomTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.external = {"id": "maven:example.library:engine:1.2.3", "kind": "external_module",
                         "group": "example.library", "name": "engine", "version": "1.2.3",
                         "pom": {"status": "UNAVAILABLE"}}
        self.project = {"id": "project::core", "kind": "project", "projectPath": ":core"}
        self.graph = {"id": ":core:androidRuntimeClasspath", "project": ":core", "target": "android",
                      "configuration": "androidRuntimeClasspath", "role": "runtime",
                      "rootComponentId": self.project["id"], "components": [self.project, self.external],
                      "edges": [{"from": self.project["id"], "to": self.external["id"], "constraint": False}],
                      "artifacts": [{"componentId": self.external["id"], "type": "aar",
                                     "sizeBytes": 4, "sha256": hashlib.sha256(b"data").hexdigest()}]}
        self.inventory = {"schemaVersion": 1, "status": "RESOLVED",
                          "coverage": [{"project": ":core", "target": "android", "role": "runtime",
                                        "configuration": "androidRuntimeClasspath", "status": "SELECTED"}],
                          "project": {"name": "ondevice-ai", "version": "0.1.0-SNAPSHOT"},
                          "graphs": [self.graph], "components": [self.external]}

    def pom(self, text):
        raw = text.encode()
        relative = "poms/" + hashlib.sha256(raw).hexdigest() + ".pom"
        path = self.root / relative
        path.parent.mkdir(exist_ok=True)
        path.write_bytes(raw)
        self.external["pom"] = {"status": "RESOLVED", "relativePath": relative,
                                "sha256": hashlib.sha256(raw).hexdigest(), "sizeBytes": len(raw)}
        return path

    def build(self):
        return sbom.build(self.inventory, self.root)

    def test_real_graph_artifact_digest_is_preserved(self):
        bom, summary, queries = self.build()
        package = next(c for c in bom["components"] if c.get("purl"))
        self.assertEqual(package["purl"], "pkg:maven/example.library/engine@1.2.3")
        self.assertEqual(package["components"][0]["hashes"][0]["content"],
                         hashlib.sha256(b"data").hexdigest())
        self.assertEqual(summary["artifactGraphInstanceCount"], 1)
        self.assertEqual(queries, [{"group": "example.library", "name": "engine", "version": "1.2.3"}])
        self.assertFalse(summary["securityComplete"])
        self.assertEqual(bom["compositions"][0]["aggregate"], "incomplete")

    def test_variants_keep_separate_dependency_graphs(self):
        other = copy.deepcopy(self.graph)
        other.update(id=":core:jvmRuntimeClasspath", configuration="jvmRuntimeClasspath", target="jvm")
        other["edges"] = []
        self.inventory["graphs"].append(other)
        self.inventory["coverage"].append({"project": ":core", "target": "jvm", "role": "runtime",
                                           "configuration": "jvmRuntimeClasspath", "status": "SELECTED"})
        bom, summary, _ = self.build()
        packages = [c for c in bom["components"] if c.get("purl")]
        self.assertEqual(len(packages), 2)
        self.assertEqual(len({c["bom-ref"] for c in packages}), 2)
        self.assertEqual(summary["externalMavenCoordinateCount"], 1)
        roots = [d for d in bom["dependencies"] if d["dependsOn"]]
        self.assertEqual(len(roots), 2)  # Suite plus Android; JVM root has no dependency edge.

    def test_constraint_does_not_become_an_installation_dependency(self):
        self.graph["edges"][0]["constraint"] = True
        bom, summary, _ = self.build()
        root = next(c for c in bom["components"] if not c.get("purl"))
        deps = next(d for d in bom["dependencies"] if d["ref"] == root["bom-ref"])
        self.assertEqual(deps["dependsOn"], [])
        self.assertEqual(summary["graphs"][0]["constraintEdgesExcludedFromDependencies"], 1)

    def test_direct_namespaced_pom_licenses_and_url(self):
        self.pom('<project xmlns="http://maven.apache.org/POM/4.0.0"><licenses><license>'
                 '<name>Apache License, Version 2.0</name>'
                 '<url>https://www.apache.org/licenses/LICENSE-2.0.txt</url>'
                 '</license></licenses></project>')
        bom, summary, _ = self.build()
        package = next(c for c in bom["components"] if c.get("purl"))
        self.assertEqual(package["licenses"][0]["license"]["name"], "Apache License, Version 2.0")
        self.assertNotIn("id", package["licenses"][0]["license"])
        self.assertFalse(summary["licenseReviewComplete"])

    def test_no_invented_parent_license_or_unavailable_pom_license(self):
        _, summary, _ = self.build()
        self.assertEqual(summary["licenseDeclarations"][0]["status"], "POM_UNAVAILABLE")
        self.pom("<project><parent><groupId>example.parent</groupId><artifactId>parent</artifactId>"
                 "<version>1</version></parent></project>")
        _, summary, _ = self.build()
        self.assertEqual(summary["licenseDeclarations"][0]["status"], "NO_DIRECT_LICENSE_DECLARATION")
        self.assertEqual(summary["licenseDeclarations"][0]["licenses"], [])

    def test_tampered_pom_cannot_supply_license(self):
        path = self.pom("<project/>")
        path.write_bytes(b"<changed/>")
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_pom_traversal_and_symlink_rejected(self):
        self.external["pom"] = {"status": "RESOLVED", "relativePath": "../escape.pom"}
        with self.assertRaises(sbom.InventoryError):
            self.build()
        path = self.pom("<project/>")
        source = self.root / "original.pom"
        path.rename(source)
        path.symlink_to(source)
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_pom_doctype_and_entity_declarations_rejected(self):
        self.pom('<!DOCTYPE project [<!ENTITY item "value">]><project/>')
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_utf16_cannot_bypass_pom_entity_rejection(self):
        path = self.pom("<project/>")
        raw = '<!DOCTYPE project [<!ENTITY item "value">]><project/>'.encode("utf-16")
        path.write_bytes(raw)
        self.external["pom"].update(sizeBytes=len(raw), sha256=hashlib.sha256(raw).hexdigest())
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_private_context_fields_cannot_be_copied_to_summary(self):
        for field, value in (("project", "/private/location"), ("target", "https://example.org/private"),
                             ("configuration", "person@example.org"), ("role", "custom")):
            graph = copy.deepcopy(self.graph)
            graph[field] = value
            self.inventory["graphs"] = [graph]
            with self.subTest(field=field), self.assertRaises(sbom.InventoryError):
                self.build()

    def test_wrong_metadata_shapes_fail_without_raw_errors(self):
        for key in ("components", "edges", "artifacts"):
            graph = copy.deepcopy(self.graph)
            graph[key] = [None]
            self.inventory["graphs"] = [graph]
            with self.subTest(key=key), self.assertRaises(sbom.InventoryError):
                self.build()

    def test_url_credentials_and_private_addresses_are_not_emitted(self):
        self.pom('<project><licenses><license><name>Declared terms</name>'
                 '<url>https://127.0.0.1/license</url></license></licenses></project>')
        bom, summary, _ = self.build()
        package = next(c for c in bom["components"] if c.get("purl"))
        self.assertNotIn("url", package["licenses"][0]["license"])
        self.assertEqual(summary["licenseDeclarations"][0]["status"], "DECLARED_WITH_GAPS")
        self.assertIsNone(sbom._safe_url("https://user:password@example.org/license"))

    def test_missing_or_inconsistent_component_fails(self):
        self.graph["components"] = [self.project]
        with self.assertRaises(sbom.InventoryError):
            self.build()
        self.graph["components"] = [self.project, dict(self.external, version="9.9")]
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_unresolved_and_empty_inventory_are_not_success(self):
        self.inventory["unresolved"] = [{"group": "example.library"}]
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_failed_partial_inventory_is_not_a_complete_sbom(self):
        self.inventory["status"] = "FAILED"
        with self.assertRaises(sbom.InventoryError):
            self.build()
        self.inventory["status"] = "RESOLVED"
        self.inventory["failures"] = [{"reason": "MISSING_CONFIGURATION"}]
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_missing_selected_configuration_is_rejected(self):
        self.inventory["coverage"].append({"project": ":core", "target": "jvm", "role": "runtime",
                                           "configuration": "jvmRuntimeClasspath", "status": "SELECTED"})
        with self.assertRaises(sbom.InventoryError):
            self.build()
        self.inventory["unresolved"] = []
        self.inventory["graphs"] = []
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_duplicate_or_dangling_graph_identity_fails(self):
        self.inventory["graphs"].append(copy.deepcopy(self.graph))
        with self.assertRaises(sbom.InventoryError):
            self.build()
        self.inventory["graphs"].pop()
        self.graph["edges"][0]["to"] = "maven:missing:dependency:1"
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_dynamic_versions_and_coordinate_mismatch_fail(self):
        for value in ("1.+", "[1,2)", "latest.release", "1/2", "latest", "release", "unspecified", "1-SNAPSHOT"):
            with self.subTest(value=value), self.assertRaises(sbom.InventoryError):
                sbom.gav(dict(self.external, version=value))
        self.external["id"] = "maven:example.library:different:1.2.3"
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_boolean_is_not_an_artifact_size(self):
        self.graph["artifacts"][0]["sizeBytes"] = True
        with self.assertRaises(sbom.InventoryError):
            self.build()

    def test_converter_is_deterministic_and_does_not_mutate_inventory(self):
        before = copy.deepcopy(self.inventory)
        first = self.build()
        self.assertEqual(first, self.build())
        self.assertEqual(self.inventory, before)

    def test_duplicate_keys_and_nonfinite_json_fail(self):
        for text in ('{"key":1,"key":2}', '{"value":NaN}'):
            path = self.root / "invalid.json"
            path.write_text(text)
            with self.subTest(text=text), self.assertRaises(sbom.InventoryError):
                sbom.load_json(path)

    def test_cli_never_overwrites_output(self):
        path = self.root / "inventory.json"
        path.write_text(json.dumps(self.inventory))
        output = self.root / "output"
        self.assertEqual(sbom.main(["--inventory", str(path), "--output", str(output)]), 0)
        previous = (output / "bom.cdx.json").read_bytes()
        self.assertEqual(sbom.main(["--inventory", str(path), "--output", str(output)]), 2)
        self.assertEqual(previous, (output / "bom.cdx.json").read_bytes())


if __name__ == "__main__":
    unittest.main()
