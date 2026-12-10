"""Offline runtime attribution boundaries using real retained texts and authored graphs."""

import copy
import importlib.util
import json
from pathlib import Path
import shutil
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location("runtime_notices", Path(__file__).with_name("runtime.py"))
runtime = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runtime)
ROOT = Path(__file__).resolve().parents[2]


class RuntimeNoticesTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.repo = self.root / "repo"
        shutil.copytree(ROOT / runtime.SOURCE, self.repo / runtime.SOURCE)
        (self.repo / "gradle").mkdir()
        shutil.copyfile(ROOT / "gradle/libs.versions.toml", self.repo / "gradle/libs.versions.toml")
        self.manifest_path = self.repo / runtime.SOURCE / "manifest.json"
        self.manifest = json.loads(self.manifest_path.read_text())
        self.inventory = self.root / "inventory.json"
        graphs = []
        for source in self.manifest["graphSnapshot"]["graphs"]:
            graph = {key: copy.deepcopy(source[key]) for key in ("configuration", "target", "artifacts")}
            graph["project"] = ":apple-bindings"
            graph["components"] = []
            for coordinate in source["externalCoordinates"]:
                group, name, version = coordinate.split(":")
                graph["components"].append({"kind": "external_module", "group": group, "name": name, "version": version})
            graphs.append(graph)
        self.inventory.write_text(json.dumps({"failures": [], "graphs": graphs}))
        self.klibs = []
        for record in self.manifest["graphSnapshot"]["aggregateKlibManifests"]:
            target = {"iosArm64": "ios_arm64", "iosSimulatorArm64": "ios_simulator_arm64"}[record["target"]]
            path = self.root / (target + ".manifest")
            dependencies = record["externalDependencies"] + ["io.github.sirkings.ondeviceai:core"]
            path.write_text("compiler_version=" + record["compilerVersion"] + "\nnative_targets=" + target +
                            "\ndepends=" + " ".join(value.replace(":", "\\:") for value in dependencies) + "\n")
            self.klibs.append(path)
        self.output = self.root / "collected"

    def save_manifest(self):
        self.manifest_path.write_text(json.dumps(self.manifest))

    def collect(self):
        return runtime.collect(self.inventory, self.klibs, self.output, self.repo)

    def test_exact_original_records_and_deduplicated_resources(self):
        resources = runtime.resource_plan(self.repo)
        self.assertEqual(len(self.manifest["records"]), 21)
        self.assertEqual(len(resources), 19)
        for record in self.manifest["records"]:
            original = (self.repo / runtime.SOURCE / record["path"]).read_bytes()
            self.assertEqual(resources[record["objectPath"]], original)
        self.assertNotIn(b"Kotlin Compiler\n", resources["index.md"])
        self.assertIn(b"not an assertion", resources["index.md"])

    def test_graph_and_both_klib_inputs_collected_then_verified(self):
        receipt = self.collect()
        self.assertTrue(receipt["graphVerified"])
        self.assertEqual({item["target"] for item in receipt["inputs"]["aggregateKlibManifests"]},
                         {"iosArm64", "iosSimulatorArm64"})
        self.assertEqual(runtime.verify_bundle(self.output, self.repo), runtime.resource_plan(self.repo))

    def test_changed_original_text_rejected(self):
        path = self.repo / runtime.SOURCE / self.manifest["records"][0]["path"]
        path.write_bytes(path.read_bytes() + b"changed\n")
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "original text changed"):
            runtime.resource_plan(self.repo)

    def test_original_line_endings_are_not_normalized(self):
        record = self.manifest["records"][0]
        path = self.repo / runtime.SOURCE / record["path"]
        raw = path.read_bytes().replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")
        path.write_bytes(raw)
        record["sha256"] = runtime.digest(raw)
        record["sizeBytes"] = len(raw)
        record["objectPath"] = "objects/" + record["sha256"] + ".txt"
        self.save_manifest()
        self.assertEqual(runtime.resource_plan(self.repo)[record["objectPath"]], raw)

    def test_unlisted_original_and_duplicate_record_rejected(self):
        extra = self.repo / runtime.SOURCE / "extra.txt"
        extra.write_bytes(b"unreviewed")
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "unexpected runtime source file"):
            runtime.resource_plan(self.repo)
        extra.unlink()
        self.manifest["records"].append(copy.deepcopy(self.manifest["records"][0]))
        self.save_manifest()
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "duplicate runtime source path"):
            runtime.resource_plan(self.repo)

    def test_unsafe_source_or_object_path_rejected(self):
        for field, value in [("path", "../escape.txt"), ("objectPath", "objects/../../escape.txt")]:
            with self.subTest(field=field):
                original = self.manifest["records"][0][field]
                self.manifest["records"][0][field] = value
                self.save_manifest()
                with self.assertRaises(runtime.RuntimeNoticeError):
                    runtime.resource_plan(self.repo)
                self.manifest["records"][0][field] = original

    def test_symlinked_original_is_not_read(self):
        path = self.repo / runtime.SOURCE / self.manifest["records"][0]["path"]
        outside = self.root / "outside.txt"
        outside.write_bytes(path.read_bytes())
        path.unlink()
        path.symlink_to(outside)
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "symlink"):
            runtime.resource_plan(self.repo)

    def test_catalog_version_drift_rejected(self):
        path = self.repo / "gradle/libs.versions.toml"
        path.write_text(path.read_text().replace('kotlin = "2.4.21"', 'kotlin = "2.4.22"'))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "version changed"):
            runtime.resource_plan(self.repo)

    def test_unknown_or_missing_native_dependency_graph_rejected(self):
        original = json.loads(self.inventory.read_text())
        changed = copy.deepcopy(original)
        changed["graphs"][0]["components"].append({"kind": "external_module", "group": "new", "name": "library", "version": "1"})
        self.inventory.write_text(json.dumps(changed))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "dependency graph changed"):
            self.collect()
        original["graphs"].pop()
        self.inventory.write_text(json.dumps(original))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "missing runtime native graphs"):
            self.collect()

    def test_changed_resolved_klib_bytes_rejected(self):
        value = json.loads(self.inventory.read_text())
        value["graphs"][0]["artifacts"][0]["sha256"] = "0" * 64
        self.inventory.write_text(json.dumps(value))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "dependency graph changed"):
            self.collect()

    def test_klib_new_external_dependency_or_duplicate_target_rejected(self):
        path = self.klibs[0]
        original = path.read_text()
        path.write_text(original.replace("depends=", "depends=unreviewed:new-library "))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "aggregate runtime dependency changed"):
            self.collect()
        path.write_text(original)
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "duplicate aggregate target"):
            runtime.collect(self.inventory, [path, path], self.output, self.repo)

    def test_changed_bundle_object_and_unexpected_file_rejected(self):
        self.collect()
        obj = self.output / self.manifest["records"][0]["objectPath"]
        original = obj.read_bytes()
        obj.write_bytes(b"tampered")
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "bundle bytes changed"):
            runtime.verify_bundle(self.output, self.repo)
        obj.write_bytes(original)
        (self.output / "unexpected.bin").write_bytes(b"unexpected")
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "unexpected runtime bundle file"):
            runtime.verify_bundle(self.output, self.repo)

    def test_missing_input_receipt_or_forged_resource_binding_rejected(self):
        self.collect()
        p = self.output / "receipt.json"
        original = json.loads(p.read_text())
        bad = copy.deepcopy(original)
        bad["resources"][0]["sha256"] = "0" * 64
        p.write_text(json.dumps(bad))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "receipt mismatch"):
            runtime.verify_bundle(self.output, self.repo)
        original["inputs"]["aggregateKlibManifests"] = []
        p.write_text(json.dumps(original))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "coverage missing"):
            runtime.verify_bundle(self.output, self.repo)

    def test_output_is_never_overwritten_and_parent_symlink_rejected(self):
        self.output.mkdir()
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "output must be new"):
            self.collect()
        link = self.root / "link"
        link.symlink_to(self.root, target_is_directory=True)
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "symlink"):
            runtime.collect(self.inventory, self.klibs, link / "other", self.repo)

    def test_duplicate_json_fields_and_size_bounds_rejected(self):
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "duplicate runtime JSON"):
            runtime.json_value(b'{"schemaVersion":1,"schemaVersion":2}')
        path = self.root / "large.txt"
        path.write_bytes(b"x" * (runtime.MAX_TEXT + 1))
        with self.assertRaisesRegex(runtime.RuntimeNoticeError, "exceeds bound"):
            runtime.read(path)


if __name__ == "__main__":
    unittest.main()
