"""Offline archive-audit tests; authored ZIP/XML/JSON fixtures only."""

import contextlib
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import warnings
import xml.etree.ElementTree as ET
import zipfile

import audit_staging as audit


def zipped(entries):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
    return output.getvalue()


class StagingAuditTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve() / "staging"
        self.root.mkdir()
        self.sdk_license = (Path(audit.__file__).resolve().parents[2] / "LICENSE").read_bytes()
        patch = mock.patch.object(audit, "LIBRARIES", ("core",))
        patch.start()
        self.addCleanup(patch.stop)
        self.files = {}
        for artifact in audit.expected_publications():
            self.publish(artifact)

    def target(self, artifact, extension, classifier="", value="0.1.0-20261207.210000-2"):
        suffix = ("-" + classifier if classifier else "") + "." + extension
        return self.root / "dev/ondevice/ai" / artifact / "0.1.0-SNAPSHOT" / (artifact + "-" + value + suffix)

    def save(self, path, data):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
        for algorithm in ("sha256", "sha512", "sha1", "md5"):
            Path(str(path) + "." + algorithm).write_text(hashlib.new(algorithm, data).hexdigest())

    def publish(self, artifact, empty_sources=False):
        self.files[artifact] = {}
        extension = "aar" if artifact.endswith("-android") else "klib" if "-ios" in artifact else "jar"
        main_entries = {"default/manifest": b"compiler_version=2.4.21"}
        if extension != "klib":
            main_entries["META-INF/LICENSE"] = self.sdk_license
        main = (zipped({"classes.jar": zipped({"dev/ondevice/ai/core/Fixture.class": b"authored bytecode-shaped fixture",
                                                "META-INF/LICENSE": self.sdk_license})}) if extension == "aar" else zipped(main_entries))
        source = {"META-INF/MANIFEST.MF": b"Manifest-Version: 1.0\n", "META-INF/LICENSE": self.sdk_license}
        if not empty_sources:
            source["commonMain/dev/ondevice/ai/core/Fixture.kt"] = b"package dev.ondevice.ai.core\nclass Fixture\n"
        self.put(artifact, extension, "", main)
        self.put(artifact, "jar", "sources", zipped(source))
        self.put(artifact, "pom", "", self.pom(artifact, extension))
        self.put(artifact, "txt", "license", self.sdk_license)
        references = []
        for alias, (path, ext, classifier) in self.files[artifact].items():
            if ext in {"pom", "txt"}:
                continue
            data = path.read_bytes()
            references.append({"name": alias, "url": alias, "size": len(data),
                               **{algorithm: hashlib.new(algorithm, data).hexdigest() for algorithm in ("sha256", "sha512", "sha1", "md5")}})
        module = {"formatVersion": "1.1", "component": {"group": "dev.ondevice.ai", "module": "core", "version": "0.1.0-SNAPSHOT"},
                  "variants": [{"name": "fixtureApi", "files": references}]}
        if artifact != "core":
            module["component"]["url"] = "../../core/0.1.0-SNAPSHOT/core-0.1.0-SNAPSHOT.module"
        self.put(artifact, "module", "", json.dumps(module).encode())
        self.metadata(artifact)

    def put(self, artifact, extension, classifier, data):
        path = self.target(artifact, extension, classifier)
        self.save(path, data)
        alias = artifact + "-0.1.0-SNAPSHOT" + ("-" + classifier if classifier else "") + "." + extension
        self.files[artifact][alias] = (path, extension, classifier)

    def metadata(self, artifact):
        root = ET.Element("metadata")
        for key, value in (("groupId", "dev.ondevice.ai"), ("artifactId", artifact), ("version", "0.1.0-SNAPSHOT")):
            ET.SubElement(root, key).text = value
        values = ET.SubElement(ET.SubElement(root, "versioning"), "snapshotVersions")
        for _, extension, classifier in self.files[artifact].values():
            row = ET.SubElement(values, "snapshotVersion")
            ET.SubElement(row, "extension").text = extension
            if classifier:
                ET.SubElement(row, "classifier").text = classifier
            ET.SubElement(row, "value").text = "0.1.0-20261207.210000-2"
        path = self.target(artifact, "pom").parent / "maven-metadata.xml"
        path.write_bytes(ET.tostring(root))

    def pom(self, artifact, extension, extra=""):
        return (f'<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
                f'<groupId>dev.ondevice.ai</groupId><artifactId>{artifact}</artifactId><version>0.1.0-SNAPSHOT</version>'
                f'<packaging>{extension}</packaging><licenses><license><name>The Apache License, Version 2.0</name>'
                f'<url>https://www.apache.org/licenses/LICENSE-2.0.txt</url></license></licenses>{extra}</project>').encode()

    def result(self):
        return audit.audit(self.root)

    def has(self, result, classification):
        self.assertIn(classification, result["findingCounts"])

    def update_module(self, artifact, edit):
        path = self.target(artifact, "module")
        value = json.loads(path.read_bytes())
        edit(value)
        self.save(path, json.dumps(value).encode())

    def test_complete_latest_snapshots_sources_variants_and_sidecars_pass(self):
        result = self.result()
        self.assertEqual("passed", result["status"])
        self.assertEqual(5, result["selectedPublicationCount"])
        self.assertEqual(25, result["counts"]["selectedFiles"])
        self.assertEqual(100, result["counts"]["sidecarChecks"])
        self.assertEqual(5, result["counts"]["sdkLicenseSidecarsVerified"])
        self.assertEqual(8, result["counts"]["topLevelJarAarWithVerifiedSdkLicense"])
        self.assertEqual(5, len(result["sourceJars"]))
        self.assertTrue(all(row["sourceEntries"] == 1 for row in result["sourceJars"]))

    def test_metadata_selected_latest_excludes_old_failed_run_payloads(self):
        old = self.target("core", "jar", value="0.1.0-20261207.200000-1")
        self.save(old, zipped({"assets/google-services.json": b"unselected fixture"}))
        self.assertEqual("passed", self.result()["status"])

    def test_missing_latest_snapshot_fails_instead_of_using_old_file(self):
        self.target("core", "jar").unlink()
        self.save(self.target("core", "jar", value="0.1.0-20261207.200000-1"), zipped({"old.txt": b"old"}))
        self.has(self.result(), "missing_selected_snapshot_file")

    def test_sidecar_and_variant_digest_mismatch_are_distinct(self):
        Path(str(self.target("core", "jar")) + ".sha256").write_text("0" * 64)
        self.has(self.result(), "missing_or_mismatched_checksum_sidecar")
        self.save(self.target("core", "jar"), zipped({"different.txt": b"different"}))
        self.has(self.result(), "gradle_variant_digest_mismatch")

    def test_variant_url_must_resolve_to_correct_coordinate_directory(self):
        self.update_module("core-jvm", lambda module: module["component"].update(url="../../wrong/0.1.0-SNAPSHOT/core-0.1.0-SNAPSHOT.module"))
        self.has(self.result(), "unresolved_or_nonlocal_component_redirect")

    def test_credential_url_and_metadata_fields_do_not_print_their_values(self):
        userinfo = "https://" + "fixture-user:fixture-password@example.invalid/repository"
        self.save(self.target("core", "pom"), self.pom("core", "jar", "<url>" + userinfo + "</url>"))
        self.update_module("core-jvm", lambda module: module["component"].update(url=userinfo, private_key="authored-secret-field"))
        result = self.result()
        self.has(result, "nonpublic_or_credential_bearing_pom_url")
        self.has(result, "nonlocal_or_credential_bearing_gradle_metadata_url")
        self.has(result, "credential_metadata_field")
        serialized = json.dumps(result)
        self.assertNotIn("fixture-password", serialized)
        self.assertNotIn("authored-secret-field", serialized)

    def test_binary_native_ir_home_paths_are_found_without_disclosing_values(self):
        location = b"/" + b"Users/" + b"fixture-user/" + b"workspace/Fixture.kt"
        self.save(self.target("core-iosarm64", "klib"), zipped({"default/ir/strings.knt": b"\0" + location,
                                                               "default/ir_inlinable_functions/strings.knt": location}))
        result = self.result()
        self.has(result, "absolute_home_or_workspace_path")
        paths = [row for row in result["findings"] if row["classification"] == "absolute_home_or_workspace_path"]
        self.assertEqual(2, len(paths))
        self.assertNotIn("fixture-user", json.dumps(result))

    def test_nested_aar_classes_are_scanned_for_credential_headers(self):
        candidate = b"-----BEGIN " + b"PRIVATE KEY-----"
        data = zipped({"classes.jar": zipped({"fixture.txt": candidate})})
        self.save(self.target("core-android", "aar"), data)
        result = self.result()
        self.has(result, "private_key_material")
        self.assertTrue(any("classes.jar!fixture.txt" in row["path"] for row in result["findings"]))
        self.assertNotIn(candidate.decode(), json.dumps(result))

    def test_payload_names_detect_weights_firebase_configs_and_raw_reports(self):
        for name in ("assets/model.litertlm", "google-services.json", "test-results/TEST-fixture.xml"):
            self.save(self.target("core", "jar"), zipped({name: b"authored marker"}))
            self.has(self.result(), "unexpected_model_private_or_test_payload_name")

    def test_known_authored_onnx_fixtures_are_not_misclassified_as_trained_weights(self):
        source = Path(audit.__file__).resolve().parents[2] / "native-test-fixtures/onnx/tokens.onnx"
        self.save(self.target("core", "jar"), zipped({"tokens.onnx": source.read_bytes()}))
        result = self.result()
        self.assertEqual(1, result["counts"]["authoredOnnxFixtures"])
        self.assertNotIn("unexpected_model_private_or_test_payload_name", result["findingCounts"])

    def test_real_license_text_is_not_a_private_credential(self):
        source = Path(audit.__file__).resolve().parents[2] / "LICENSE"
        auditor = audit.Auditor(self.root)
        auditor.archive(zipped({"META-INF/LICENSE": source.read_bytes()}), "license-fixture.jar")
        self.assertFalse(auditor.findings)
        self.assertEqual(1, auditor.top_archives_with_license)

    def test_license_metadata_allows_only_exact_txt_license_pair(self):
        for extension, classifier in (("txt", "other"), ("txt", ""), ("jar", "license"), ("bin", "license")):
            with self.subTest(extension=extension, classifier=classifier):
                self.publish("core")
                self.put("core", extension, classifier, self.sdk_license)
                self.metadata("core")
                self.has(self.result(), "invalid_or_unbounded_maven_metadata")

    def test_license_sidecar_requires_exact_reviewed_bytes_and_bound(self):
        path = self.target("core", "txt", "license")
        self.save(path, self.sdk_license + b"changed")
        self.has(self.result(), "sdk_license_sidecar_digest_mismatch")
        self.save(path, bytes(audit.MAX_LICENSE_BYTES + 1))
        self.has(self.result(), "invalid_or_unbounded_selected_artifact")

    def test_missing_license_metadata_cannot_be_replaced_by_an_unselected_sidecar(self):
        del self.files["core"]["core-0.1.0-SNAPSHOT-license.txt"]
        self.metadata("core")
        self.has(self.result(), "publication_missing_pom_module_sources_or_license")

    def test_jar_and_nested_aar_license_copies_require_exact_sdk_license(self):
        self.save(self.target("core", "jar"), zipped({"META-INF/LICENSE": b"placeholder"}))
        self.has(self.result(), "sdk_license_archive_digest_mismatch")
        self.save(self.target("core-android", "aar"), zipped({"classes.jar": zipped({"Fixture.class": b"fixture"})}))
        self.has(self.result(), "archive_missing_verified_sdk_license")

    def test_non_source_placeholder_jar_is_rejected(self):
        self.save(self.target("core", "jar", "sources"), zipped({"README.txt": b"sources will be added later"}))
        self.has(self.result(), "source_jar_contains_no_source_files")

    def test_android_only_empty_common_sources_are_explicitly_qualified(self):
        with mock.patch.object(audit, "LIBRARIES", ("adapter-mlkit",)):
            second = self.root / "second"
            original_root, original_files = self.root, self.files
            self.root, self.files = second, {}
            try:
                self.publish("adapter-mlkit", empty_sources=True)
                self.publish("adapter-mlkit-android")
                # Component identity must use the actual module in this independent fixture.
                for artifact in self.files:
                    self.update_module(artifact, lambda module: module["component"].update(module="adapter-mlkit"))
                    self.update_module(artifact, lambda module: module["component"].pop("url", None))
                result = self.result()
                self.assertTrue(any(row["artifact"] == "adapter-mlkit" and row["intentionalEmptyCommonSources"] for row in result["sourceJars"]))
                self.assertNotIn("source_jar_contains_no_source_files", result["findingCounts"])
            finally:
                self.root, self.files = original_root, original_files

    def test_archive_byte_and_recursion_bounds_fail_closed(self):
        auditor = audit.Auditor(self.root)
        with mock.patch.object(audit, "MAX_ENTRY_BYTES", 16):
            auditor.archive(zipped({"large.txt": bytes(17)}), "bound.jar")
        self.assertTrue(any(row["classification"] == "archive_content_scan_bound_exceeded" for row in auditor.findings))
        nested = zipped({"inner.jar": zipped({"inner.jar": zipped({"inner.jar": zipped({"data.txt": b"bounded"})})})})
        auditor.archive(nested, "recursive.jar")
        self.assertTrue(any(row["classification"] == "nested_archive_scan_depth_exceeded" for row in auditor.findings))

    def test_duplicate_and_traversal_zip_entries_are_rejected_without_extraction(self):
        output = io.BytesIO()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(output, "w") as archive:
                archive.writestr("same.txt", b"first")
                archive.writestr("same.txt", b"second")
        auditor = audit.Auditor(self.root)
        auditor.archive(output.getvalue(), "duplicate.jar")
        auditor.archive(zipped({"../escape.key": b"fixture"}), "traversal.jar")
        self.assertTrue(any(row["classification"] == "invalid_or_unbounded_zip_archive" for row in auditor.findings))
        self.assertTrue(any(row["classification"] == "unsafe_archive_entry_name_or_symlink" for row in auditor.findings))
        self.assertFalse((self.root.parent / "escape.key").exists())

    def test_symlinked_selected_artifact_is_not_opened(self):
        path = self.target("core", "jar")
        path.unlink()
        path.symlink_to(self.target("core-jvm", "jar"))
        self.has(self.result(), "invalid_or_unbounded_selected_artifact")

    def test_xml_entities_and_duplicate_json_metadata_are_rejected(self):
        self.save(self.target("core", "pom"), b'<!DOCTYPE project [<!ENTITY fixture "value">]><project/>')
        self.save(self.target("core", "module"), b'{"component":{},"component":{},"variants":[]}')
        self.has(self.result(), "invalid_or_unbounded_selected_artifact")

    def test_sample_publication_is_never_inferred_from_library_allowlist(self):
        metadata = self.target("core", "pom").parent / "maven-metadata.xml"
        tree = ET.fromstring(metadata.read_bytes())
        tree.find("artifactId").text = "sample-android"
        other = self.root / "dev/ondevice/ai/sample-android/0.1.0-SNAPSHOT/maven-metadata.xml"
        other.parent.mkdir(parents=True)
        other.write_bytes(ET.tostring(tree))
        self.has(self.result(), "unexpected_publication_coordinate")

    def test_inventory_log_is_compared_with_actual_selected_publications(self):
        log = self.root.parent / "inventory.log"
        log.write_text(":core: android, iosArm64, iosSimulatorArm64, jvm, kotlinMultiplatform\n")
        result = audit.audit(self.root, log)
        self.assertNotIn("configured_inventory_differs_from_expected_libraries", result["findingCounts"])
        log.write_text(":core: kotlinMultiplatform\n")
        self.has(audit.audit(self.root, log), "configured_inventory_differs_from_expected_libraries")

    def test_cli_failures_emit_only_safe_classification(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            status = audit.main(["--repository", str(self.root), "--group", "bad/group"])
        self.assertEqual(2, status)
        self.assertNotIn(str(self.root), output.getvalue())
        self.assertEqual("failed", json.loads(output.getvalue())["status"])


if __name__ == "__main__":
    unittest.main()
