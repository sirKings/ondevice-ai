"""Offline archive-audit tests; authored ZIP/XML/JSON fixtures only."""

import contextlib
import hashlib
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest
from unittest import mock
import warnings
import xml.etree.ElementTree as ET
import zipfile

import audit_staging as audit


def zipped(entries, compression=zipfile.ZIP_DEFLATED):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", compression=compression) as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
    return output.getvalue()


def documentation_pages(module="core", namespace="dev.ondevice.ai.core", declaration="InferenceProvider"):
    # Small authored equivalents of Dokka module/declaration pages. Scripts and
    # navigation are intentionally unnecessary to read the public signature.
    heading = "Inference<wbr>Provider" if declaration == "InferenceProvider" else declaration
    return {
        "index.html": (f'<html><head><title>{module}</title></head><body>'
                       f'<div class="main-content" id="content" pageIds="{module}::////PointingToDeclaration//1239919082">'
                       f'<h1>{module}</h1><p>Public Kotlin API</p></div></body></html>').encode(),
        f"{module}/{namespace}/-inference-provider/index.html": (
            f'<html><head><title>{declaration}</title></head><body>'
            f'<div class="main-content" data-page-type="classlike" id="content" pageIds="{module}::{namespace}/{declaration}///PointingToDeclaration//1239919082">'
            f'<h1>{heading}</h1><div class="symbol monospace"><span>interface </span>{declaration}'
            '<div><span>abstract </span>fun status()</div></div>'
            '<p>Application-owned provider contract.</p></div></body></html>').encode(),
        "scripts/navigation.js": b"/* navigation asset */",
    }


class IosOnlyPublicationMatrixTests(unittest.TestCase):
    def test_ios_only_modules_have_root_and_two_native_publications(self):
        modules = {"adapter-apple-ios", "adapter-onnx-ios", "adapter-litert-ios"}
        self.assertEqual(modules, audit.IOS_ONLY)
        self.assertTrue(modules <= set(audit.LIBRARIES))
        publications = audit.expected_publications()
        self.assertEqual(97, len(publications))
        for module in modules:
            actual = {artifact for artifact, owner in publications.items() if owner == module}
            self.assertEqual({module, module + "-iosarm64", module + "-iossimulatorarm64"}, actual)
            self.assertEqual("jar", audit.expected_packaging(module))
            self.assertEqual("klib", audit.expected_packaging(module + "-iosarm64"))
            self.assertEqual("klib", audit.expected_packaging(module + "-iossimulatorarm64"))
        for module in ("adapter-apple", "adapter-onnx", "adapter-litert"):
            self.assertEqual({module + suffix for suffix in ("", "-android", "-jvm", "-iosarm64", "-iossimulatorarm64")},
                             {artifact for artifact, owner in publications.items() if owner == module})

    def test_native_classifiers_and_vendor_pins_use_only_new_runtime_coordinates(self):
        self.assertEqual({"adapter-apple-ios-iosarm64", "adapter-apple-ios-iossimulatorarm64",
                          "adapter-onnx-ios-iosarm64", "adapter-onnx-ios-iossimulatorarm64",
                          "adapter-litert-ios-iosarm64", "adapter-litert-ios-iossimulatorarm64"}, audit.NATIVE_BRIDGE_ARTIFACTS)
        self.assertEqual({"adapter-onnx-ios-iosarm64", "adapter-onnx-ios-iossimulatorarm64"},
                         {key[1] for key in audit.PINNED_VENDOR_ENTRIES})
        self.assertEqual({"dev.ondevice.ai", "io.github.sirkings.ondeviceai"}, {key[0] for key in audit.PINNED_VENDOR_ENTRIES})
        self.assertEqual({audit.NATIVE_BRIDGE_CLASSIFIER}, {key[2] for key in audit.PINNED_VENDOR_ENTRIES})
        self.assertEqual({"adapter-litert-ios-iosarm64", "adapter-litert-ios-iossimulatorarm64"},
                         {key[1] for key in audit.PINNED_SOURCE_BUILT_ENTRIES})
        self.assertEqual({"dev.ondevice.ai", "io.github.sirkings.ondeviceai"}, {key[0] for key in audit.PINNED_SOURCE_BUILT_ENTRIES})
        self.assertEqual({audit.NATIVE_BRIDGE_CLASSIFIER}, {key[2] for key in audit.PINNED_SOURCE_BUILT_ENTRIES})
        self.assertEqual(("dev.ondevice.ai.apple", ("IosAppleBackend",)), audit.DOCUMENTATION_MODULES["adapter-apple-ios"])
        self.assertEqual(("dev.ondevice.ai.onnx", ("IosOnnxEmbeddingBackend",)), audit.DOCUMENTATION_MODULES["adapter-onnx-ios"])
        self.assertEqual(("dev.ondevice.ai.litert", ("IosLiteRtBackend",)), audit.DOCUMENTATION_MODULES["adapter-litert-ios"])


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
        extension = audit.expected_packaging(artifact)
        library = audit.expected_publications()[artifact]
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
        module = {"formatVersion": "1.1", "component": {"group": "dev.ondevice.ai", "module": library, "version": "0.1.0-SNAPSHOT"},
                  "variants": [{"name": "fixtureApi", "files": references}]}
        if artifact != library:
            module["component"]["url"] = "../../" + library + "/0.1.0-SNAPSHOT/" + library + "-0.1.0-SNAPSHOT.module"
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

    def release_fixture(self):
        self.release_sequence = getattr(self, "release_sequence", 0) + 1
        root = self.root.parent / ("release-" + str(self.release_sequence))
        group, version = "io.github.sirkings.ondeviceai", "0.1.0-alpha1"
        paths = {}
        for artifact, files in self.files.items():
            for alias, (source, extension, classifier) in files.items():
                name = alias.replace("0.1.0-SNAPSHOT", version)
                path = root.joinpath(*group.split("."), artifact, version, name)
                raw = source.read_bytes()
                if extension == "pom":
                    raw = raw.replace(b"dev.ondevice.ai", group.encode()).replace(b"0.1.0-SNAPSHOT", version.encode())
                elif extension == "module":
                    value = json.loads(raw)
                    value["component"].update(group=group, version=version)
                    if "url" in value["component"]:
                        value["component"]["url"] = value["component"]["url"].replace("0.1.0-SNAPSHOT", version)
                    for variant in value["variants"]:
                        for row in variant.get("files", []):
                            for key in ("name", "url"):
                                row[key] = row[key].replace("0.1.0-SNAPSHOT", version)
                    raw = json.dumps(value).encode()
                self.save(path, raw)
                paths[(artifact, extension, classifier)] = path
        return root, group, version, paths

    def release_result(self, fixture):
        root, group, version, _ = fixture
        return audit.audit(root, group=group, version=version)

    def add_documentation(self):
        entries = {"META-INF/LICENSE": self.sdk_license, **documentation_pages()}
        for artifact in self.files:
            self.put(artifact, "jar", "javadoc", zipped(entries))
            self.metadata(artifact)

    def documentation_result(self, fixture=None):
        if fixture:
            root, group, version, _ = fixture
            return audit.audit(root, group=group, version=version, require_documentation=True)
        return audit.audit(self.root, require_documentation=True)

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

    def test_ios_only_common_sources_may_be_empty_but_native_sources_are_required(self):
        original_root, original_files = self.root, self.files
        self.root, self.files = self.root / "ios-only", {}
        try:
            with mock.patch.object(audit, "LIBRARIES", ("adapter-apple-ios", "adapter-onnx-ios", "adapter-litert-ios")):
                for artifact, library in audit.expected_publications().items():
                    self.publish(artifact, empty_sources=artifact == library)
                for mode in ("snapshot", "release"):
                    fixture = self.release_fixture() if mode == "release" else None
                    result = self.release_result(fixture) if fixture else self.result()
                    self.assertEqual("passed", result["status"])
                    self.assertEqual(9, result["selectedPublicationCount"])
                    for source in result["sourceJars"]:
                        common = source["artifact"] in audit.IOS_ONLY
                        self.assertEqual(common, source["intentionalEmptyCommonSources"])
                        self.assertEqual(0 if common else 1, source["sourceEntries"])
                    target = "adapter-onnx-ios-iossimulatorarm64"
                    path = fixture[3][(target, "jar", "sources")] if fixture else self.target(target, "jar", "sources")
                    original = path.read_bytes()
                    self.save(path, zipped({"META-INF/LICENSE": self.sdk_license, "README.txt": b"no Kotlin source"}))
                    failed = self.release_result(fixture) if fixture else self.result()
                    self.has(failed, "source_jar_contains_no_source_files")
                    row = next(row for row in failed["sourceJars"] if row["artifact"] == target)
                    self.assertFalse(row["intentionalEmptyCommonSources"])
                    self.save(path, original)
        finally:
            self.root, self.files = original_root, original_files

    def test_ios_only_documentation_requires_the_native_class_anchors(self):
        original_root, original_files = self.root, self.files
        self.root, self.files = self.root / "ios-only-docs", {}
        try:
            with mock.patch.object(audit, "LIBRARIES", ("adapter-apple-ios", "adapter-onnx-ios", "adapter-litert-ios")):
                for artifact, library in audit.expected_publications().items():
                    self.publish(artifact, empty_sources=artifact == library)
                    namespace, anchors = audit.DOCUMENTATION_MODULES[library]
                    self.put(artifact, "jar", "javadoc", zipped({"META-INF/LICENSE": self.sdk_license,
                                                               **documentation_pages(library, namespace, anchors[0])}))
                    self.metadata(artifact)
                for fixture in (None, self.release_fixture()):
                    result = self.documentation_result(fixture)
                    self.assertEqual("passed", result["status"])
                    self.assertEqual(9, result["documentationValidation"]["identityVerifiedArchiveCount"])
                fixture = self.release_fixture()
                self.save(fixture[3][("adapter-apple-ios", "jar", "javadoc")],
                          zipped({"META-INF/LICENSE": self.sdk_license,
                                  **documentation_pages("adapter-apple-ios", "dev.ondevice.ai.apple", "AppleProvider")}))
                self.has(self.documentation_result(fixture), "documentation_archive_missing_public_module_declaration")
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

    def native_pins(self, payload):
        return {(group, artifact, audit.NATIVE_BRIDGE_CLASSIFIER, name): (len(payload), hashlib.sha256(payload).hexdigest())
                for group in ("dev.ondevice.ai", "io.github.sirkings.ondeviceai")
                for artifact, name in (
                    ("adapter-onnx-ios-iosarm64", "default/targets/ios_arm64/included/libonnxruntime.a"),
                    ("adapter-onnx-ios-iossimulatorarm64", "default/targets/ios_simulator_arm64/included/libonnxruntime.a"))}

    def native_archive(self, raw, artifact="adapter-onnx-ios-iosarm64", extension="klib", classifier=None, group="dev.ondevice.ai", depth=0):
        auditor = audit.Auditor(self.root, group=group)
        auditor.archive(raw, "authored-native.klib", depth,
                        publication=(artifact, extension, audit.NATIVE_BRIDGE_CLASSIFIER if classifier is None else classifier),
                        scan_container=True)
        return auditor

    def test_native_classifier_selection_is_exact_for_snapshot_and_release(self):
        with mock.patch.object(audit, "LIBRARIES", ("core", "adapter-apple", "adapter-onnx", "adapter-litert", "adapter-apple-ios", "adapter-onnx-ios", "adapter-litert-ios")):
            for artifact in audit.expected_publications():
                if artifact not in self.files:
                    self.publish(artifact)
            for mode in ("snapshot", "release"):
                for artifact in audit.NATIVE_BRIDGE_ARTIFACTS:
                    with self.subTest(mode=mode, artifact=artifact):
                        self.put(artifact, "klib", audit.NATIVE_BRIDGE_CLASSIFIER, zipped({"default/manifest": b"native fixture"}))
                        self.metadata(artifact)
                        if mode == "release":
                            root, group, version, _ = self.release_fixture()
                            auditor = audit.Auditor(root, group, version)
                        else:
                            auditor = audit.Auditor(self.root)
                        auditor.inventory()
                        selected = auditor.selected[artifact]["files"].values()
                        self.assertIn(("klib", audit.NATIVE_BRIDGE_CLASSIFIER), {(row[1], row[2]) for row in selected})
                        self.assertFalse(auditor.findings)

    def test_native_classifier_rejects_other_artifacts_extensions_and_spelling(self):
        with mock.patch.object(audit, "LIBRARIES", ("core", "adapter-apple", "adapter-onnx", "adapter-litert", "adapter-apple-ios", "adapter-onnx-ios", "adapter-litert-ios")):
            for artifact in audit.expected_publications():
                if artifact not in self.files:
                    self.publish(artifact)
            for artifact, extension, classifier in (
                ("core-iosarm64", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-apple-iosarm64", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-apple-iossimulatorarm64", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-onnx-iosarm64", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-onnx-iossimulatorarm64", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-litert-iosarm64", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-litert-iossimulatorarm64", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-onnx-ios", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-onnx", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-onnx-jvm", "klib", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-apple-ios-iosarm64", "jar", audit.NATIVE_BRIDGE_CLASSIFIER),
                ("adapter-onnx-ios-iossimulatorarm64", "klib", "cinterop-nativebridge"),
            ):
                with self.subTest(artifact=artifact, extension=extension, classifier=classifier):
                    self.put(artifact, extension, classifier, zipped({"default/manifest": b"native fixture"}))
                    self.metadata(artifact)
                    auditor = audit.Auditor(self.root)
                    auditor.inventory()
                    self.assertTrue(any(row["classification"] == "invalid_or_unbounded_maven_metadata" for row in auditor.findings))
                    fixture = self.release_fixture()
                    auditor = audit.Auditor(*fixture[:3])
                    auditor.inventory()
                    self.assertTrue(any(row["classification"] == "unexpected_release_publication_file" for row in auditor.findings))
                    alias = artifact + "-0.1.0-SNAPSHOT-" + classifier + "." + extension
                    del self.files[artifact][alias]
                    self.metadata(artifact)

    def test_exact_native_vendor_bytes_are_verified_without_scanning_as_first_party(self):
        vendor = b"authored original ar /home/vendor-builder/original/object.o\0"
        own = b"compiler_version=2.4.21"
        for group in ("dev.ondevice.ai", "io.github.sirkings.ondeviceai"):
            for artifact, name in (("adapter-onnx-ios-iosarm64", "default/targets/ios_arm64/included/libonnxruntime.a"),
                                   ("adapter-onnx-ios-iossimulatorarm64", "default/targets/ios_simulator_arm64/included/libonnxruntime.a")):
                for compression in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                    with self.subTest(group=group, artifact=artifact, compression=compression), \
                            mock.patch.object(audit, "PINNED_VENDOR_ENTRIES", self.native_pins(vendor)), \
                            mock.patch.object(audit, "MAX_ENTRY_BYTES", 32):
                        auditor = self.native_archive(zipped({name: vendor, "default/manifest": own}, compression), artifact=artifact, group=group)
                        self.assertFalse(auditor.findings)
                        self.assertEqual(1, auditor.counts["verifiedVendorEntries"])
                        self.assertEqual(len(vendor), auditor.counts["verifiedVendorEntryBytes"])
                        self.assertEqual(len(own), auditor.counts["scannedEntryBytes"])
                        self.assertEqual(len(vendor) + len(own), auditor.counts["inspectedEntryBytes"])

    def test_native_vendor_mutation_moved_member_and_fake_coordinate_fail_closed(self):
        vendor = b"authored ar /home/vendor-builder/original/object.o\0"
        name = "default/targets/ios_arm64/included/libonnxruntime.a"
        mutations = [({name: vendor[:-1] + b"!"}, {}, "native_vendor_entry_pin_mismatch"),
                     ({name: vendor + b"!"}, {}, "native_vendor_entry_pin_mismatch"),
                     ({"moved/libonnxruntime.a": vendor}, {}, "native_vendor_entry_missing"),
                     ({name: vendor}, {"artifact": "core-iosarm64"}, "native_vendor_entry_coordinate_mismatch"),
                     ({name: vendor}, {"artifact": "adapter-onnx-iosarm64"}, "native_vendor_entry_coordinate_mismatch"),
                     ({name: vendor}, {"artifact": "adapter-onnx-iossimulatorarm64"}, "native_vendor_entry_coordinate_mismatch"),
                     ({name: vendor}, {"group": "org.example.fake"}, "native_vendor_entry_coordinate_mismatch"),
                     ({name: vendor}, {"extension": "jar"}, "native_vendor_entry_coordinate_mismatch"),
                     ({name: vendor}, {"classifier": ""}, "native_vendor_entry_coordinate_mismatch"),
                     ({name: vendor}, {"artifact": "adapter-onnx-ios-iossimulatorarm64"}, "native_vendor_entry_coordinate_mismatch"),
                     ({name: vendor}, {"depth": 1}, "native_vendor_entry_coordinate_mismatch")]
        with mock.patch.object(audit, "PINNED_VENDOR_ENTRIES", self.native_pins(vendor)):
            for entries, arguments, classification in mutations:
                with self.subTest(arguments=arguments, classification=classification):
                    auditor = self.native_archive(zipped(entries, zipfile.ZIP_STORED), **arguments)
                    self.assertIn(classification, {row["classification"] for row in auditor.findings})
                    self.assertEqual(0, auditor.counts["verifiedVendorEntries"])
                    self.assertTrue(any(row["classification"] == "absolute_home_or_workspace_path" for row in auditor.findings))

    def test_native_vendor_streaming_hard_cap_and_shared_total_bound(self):
        vendor = b"authored ar" * 400
        name = "default/targets/ios_arm64/included/libonnxruntime.a"
        with mock.patch.object(audit, "PINNED_VENDOR_ENTRIES", self.native_pins(vendor)), \
                mock.patch.object(audit, "VENDOR_HASH_CHUNK_BYTES", 17):
            auditor = self.native_archive(zipped({name: vendor}))
            self.assertFalse(auditor.findings)
            self.assertEqual(len(vendor), auditor.counts["vendorEntryBytesRead"])
            with mock.patch.object(audit, "MAX_PINNED_VENDOR_ENTRY_BYTES", len(vendor) - 1):
                auditor = self.native_archive(zipped({name: vendor}))
                self.assertIn("archive_content_scan_bound_exceeded", {row["classification"] for row in auditor.findings})
                self.assertEqual(0, auditor.counts["vendorEntryBytesRead"])
            for entries in ({name: vendor, "other.a": b"own bytes"}, {"other.a": b"own bytes", name: vendor}):
                with mock.patch.object(audit, "MAX_TOTAL_BYTES", len(vendor) + 8):
                    auditor = self.native_archive(zipped(entries))
                    self.assertIn("archive_content_scan_bound_exceeded", {row["classification"] for row in auditor.findings})
                    self.assertLessEqual(auditor.counts["inspectedEntryBytes"], len(vendor) + 8)

    def test_other_native_entries_and_unindexed_container_tail_are_still_scanned(self):
        vendor = b"authored ar /home/vendor-builder/original/object.o\0"
        own = b"/Users/first-party-builder/work/NewCode.swift"
        name = "default/targets/ios_arm64/included/libonnxruntime.a"
        with mock.patch.object(audit, "PINNED_VENDOR_ENTRIES", self.native_pins(vendor)):
            for data in (zipped({name: vendor, "default/targets/ios_arm64/included/new.a": own}, zipfile.ZIP_STORED),
                         zipped({name: vendor}, zipfile.ZIP_STORED) + own):
                auditor = self.native_archive(data)
                self.assertEqual(1, auditor.counts["verifiedVendorEntries"])
                self.assertTrue(any(row["classification"] == "absolute_home_or_workspace_path" for row in auditor.findings))
                self.assertNotIn("first-party-builder", json.dumps(auditor.findings))
            with mock.patch.object(audit, "MAX_ENTRY_BYTES", 16):
                auditor = self.native_archive(zipped({name: vendor, "default/included/new.a": bytes(17)}))
                self.assertTrue(any(row["classification"] == "archive_content_scan_bound_exceeded" for row in auditor.findings))

    def test_new_apple_and_unpinned_litert_archives_get_no_vendor_or_size_exemption(self):
        for artifact, archive_name in (("adapter-apple-ios-iosarm64", "libOnDeviceAIAppleBridge.a"),
                                       ("adapter-litert-ios-iosarm64", "libUnpinnedLiteRT.a")):
            name = "default/targets/ios_arm64/included/" + archive_name
            auditor = self.native_archive(zipped({name: b"/home/new-builder/source/NewCode.cc"}, zipfile.ZIP_STORED), artifact=artifact)
            self.assertEqual(0, auditor.counts["verifiedVendorEntries"])
            self.assertTrue(any(row["classification"] == "absolute_home_or_workspace_path" for row in auditor.findings))
            with mock.patch.object(audit, "MAX_ENTRY_BYTES", 16):
                auditor = self.native_archive(zipped({name: bytes(17)}), artifact=artifact)
                self.assertTrue(any(row["classification"] == "archive_content_scan_bound_exceeded" for row in auditor.findings))

    def source_built_pins(self, payload):
        return {(group, artifact, audit.NATIVE_BRIDGE_CLASSIFIER, name): (len(payload), hashlib.sha256(payload).hexdigest())
                for group in ("dev.ondevice.ai", "io.github.sirkings.ondeviceai")
                for artifact, name in (
                    ("adapter-litert-ios-iosarm64", "default/targets/ios_arm64/included/libLiteRTLMCPU.a"),
                    ("adapter-litert-ios-iossimulatorarm64", "default/targets/ios_simulator_arm64/included/libLiteRTLMCPU.a"))}

    def test_exact_source_built_native_size_allowance_still_scans_all_bytes(self):
        payload = b"authored source-built derivative object bytes" * 2
        own = b"other metadata"
        for group in ("dev.ondevice.ai", "io.github.sirkings.ondeviceai"):
            for artifact, name in (("adapter-litert-ios-iosarm64", "default/targets/ios_arm64/included/libLiteRTLMCPU.a"),
                                   ("adapter-litert-ios-iossimulatorarm64", "default/targets/ios_simulator_arm64/included/libLiteRTLMCPU.a")):
                for compression in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                    with self.subTest(group=group, artifact=artifact, compression=compression), \
                            mock.patch.object(audit, "PINNED_SOURCE_BUILT_ENTRIES", self.source_built_pins(payload)), \
                            mock.patch.object(audit, "MAX_ENTRY_BYTES", 32):
                        auditor = self.native_archive(zipped({name: payload, "default/manifest": own}, compression), artifact=artifact, group=group)
                        self.assertFalse(auditor.findings)
                        self.assertEqual(1, auditor.counts["verifiedSourceBuiltEntries"])
                        self.assertEqual(len(payload), auditor.counts["verifiedSourceBuiltEntryBytes"])
                        self.assertEqual(len(payload) + len(own), auditor.counts["scannedEntryBytes"])
                        self.assertEqual(len(payload) + len(own), auditor.counts["inspectedEntryBytes"])
                        self.assertEqual(0, auditor.counts["verifiedVendorEntries"])

    def test_source_built_hash_pin_never_exempts_secret_or_publisher_path_recognition(self):
        name = "default/targets/ios_arm64/included/libLiteRTLMCPU.a"
        for payload, classification in ((b"-----BEGIN " + b"PRIVATE KEY-----", "private_key_material"),
                                         (b"/home/source-publisher/work/NewCode.cc", "absolute_home_or_workspace_path")):
            for compression in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED):
                with self.subTest(classification=classification, compression=compression), \
                        mock.patch.object(audit, "PINNED_SOURCE_BUILT_ENTRIES", self.source_built_pins(payload)), \
                        mock.patch.object(audit, "MAX_ENTRY_BYTES", 16):
                    auditor = self.native_archive(zipped({name: payload}, compression), artifact="adapter-litert-ios-iosarm64")
                    self.assertEqual(1, auditor.counts["verifiedSourceBuiltEntries"])
                    self.assertEqual(len(payload), auditor.counts["scannedEntryBytes"])
                    self.assertIn(classification, {row["classification"] for row in auditor.findings})
                    self.assertNotIn(payload.decode(), json.dumps(auditor.findings))

    def test_source_built_mutation_moved_entry_and_fake_coordinates_fail_closed(self):
        payload = b"authored source-built derivative object bytes"
        name = "default/targets/ios_arm64/included/libLiteRTLMCPU.a"
        cases = [({name: payload[:-1] + b"!"}, {}, "native_source_built_entry_pin_mismatch"),
                 ({name: payload + b"!"}, {}, "native_source_built_entry_pin_mismatch"),
                 ({"moved/libLiteRTLMCPU.a": payload}, {}, "native_source_built_entry_missing"),
                 ({name: payload}, {"group": "org.example.fake"}, "native_source_built_entry_coordinate_mismatch"),
                 ({name: payload}, {"artifact": "adapter-litert-iosarm64"}, "native_source_built_entry_coordinate_mismatch"),
                 ({name: payload}, {"artifact": "adapter-apple-ios-iosarm64"}, "native_source_built_entry_coordinate_mismatch"),
                 ({name: payload}, {"artifact": "adapter-litert-ios-iossimulatorarm64"}, "native_source_built_entry_coordinate_mismatch"),
                 ({name: payload}, {"extension": "jar"}, "native_source_built_entry_coordinate_mismatch"),
                 ({name: payload}, {"classifier": ""}, "native_source_built_entry_coordinate_mismatch"),
                 ({name: payload}, {"depth": 1}, "native_source_built_entry_coordinate_mismatch")]
        with mock.patch.object(audit, "PINNED_SOURCE_BUILT_ENTRIES", self.source_built_pins(payload)):
            for entries, arguments, classification in cases:
                with self.subTest(arguments=arguments, classification=classification):
                    auditor = self.native_archive(zipped(entries), artifact=arguments.pop("artifact", "adapter-litert-ios-iosarm64"), **arguments)
                    self.assertEqual(0, auditor.counts["verifiedSourceBuiltEntries"])
                    self.assertIn(classification, {row["classification"] for row in auditor.findings})

    def test_source_built_hard_cap_and_shared_total_do_not_raise_generic_entry_bound(self):
        payload = b"authored source-built derivative object bytes"
        name = "default/targets/ios_arm64/included/libLiteRTLMCPU.a"
        with mock.patch.object(audit, "PINNED_SOURCE_BUILT_ENTRIES", self.source_built_pins(payload)):
            with mock.patch.object(audit, "MAX_PINNED_SOURCE_BUILT_ENTRY_BYTES", len(payload) - 1):
                auditor = self.native_archive(zipped({name: payload}), artifact="adapter-litert-ios-iosarm64")
                self.assertEqual(0, auditor.counts["scannedEntryBytes"])
                self.assertIn("archive_content_scan_bound_exceeded", {row["classification"] for row in auditor.findings})
            for entries in ({name: payload, "other.a": b"own bytes"}, {"other.a": b"own bytes", name: payload}):
                with mock.patch.object(audit, "MAX_TOTAL_BYTES", len(payload) + 8):
                    auditor = self.native_archive(zipped(entries), artifact="adapter-litert-ios-iosarm64")
                    self.assertLessEqual(auditor.counts["inspectedEntryBytes"], len(payload) + 8)
                    self.assertIn("archive_content_scan_bound_exceeded", {row["classification"] for row in auditor.findings})
            with mock.patch.object(audit, "MAX_ENTRY_BYTES", 16):
                auditor = self.native_archive(zipped({name: payload, "new.a": bytes(17)}), artifact="adapter-litert-ios-iosarm64")
                self.assertEqual(1, auditor.counts["verifiedSourceBuiltEntries"])
                self.assertIn("archive_content_scan_bound_exceeded", {row["classification"] for row in auditor.findings})
        self.assertEqual(16_777_216, audit.MAX_ENTRY_BYTES)

    def test_source_built_and_original_vendor_bytes_share_one_total_limit(self):
        payload = b"authored source-built derivative object bytes"
        vendor = b"authored original vendor object"
        name = "default/targets/ios_arm64/included/libLiteRTLMCPU.a"
        vendor_name = "default/targets/ios_arm64/included/libonnxruntime.a"
        with mock.patch.object(audit, "PINNED_SOURCE_BUILT_ENTRIES", self.source_built_pins(payload)), \
                mock.patch.object(audit, "PINNED_VENDOR_ENTRIES", self.native_pins(vendor)), \
                mock.patch.object(audit, "MAX_TOTAL_BYTES", len(payload) + len(vendor) - 1):
            for first, second in ((("adapter-onnx-ios-iosarm64", {vendor_name: vendor}),
                                    ("adapter-litert-ios-iosarm64", {name: payload})),
                                   (("adapter-litert-ios-iosarm64", {name: payload}),
                                    ("adapter-onnx-ios-iosarm64", {vendor_name: vendor}))):
                auditor = audit.Auditor(self.root)
                for artifact, entries in (first, second):
                    auditor.archive(zipped(entries), "authored.klib", publication=(artifact, "klib", audit.NATIVE_BRIDGE_CLASSIFIER))
                self.assertLessEqual(auditor.counts["inspectedEntryBytes"], len(payload) + len(vendor) - 1)
                self.assertIn("archive_content_scan_bound_exceeded", {row["classification"] for row in auditor.findings})

    def test_source_built_pin_does_not_hide_unindexed_container_tail(self):
        payload = b"authored source-built derivative object bytes"
        name = "default/targets/ios_arm64/included/libLiteRTLMCPU.a"
        with mock.patch.object(audit, "PINNED_SOURCE_BUILT_ENTRIES", self.source_built_pins(payload)):
            marker = b"-----BEGIN " + b"PRIVATE KEY-----"
            auditor = self.native_archive(zipped({name: payload}) + marker, artifact="adapter-litert-ios-iosarm64")
        self.assertEqual(1, auditor.counts["verifiedSourceBuiltEntries"])
        self.assertIn("private_key_material", {row["classification"] for row in auditor.findings})

    def test_trailing_secret_inside_declared_deflate_span_cannot_use_vendor_exemption(self):
        vendor = b"authored ar /home/vendor-builder/original/object.o\0"
        name = "default/targets/ios_arm64/included/libonnxruntime.a"
        original = zipped({name: vendor})
        with zipfile.ZipFile(io.BytesIO(original)) as archive:
            entry = archive.infolist()[0]
            header = struct.unpack_from("<4s5H3I2H", original, entry.header_offset)
            end = entry.header_offset + 30 + header[-2] + header[-1] + entry.compress_size
            central = archive.start_dir
        secret = b"-----BEGIN " + b"PRIVATE KEY-----"
        mutated = bytearray(original[:end] + secret + original[end:])
        struct.pack_into("<I", mutated, entry.header_offset + 18, entry.compress_size + len(secret))
        struct.pack_into("<I", mutated, central + len(secret) + 20, entry.compress_size + len(secret))
        eocd = mutated.rfind(b"PK\x05\x06")
        struct.pack_into("<I", mutated, eocd + 16, central + len(secret))
        # Python's reader accepts this ignored trailing compressed data; our pin
        # verifier must bind the entire exempted span, not only decoded bytes.
        with zipfile.ZipFile(io.BytesIO(mutated)) as archive:
            self.assertEqual(vendor, archive.read(name))
        with mock.patch.object(audit, "PINNED_VENDOR_ENTRIES", self.native_pins(vendor)):
            auditor = self.native_archive(bytes(mutated))
        self.assertEqual(0, auditor.counts["verifiedVendorEntries"])
        self.assertIn("native_vendor_entry_pin_mismatch", {row["classification"] for row in auditor.findings})
        self.assertIn("private_key_material", {row["classification"] for row in auditor.findings})

    def test_vendor_exemption_rejects_encryption_unknown_encoding_header_mismatch_and_overlap(self):
        vendor = b"authored ar /home/vendor-builder/original/object.o\0"
        name = "default/targets/ios_arm64/included/libonnxruntime.a"
        with mock.patch.object(audit, "PINNED_VENDOR_ENTRIES", self.native_pins(vendor)):
            original = zipped({name: vendor}, zipfile.ZIP_STORED)
            with zipfile.ZipFile(io.BytesIO(original)) as archive:
                central = archive.start_dir
            encrypted = bytearray(original)
            struct.pack_into("<H", encrypted, 6, 1)
            struct.pack_into("<H", encrypted, central + 8, 1)
            wrong_size = bytearray(original)
            struct.pack_into("<I", wrong_size, 22, len(vendor) - 1)
            overlapping = bytearray(zipped({"before.bin": b"own", name: vendor}, zipfile.ZIP_STORED))
            with zipfile.ZipFile(io.BytesIO(overlapping)) as archive:
                first, second = archive.infolist()
                first_central = archive.start_dir
            struct.pack_into("<I", overlapping, first_central + 20, second.header_offset + 1)
            for raw in (bytes(encrypted), bytes(wrong_size), zipped({name: vendor}, zipfile.ZIP_BZIP2)):
                auditor = self.native_archive(raw)
                self.assertEqual(0, auditor.counts["verifiedVendorEntries"])
                self.assertIn("native_vendor_entry_pin_mismatch", {row["classification"] for row in auditor.findings})
            # The normal ZIP reader also rejects the preceding overlapping entry;
            # directly exercise the vendor verifier so its own span guard is bound.
            with zipfile.ZipFile(io.BytesIO(overlapping)) as archive:
                entries = archive.infolist()
                auditor = audit.Auditor(self.root)
                pin = self.native_pins(vendor)[("dev.ondevice.ai", "adapter-onnx-ios-iosarm64", audit.NATIVE_BRIDGE_CLASSIFIER, name)]
                self.assertIsNone(auditor.verify_vendor_entry(bytes(overlapping), archive, entries, entries[1], pin, "authored-native.klib"))
                self.assertEqual(0, auditor.counts["verifiedVendorEntries"])
                self.assertIn("native_vendor_entry_pin_mismatch", {row["classification"] for row in auditor.findings})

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

    def test_exact_release_without_snapshot_metadata_binds_all_payload_and_checksum_bytes(self):
        fixture = self.release_fixture()
        root, _, _, _ = fixture
        result = self.release_result(fixture)
        self.assertEqual("passed", result["status"])
        self.assertEqual("exact-release", result["selectionMode"])
        self.assertEqual(5, result["selectedPublicationCount"])
        self.assertEqual(25, result["counts"]["selectedFiles"])
        self.assertEqual(100, result["counts"]["sidecarChecks"])
        self.assertEqual(125, result["selectionManifestFileCount"])
        self.assertEqual(sum(path.stat().st_size for path in root.rglob("*") if path.is_file()), result["selectionManifestBytes"])
        self.assertTrue(all(row["snapshotValues"] == [] for row in result["selectedPublications"].values()))
        inputs = sorted((path.relative_to(root).as_posix(), hashlib.sha256(path.read_bytes()).hexdigest())
                        for path in root.rglob("*") if path.is_file())
        manifest = "\n".join(path + " " + digest for path, digest in inputs)
        self.assertEqual(hashlib.sha256(manifest.encode()).hexdigest(), result["selectionManifestSha256"])

    def test_release_checksum_bytes_are_bound_even_when_trimmed_value_is_unchanged(self):
        fixture = self.release_fixture()
        before = self.release_result(fixture)
        path = Path(str(fixture[3][("core", "jar", "")]) + ".sha256")
        path.write_bytes(path.read_bytes() + b"\n")
        after = self.release_result(fixture)
        self.assertEqual("passed", after["status"])
        self.assertNotEqual(before["selectionManifestSha256"], after["selectionManifestSha256"])
        self.assertEqual(before["selectionManifestBytes"] + 1, after["selectionManifestBytes"])

    def test_release_selects_only_chosen_version_and_known_publications(self):
        fixture = self.release_fixture()
        root, group, version, paths = fixture
        ignored = root.joinpath(*group.split("."), "core", "0.0.1", "core-0.0.1.jar")
        self.save(ignored, zipped({"assets/model.litertlm": b"unselected fixture"}))
        self.assertEqual("passed", self.release_result(fixture)["status"])
        unknown = paths[("core", "pom", "")].parents[2] / "sample-android" / version / ("sample-android-" + version + ".pom")
        self.save(unknown, b"unselected fixture")
        self.has(self.release_result(fixture), "unexpected_publication_coordinate")

    def test_release_requires_all_known_publications_and_primary_target(self):
        fixture = self.release_fixture()
        directory = fixture[3][("core-iosarm64", "klib", "")].parent
        for path in directory.iterdir():
            path.unlink()
        directory.rmdir()
        self.has(self.release_result(fixture), "missing_expected_publication")
        fixture = self.release_fixture()
        fixture[3][("core-iosarm64", "klib", "")].unlink()
        result = self.release_result(fixture)
        self.has(result, "publication_missing_expected_release_payload")
        self.has(result, "orphan_release_checksum_sidecar")
        self.has(result, "unresolved_gradle_variant_file")

    def test_release_only_allows_anchored_target_specific_types_and_classifiers(self):
        for artifact, suffix in (("core", "-other.jar"), ("core", ".jar.jar"), ("core", ".aar"),
                                 ("core", "-metadata.jar"), ("core-iosarm64", ".jar"),
                                 ("core-jvm", "-kotlin-tooling-metadata.json"), ("core", "-license.jar"),
                                 ("core", ".jar.sha256.sha256"), ("core", ".jar.asc")):
            with self.subTest(artifact=artifact, suffix=suffix):
                fixture = self.release_fixture()
                _, _, version, paths = fixture
                directory = next(path.parent for (name, _, _), path in paths.items() if name == artifact)
                (directory / (artifact + "-" + version + suffix)).write_bytes(b"unexpected fixture")
                self.has(self.release_result(fixture), "unexpected_release_publication_file")
        fixture = self.release_fixture()
        directory = fixture[3][("core", "pom", "")].parent
        (directory / "core-0.1.0-alpha10.pom").write_bytes(b"wrong version fixture")
        self.has(self.release_result(fixture), "unexpected_release_publication_file")

    def test_release_accepts_known_native_metadata_and_root_tooling_payloads(self):
        fixture = self.release_fixture()
        _, _, version, paths = fixture
        native = paths[("core-iosarm64", "klib", "")].parent / ("core-iosarm64-" + version + "-metadata.jar")
        self.save(native, zipped({"META-INF/LICENSE": self.sdk_license}))
        tooling = paths[("core", "pom", "")].parent / ("core-" + version + "-kotlin-tooling-metadata.json")
        self.save(tooling, b'{"kotlinVersion":"2.4.21"}')
        result = self.release_result(fixture)
        self.assertEqual("passed", result["status"])
        self.assertEqual(27, result["counts"]["selectedFiles"])

    def test_release_rejects_symlinked_directories_payloads_checksums_and_nested_entries(self):
        for target in ("directory", "payload", "checksum", "nested"):
            with self.subTest(target=target):
                fixture = self.release_fixture()
                path = fixture[3][("core", "jar", "")]
                if target == "directory":
                    directory = path.parent
                    original = directory.with_name("original")
                    directory.rename(original)
                    directory.symlink_to(original, target_is_directory=True)
                    self.has(self.release_result(fixture), "invalid_release_publication_directory")
                elif target == "nested":
                    (path.parent / "nested").mkdir()
                    self.has(self.release_result(fixture), "unsafe_release_publication_entry")
                else:
                    if target == "checksum":
                        path = Path(str(path) + ".sha256")
                    path.unlink()
                    path.symlink_to(fixture[3][("core-jvm", "jar", "")])
                    self.has(self.release_result(fixture), "unsafe_release_publication_entry")

    def test_release_preserves_pom_module_archive_license_and_native_redirect_checks(self):
        fixture = self.release_fixture()
        paths = fixture[3]
        pom = paths[("core", "pom", "")]
        self.save(pom, pom.read_bytes().replace(b"<version>0.1.0-alpha1</version>", b"<version>wrong</version>"))
        self.save(paths[("core", "txt", "license")], b"placeholder")
        self.save(paths[("core", "jar", "sources")], zipped({"README.txt": b"no sources"}))
        self.save(paths[("core-iosarm64", "klib", "")], zipped({"default/ir/strings.knt": b"/" + b"Users/fixture-user/private/Fixture.kt"}))
        module_path = paths[("core-iosarm64", "module", "")]
        module = json.loads(module_path.read_bytes())
        module["component"]["url"] = "../../wrong/0.1.0-alpha1/wrong-0.1.0-alpha1.module"
        self.save(module_path, json.dumps(module).encode())
        result = self.release_result(fixture)
        for classification in ("pom_coordinate_mismatch", "sdk_license_sidecar_digest_mismatch", "source_jar_contains_no_source_files",
                               "absolute_home_or_workspace_path", "unresolved_or_nonlocal_component_redirect", "gradle_variant_digest_mismatch"):
            self.has(result, classification)
        self.assertNotIn("fixture-user", json.dumps(result))

    def test_release_rechecks_payload_checksum_and_directory_inventory_after_inspection(self):
        for target in ("payload", "checksum", "addition"):
            with self.subTest(target=target):
                fixture = self.release_fixture()
                root, group, version, paths = fixture
                auditor = audit.Auditor(root, group, version)

                def mutate():
                    path = paths[("core", "jar", "")]
                    if target == "checksum":
                        path = Path(str(path) + ".sha256")
                    elif target == "addition":
                        path = path.parent / "unexpected.txt"
                    path.write_bytes(b"changed after inspection")

                with mock.patch.object(auditor, "check_variants", side_effect=mutate):
                    result = auditor.result()
                self.has(result, "release_directory_changed_during_audit" if target == "addition" else "release_input_changed_during_audit")

    def test_pom_packaging_matches_known_variant_even_with_updated_checksums(self):
        for mode in ("snapshot", "release"):
            for artifact, correct, wrong in (("core", "jar", "pom"), ("core-android", "aar", "jar"),
                                              ("core-jvm", "jar", "aar"), ("core-iosarm64", "klib", "jar"),
                                              ("core-iossimulatorarm64", "klib", "aar")):
                with self.subTest(mode=mode, artifact=artifact):
                    fixture = self.release_fixture() if mode == "release" else None
                    path = fixture[3][(artifact, "pom", "")] if fixture else self.target(artifact, "pom")
                    original = path.read_bytes()
                    try:
                        self.save(path, original.replace(("<packaging>" + correct + "</packaging>").encode(),
                                                         ("<packaging>" + wrong + "</packaging>").encode()))
                        result = self.release_result(fixture) if fixture else self.result()
                        self.assertEqual({"pom_packaging_mismatch": 1}, result["findingCounts"])
                    finally:
                        self.save(path, original)

    def test_pom_packaging_default_and_duplicate_declarations_are_checked(self):
        for mode in ("snapshot", "release"):
            for artifact, correct in (("core", "jar"), ("core-jvm", "jar"), ("core-android", "aar"), ("core-iosarm64", "klib")):
                with self.subTest(mode=mode, artifact=artifact):
                    fixture = self.release_fixture() if mode == "release" else None
                    path = fixture[3][(artifact, "pom", "")] if fixture else self.target(artifact, "pom")
                    original = path.read_bytes()
                    try:
                        self.save(path, original.replace(("<packaging>" + correct + "</packaging>").encode(), b""))
                        result = self.release_result(fixture) if fixture else self.result()
                        if correct == "jar":
                            self.assertEqual("passed", result["status"])
                        else:
                            self.assertEqual({"pom_packaging_mismatch": 1}, result["findingCounts"])
                        self.save(path, original.replace(("<packaging>" + correct + "</packaging>").encode(),
                                                         ("<packaging>" + correct + "</packaging><packaging>pom</packaging>").encode()))
                        result = self.release_result(fixture) if fixture else self.result()
                        self.assertEqual({"pom_packaging_mismatch": 1}, result["findingCounts"])
                    finally:
                        self.save(path, original)

    def test_release_rechecks_unknown_current_version_coordinates_added_after_inventory(self):
        for target in ("directory", "version-symlink", "artifact-symlink", "other-version"):
            with self.subTest(target=target):
                fixture = self.release_fixture()
                root, group, version, _ = fixture
                auditor = audit.Auditor(root, group, version)

                def mutate():
                    artifact = root.joinpath(*group.split("."), "sample-android")
                    if target == "artifact-symlink":
                        artifact.symlink_to(root / "missing-artifact", target_is_directory=True)
                    elif target == "version-symlink":
                        artifact.mkdir()
                        (artifact / version).symlink_to(root / "missing-version", target_is_directory=True)
                    else:
                        (artifact / ("0.0.1" if target == "other-version" else version)).mkdir(parents=True)

                with mock.patch.object(auditor, "check_variants", side_effect=mutate):
                    result = auditor.result()
                if target == "other-version":
                    self.assertEqual("passed", result["status"])
                else:
                    self.assertEqual({"release_coordinate_inventory_changed_during_audit": 1}, result["findingCounts"])

    def test_release_rejects_unknown_current_version_dangling_symlink(self):
        fixture = self.release_fixture()
        root, group, version, _ = fixture
        artifact = root.joinpath(*group.split("."), "sample-android")
        artifact.mkdir()
        path = artifact / version
        path.symlink_to(root / "missing-version", target_is_directory=True)
        self.assertFalse(path.exists())
        self.assertTrue(path.is_symlink())
        self.assertEqual({"unexpected_publication_coordinate": 1}, self.release_result(fixture)["findingCounts"])

    def test_documentation_is_opt_in_and_missing_for_every_selected_publication(self):
        for fixture in [None, self.release_fixture()]:
            with self.subTest(mode="release" if fixture else "snapshot"):
                default = self.release_result(fixture) if fixture else self.result()
                self.assertEqual("passed", default["status"])
                self.assertNotIn("documentationValidation", default)
                required = self.documentation_result(fixture)
                self.assertEqual({"publication_missing_required_documentation": 5}, required["findingCounts"])
                self.assertEqual(5, required["documentationValidation"]["requiredPublicationCount"])
                self.assertEqual(0, required["documentationValidation"]["archivesInspected"])

    def test_documentation_module_identity_passes_for_all_platform_publications(self):
        self.add_documentation()
        for fixture in [None, self.release_fixture()]:
            with self.subTest(mode="release" if fixture else "snapshot"):
                result = self.documentation_result(fixture)
                self.assertEqual("passed", result["status"])
                docs = result["documentationValidation"]
                self.assertEqual(5, docs["archivesInspected"])
                self.assertEqual(5, docs["identityVerifiedArchiveCount"])
                self.assertEqual(5, docs["publicAnchorPages"])
                self.assertEqual(30, result["counts"]["selectedFiles"])
                self.assertEqual(120, result["counts"]["sidecarChecks"])
                self.assertTrue(all(row["module"] == "core" for row in docs["publications"]))
                default = self.release_result(fixture) if fixture else self.result()
                self.assertEqual({"documentation_archive_requires_separate_content_review": 5}, default["findingCounts"])
                self.assertNotIn("documentationValidation", default)

    def test_snapshot_documentation_must_be_selected_by_metadata(self):
        self.save(self.target("core", "jar", "javadoc"), zipped({"META-INF/LICENSE": self.sdk_license, **documentation_pages()}))
        result = self.documentation_result()
        self.assertEqual({"publication_missing_required_documentation": 5}, result["findingCounts"])

    def test_documentation_rejects_empty_assets_only_and_index_only_with_valid_checksums(self):
        self.add_documentation()
        valid = documentation_pages()
        for entries in [{}, {"scripts/navigation.js": b"/* asset */"}, {"index.html": valid["index.html"]}]:
            with self.subTest(files=sorted(entries)):
                fixture = self.release_fixture()
                path = fixture[3][("core", "jar", "javadoc")]
                self.save(path, zipped({"META-INF/LICENSE": self.sdk_license, **entries}))
                result = self.documentation_result(fixture)
                self.has(result, "documentation_archive_missing_public_module_declaration")
                self.assertEqual(4, result["documentationValidation"]["identityVerifiedArchiveCount"])
                self.assertNotIn("missing_or_mismatched_checksum_sidecar", result["findingCounts"])

    def test_wrong_module_test_only_and_sample_pages_cannot_satisfy_documentation(self):
        self.add_documentation()
        for entries in [documentation_pages("retrieval", "dev.ondevice.ai.retrieval", "OfflineRetriever"),
                        documentation_pages(declaration="InferenceProviderTest"),
                        documentation_pages(namespace="dev.ondevice.ai.core.testing"),
                        documentation_pages(namespace="dev.ondevice.ai.sample")]:
            with self.subTest(paths=sorted(entries)):
                fixture = self.release_fixture()
                self.save(fixture[3][("core", "jar", "javadoc")], zipped({"META-INF/LICENSE": self.sdk_license, **entries}))
                result = self.documentation_result(fixture)
                self.has(result, "documentation_archive_missing_public_module_declaration")
                self.assertEqual(4, result["documentationValidation"]["identityVerifiedArchiveCount"])

    def test_navigation_and_script_text_are_not_declaration_content(self):
        self.add_documentation()
        entries = documentation_pages()
        declaration = next(path for path in entries if path.startswith("core/"))
        entries[declaration] = (
            b'<html><title>InferenceProvider</title><nav><h1>InferenceProvider</h1>'
            b'<div class="symbol">interface InferenceProvider</div></nav>'
            b'<div class="main-content" data-page-type="classlike" pageIds="core::dev.ondevice.ai.core/InferenceProvider///PointingToDeclaration//1239919082">'
            b'<h1>InferenceProvider</h1><script><div class="symbol">interface InferenceProvider</div></script>'
            b'</div></html>')
        fixture = self.release_fixture()
        self.save(fixture[3][("core", "jar", "javadoc")], zipped({"META-INF/LICENSE": self.sdk_license, **entries}))
        self.has(self.documentation_result(fixture), "documentation_archive_missing_public_module_declaration")

    def test_documentation_requires_root_index_identity(self):
        self.add_documentation()
        for replacement in [None, b"<html><title>core</title><h1>core</h1></html>"]:
            with self.subTest(missing=replacement is None):
                fixture = self.release_fixture()
                entries = documentation_pages()
                if replacement is None:
                    del entries["index.html"]
                else:
                    entries["index.html"] = replacement
                self.save(fixture[3][("core", "jar", "javadoc")], zipped({"META-INF/LICENSE": self.sdk_license, **entries}))
                result = self.documentation_result(fixture)
                self.has(result, "documentation_archive_missing_root_index" if replacement is None else "documentation_module_identity_mismatch")
                self.assertEqual(4, result["documentationValidation"]["identityVerifiedArchiveCount"])

    def test_required_documentation_preserves_unsafe_archive_and_license_checks(self):
        self.add_documentation()
        for entries in [{"META-INF/LICENSE": b"wrong license", **documentation_pages()},
                        {"META-INF/LICENSE": self.sdk_license, **documentation_pages(), "../escape.html": b"unsafe"}]:
            fixture = self.release_fixture()
            self.save(fixture[3][("core", "jar", "javadoc")], zipped(entries))
            result = self.documentation_result(fixture)
            self.assertEqual("needs_review", result["status"])
            self.has(result, "sdk_license_archive_digest_mismatch" if entries["META-INF/LICENSE"] != self.sdk_license else
                     "invalid_or_unbounded_documentation_archive")
        self.assertFalse((self.root.parent / "escape.html").exists())

    def test_documentation_page_bound_and_utf8_are_enforced(self):
        self.add_documentation()
        fixture = self.release_fixture()
        with mock.patch.object(audit, "MAX_DOCUMENTATION_PAGE_BYTES", 64):
            self.has(self.documentation_result(fixture), "invalid_or_unbounded_documentation_archive")
        entries = documentation_pages()
        entries["index.html"] = b"\xff"
        self.save(fixture[3][("core", "jar", "javadoc")], zipped({"META-INF/LICENSE": self.sdk_license, **entries}))
        self.has(self.documentation_result(fixture), "invalid_or_unbounded_documentation_archive")

    def test_documentation_checksum_tamper_and_post_inspection_mutation_are_bound(self):
        self.add_documentation()
        fixture = self.release_fixture()
        path = fixture[3][("core", "jar", "javadoc")]
        Path(str(path) + ".sha256").write_bytes(b"0" * 64)
        self.has(self.documentation_result(fixture), "missing_or_mismatched_checksum_sidecar")
        fixture = self.release_fixture()
        root, group, version, paths = fixture
        auditor = audit.Auditor(root, group, version, require_documentation=True)
        with mock.patch.object(auditor, "check_variants", side_effect=lambda: paths[("core", "jar", "javadoc")].write_bytes(b"changed docs")):
            self.has(auditor.result(), "release_input_changed_during_audit")

    def test_documentation_cli_flag_is_opt_in(self):
        self.add_documentation()
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            status = audit.main(["--repository", str(self.root), "--require-documentation"])
        self.assertEqual(0, status)
        self.assertEqual(5, json.loads(output.getvalue())["documentationValidation"]["identityVerifiedArchiveCount"])


if __name__ == "__main__":
    unittest.main()
