"""Local-only bundle checks using authored publication/archive fixtures."""

import contextlib
import hashlib
import io
import json
from pathlib import Path
import struct
import tempfile
import unittest
from unittest import mock
import zipfile

import prepare_bundle as bundle


def zipped(entries, compression=zipfile.ZIP_DEFLATED):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w", compression=compression) as archive:
        for name, raw in entries.items():
            archive.writestr(name, raw)
    return output.getvalue()


class BundleTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.project = Path(temporary.name).resolve() / "project"
        self.project.mkdir()
        self.license = (bundle.REPO / "LICENSE").read_bytes()
        for patch in (mock.patch.object(bundle, "REPO", self.project), mock.patch.object(bundle.audit, "LIBRARIES", ("core",))):
            patch.start()
            self.addCleanup(patch.stop)
        self.staging = self.project / "build/staged"
        self.output = self.project / "build/review"
        self.group, self.version = "io.example.fixture", "1.0.0-alpha1"
        self.files = {}
        for artifact in bundle.audit.expected_publications():
            self.publish(artifact)

    def save(self, path, raw):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(raw)
        for algorithm in bundle.audit.HASH_ALGORITHMS:
            Path(str(path) + "." + algorithm).write_text(hashlib.new(algorithm, raw).hexdigest())

    def target(self, artifact, suffix):
        return self.staging.joinpath(*self.group.split("."), artifact, self.version, f"{artifact}-{self.version}{suffix}")

    def publish(self, artifact):
        extension = bundle.audit.expected_packaging(artifact)
        entries = {"META-INF/LICENSE": self.license, "Fixture.class": b"authored class-shaped fixture"}
        main = zipped({"classes.jar": zipped(entries)}) if extension == "aar" else zipped(
            {"default/manifest": b"compiler_version=2.4.21"} if extension == "klib" else entries)
        sources = zipped({"META-INF/LICENSE": self.license, "commonMain/Fixture.kt": b"package dev.ondevice.ai.core\nclass Fixture\n"})
        docs = {"META-INF/LICENSE": self.license,
                "index.html": b'<html><head><title>core</title></head><body><div class="main-content" pageIds="core::////PointingToDeclaration//1"><h1>core</h1></div></body></html>'}
        for anchor in ("InferenceProvider", "Capability"):
            docs[f"core/dev.ondevice.ai.core/{anchor}/index.html"] = (
                '<html><head><title>' + anchor + '</title></head><body><div class="main-content" data-page-type="classlike" '
                'pageIds="core::dev.ondevice.ai.core/' + anchor + '///PointingToDeclaration//1"><h1>' + anchor + '</h1>'
                '<div class="symbol monospace">interface ' + anchor + '</div><p>Documented fixture API.</p></div></body></html>').encode()
        pom = (f'<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
               f'<groupId>{self.group}</groupId><artifactId>{artifact}</artifactId><version>{self.version}</version>'
               f'<packaging>{extension}</packaging><name>Fixture API</name><description>Documented library</description>'
               '<url>https://example.com/project</url><licenses><license><name>The Apache License, Version 2.0</name>'
               '<url>https://www.apache.org/licenses/LICENSE-2.0.txt</url></license></licenses><developers><developer>'
               '<id>fixture</id><name>Fixture Developer</name></developer></developers><scm><url>https://example.com/project</url>'
               '<connection>scm:git:https://example.com/project.git</connection></scm></project>').encode()
        payloads = {f".{extension}": main, "-sources.jar": sources, "-javadoc.jar": zipped(docs), ".pom": pom, "-license.txt": self.license}
        for suffix, raw in payloads.items():
            self.save(self.target(artifact, suffix), raw)
        self.files[artifact] = list(payloads)
        self.refresh_module(artifact)

    def refresh_module(self, artifact):
        extension = bundle.audit.expected_packaging(artifact)
        references = []
        for suffix in (f".{extension}", "-sources.jar"):
            path = self.target(artifact, suffix)
            raw = path.read_bytes()
            references.append({"name": path.name, "url": path.name, "size": len(raw),
                               **{algorithm: hashlib.new(algorithm, raw).hexdigest() for algorithm in bundle.audit.HASH_ALGORITHMS}})
        component = {"group": self.group, "module": "core", "version": self.version}
        if artifact != "core":
            component["url"] = f"../../core/{self.version}/core-{self.version}.module"
        self.save(self.target(artifact, ".module"), json.dumps({"formatVersion": "1.1", "component": component,
                                                              "variants": [{"name": "fixtureApi", "files": references}]}).encode())

    def prepare(self, output=None):
        return bundle.prepare(self.staging, self.group, self.version, output or self.output)

    def assert_error(self, kind, call):
        with self.assertRaises(bundle.BundleError) as raised:
            call()
        self.assertEqual(kind, raised.exception.classification)
        return raised.exception

    def test_complete_unsigned_review_has_exact_layout_missing_signatures_and_false_flags(self):
        # Neither artifact-level metadata nor unrelated coordinates are bundled.
        metadata = self.target("core", ".pom").parents[1] / "maven-metadata.xml"
        metadata.write_bytes(b"unselected metadata")
        other = self.staging / "org/other/component/9/private.env"
        other.parent.mkdir(parents=True)
        other.write_bytes(b"unrelated fixture")
        plan = self.prepare()
        checked = bundle.check(self.output)
        self.assertEqual("valid-unsigned-review", checked["status"])
        self.assertFalse(checked["uploadReady"])
        self.assertEqual(150, plan["inputs"]["fileCount"])
        self.assertEqual(30, plan["signatures"]["missingCount"])
        self.assertTrue(all(type(value) is bool and value is False for value in plan["controls"].values()))
        with zipfile.ZipFile(self.output / bundle.ZIP_NAME) as archive:
            self.assertEqual([row["path"] for row in plan["inputs"]["records"]], archive.namelist())
            self.assertTrue(all(name.startswith("io/example/fixture/") for name in archive.namelist()))
            self.assertFalse(any("maven-metadata" in name or name.endswith((".asc", ".env")) for name in archive.namelist()))
        self.assertEqual({row["path"] + ".asc" for row in plan["inputs"]["records"] if row["role"] == "payload"},
                         {row["path"] for row in plan["signatures"]["missing"]})

    def test_identical_inputs_produce_byte_identical_archive_plan_and_audit(self):
        self.prepare()
        second = self.project / "build/review-two"
        self.prepare(second)
        for name in bundle.OUTPUT_NAMES:
            self.assertEqual((self.output / name).read_bytes(), (second / name).read_bytes())
        self.assert_error("output_must_be_new", self.prepare)

    def test_mutating_selected_bytes_after_copy_fails_and_removes_completed_output(self):
        original = bundle._write_zip

        def mutate(*args):
            original(*args)
            path = self.target("core", ".pom")
            self.save(path, path.read_bytes().replace(b"Fixture API", b"Changed API"))

        with mock.patch.object(bundle, "_write_zip", side_effect=mutate):
            self.assert_error("staging_changed_during_preparation", self.prepare)
        self.assertFalse(self.output.exists())

    def test_late_unknown_coordinate_is_detected(self):
        original = bundle._write_zip

        def mutate(*args):
            original(*args)
            self.staging.joinpath(*self.group.split("."), "sample-android", self.version).mkdir(parents=True)

        with mock.patch.object(bundle, "_write_zip", side_effect=mutate):
            self.assert_error("staging_changed_during_preparation", self.prepare)
        self.assertFalse(self.output.exists())

    def test_metadata_validation_cannot_use_transient_bytes_different_from_audit_binding(self):
        path = self.target("core", ".pom")
        valid = path.read_bytes()
        original = valid.replace(b"<url>https://example.com/project</url>", b"", 1)
        self.save(path, original)
        initial_audit = bundle.BundleAuditor.result
        initial_validate = bundle.validate_pom

        def substitute_after_audit(inspector, *args, **kwargs):
            result = initial_audit(inspector, *args, **kwargs)
            self.save(path, valid)
            return result

        def restore_after_validation(raw):
            initial_validate(raw)
            self.save(path, original)

        try:
            with mock.patch.object(bundle.BundleAuditor, "result", substitute_after_audit), \
                    mock.patch.object(bundle, "validate_pom", restore_after_validation):
                self.assert_error("staging_changed_during_preparation", self.prepare)
        finally:
            self.save(path, original)
        self.assertFalse(self.output.exists())

    def test_output_parent_traversal_and_symlink_ancestors_are_rejected_before_writes(self):
        traversal = self.project / "build/unused/../review"
        self.assert_error("lexical_parent_path_rejected", lambda: self.prepare(traversal))
        outside = self.project / "outside"
        outside.mkdir()
        link = self.project / "build/linked"
        link.symlink_to(outside, target_is_directory=True)
        self.assert_error("symlink_path_rejected", lambda: self.prepare(link / "review"))
        self.assertFalse(any(outside.iterdir()))
        self.assert_error("output_must_be_below_build", lambda: self.prepare(outside / "review"))

    def test_symlinked_staging_and_payload_are_rejected(self):
        link = self.project / "build/staged-link"
        link.symlink_to(self.staging, target_is_directory=True)
        self.assert_error("symlink_path_rejected", lambda: bundle.prepare(link, self.group, self.version, self.output))
        path = self.target("core", ".jar")
        path.unlink()
        path.symlink_to(self.target("core-jvm", ".jar"))
        self.assert_error("staging_audit_failed", self.prepare)

    def test_archive_traversal_and_private_key_markers_fail_without_extraction(self):
        for entries, finding in (({"../escape.env": b"authored fixture"}, "unsafe_archive_entry_name_or_symlink"),
                                 ({"fixture.txt": b"-----BEGIN PGP PRIVATE KEY BLOCK-----"}, "private_key_or_configuration_payload")):
            with self.subTest(finding=finding):
                self.save(self.target("core", ".jar"), zipped({"META-INF/LICENSE": self.license, **entries}))
                self.refresh_module("core")
                error = self.assert_error("staging_audit_failed", self.prepare)
                self.assertIn(finding, error.details["findingCounts"])
        self.assertFalse((self.project / "escape.env").exists())

    def test_pinned_native_container_spans_preserve_notice_and_first_party_scans(self):
        payload = b"authored exact vendor archive /home/vendor-builder/object.o\0"
        member = "default/targets/ios_arm64/included/libonnxruntime.a"
        artifact, classifier = "adapter-onnx-ios-iosarm64", bundle.audit.NATIVE_BRIDGE_CLASSIFIER
        pins = {(self.group, artifact, classifier, member): (len(payload), hashlib.sha256(payload).hexdigest())}
        entries = {member: payload, "default/manifest": b"compiler_version=2.4.21",
                   "META-INF/NOTICE": b"Authored retained upstream notice."}
        with mock.patch.object(bundle.audit, "PINNED_VENDOR_ENTRIES", pins):
            inspector = bundle.BundleAuditor(self.staging, self.group, self.version)
            inspector.archive(zipped(entries, zipfile.ZIP_STORED), "authored-native.klib",
                              publication=(artifact, "klib", classifier), scan_container=True)
        self.assertFalse(inspector.findings)
        self.assertEqual(1, inspector.counts["verifiedVendorEntries"])
        self.assertEqual(sum(len(raw) for name, raw in entries.items() if name != member),
                         inspector.counts["scannedEntryBytes"])

    def test_pinned_vendor_span_cannot_hide_private_key_marker_outside_it(self):
        payload = b"authored exact vendor archive /home/vendor-builder/object.o\0"
        member = "default/targets/ios_arm64/included/libonnxruntime.a"
        artifact, classifier = "adapter-onnx-ios-iosarm64", bundle.audit.NATIVE_BRIDGE_CLASSIFIER
        pins = {(self.group, artifact, classifier, member): (len(payload), hashlib.sha256(payload).hexdigest())}
        # Deliberately authored marker, never real private-key material.
        entries = {member: payload, "META-INF/NOTICE": b"-----BEGIN PGP PRIVATE KEY BLOCK-----"}
        with mock.patch.object(bundle.audit, "PINNED_VENDOR_ENTRIES", pins):
            inspector = bundle.BundleAuditor(self.staging, self.group, self.version)
            inspector.archive(zipped(entries, zipfile.ZIP_STORED), "authored-native.klib",
                              publication=(artifact, "klib", classifier), scan_container=True)
        self.assertEqual(1, inspector.counts["verifiedVendorEntries"])
        self.assertTrue(any(row["classification"] == "private_key_or_configuration_payload"
                            and row["path"] == "authored-native.klib" for row in inspector.findings))

    def test_missing_real_documentation_is_a_hard_gate(self):
        path = self.target("core", "-javadoc.jar")
        path.unlink()
        for algorithm in bundle.audit.HASH_ALGORITHMS:
            Path(str(path) + "." + algorithm).unlink()
        error = self.assert_error("staging_audit_failed", self.prepare)
        self.assertIn("publication_missing_required_documentation", error.details["findingCounts"])
        self.assertFalse(self.output.exists())

    def test_missing_metadata_is_rejected_even_when_archive_audit_passes(self):
        path = self.target("core", ".pom")
        self.save(path, path.read_bytes().replace(b"<url>https://example.com/project</url>", b"", 1))
        self.assert_error("required_pom_metadata_missing", self.prepare)
        self.assertFalse(self.output.exists())

    def test_wrong_payload_digest_and_staged_signatures_fail(self):
        path = self.target("core", ".jar")
        original = path.read_bytes()
        path.write_bytes(original + b"changed")
        error = self.assert_error("staging_audit_failed", self.prepare)
        self.assertIn("missing_or_mismatched_checksum_sidecar", error.details["findingCounts"])
        self.save(path, original)
        Path(str(path) + ".asc").write_bytes(b"not an accepted signature input")
        error = self.assert_error("staging_audit_failed", self.prepare)
        self.assertIn("unexpected_release_publication_file", error.details["findingCounts"])

    def test_nonfinite_and_duplicate_json_are_rejected_in_sources_and_plans(self):
        for raw in (b'{"a":1,"a":2}', b'{"nested":{"a":1,"a":2}}', b'{"x":NaN}', b'{"x":Infinity}', b'{"x":-Infinity}', b'{"x":1e999}'):
            with self.subTest(raw=raw):
                with self.assertRaises(bundle.BundleError):
                    bundle.strict_json(raw)
        path = self.target("core", ".module")
        data = json.loads(path.read_bytes())
        data["unsupportedFiniteValue"] = float("nan")
        self.save(path, json.dumps(data).encode())
        self.assert_error("nonfinite_json_number", self.prepare)

    def test_checker_rejects_upload_ready_or_signed_claims_and_corrupted_zip(self):
        self.prepare()
        path = self.output / bundle.PLAN_NAME
        original = path.read_bytes()
        for key in bundle.CONTROLS:
            with self.subTest(key=key):
                data = json.loads(original)
                data["controls"][key] = True
                path.write_bytes(bundle.json_bytes(data))
                self.assert_error("upload_ready_or_signed_claim_rejected", lambda: bundle.check(self.output))
        path.write_bytes(original)
        archive = self.output / bundle.ZIP_NAME
        raw = bytearray(archive.read_bytes())
        raw[len(raw) // 2] ^= 1
        archive.write_bytes(raw)
        self.assert_error("bundle_digest_mismatch", lambda: bundle.check(self.output))

    def test_checker_rejects_malformed_json_and_extra_configuration_files(self):
        self.prepare()
        path = self.output / bundle.PLAN_NAME
        original = path.read_bytes()
        path.write_bytes(b'{"schemaVersion":1,"schemaVersion":1}')
        self.assert_error("duplicate_json_key", lambda: bundle.check(self.output))
        path.write_bytes(original)
        (self.output / ".env").write_bytes(b"authored extra fixture")
        self.assert_error("unexpected_review_directory_file", lambda: bundle.check(self.output))

    def test_checker_verifies_payload_digest_when_outer_zip_hash_is_updated(self):
        self.prepare()
        archive_path = self.output / bundle.ZIP_NAME
        forged = io.BytesIO()
        with zipfile.ZipFile(archive_path) as original, zipfile.ZipFile(forged, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as modified:
            for old in original.infolist():
                raw = original.read(old)
                if old.filename.endswith("core-1.0.0-alpha1.pom"):
                    raw = raw.replace(b"Fixture API", b"Changed API")
                entry = zipfile.ZipInfo(old.filename, date_time=old.date_time)
                entry.create_system, entry.compress_type, entry.external_attr = old.create_system, old.compress_type, old.external_attr
                modified.writestr(entry, raw, compresslevel=9)
        archive_path.write_bytes(forged.getvalue())
        plan_path = self.output / bundle.PLAN_NAME
        plan = json.loads(plan_path.read_bytes())
        plan["zip"].update(sha256=hashlib.sha256(forged.getvalue()).hexdigest(), sizeBytes=len(forged.getvalue()))
        plan_path.write_bytes(bundle.json_bytes(plan))
        self.assert_error("zip_payload_digest_mismatch", lambda: bundle.check(self.output))

    def test_checker_rejects_traversal_and_oversized_zip_entry_before_extraction(self):
        self.prepare()
        plan_path = self.output / bundle.PLAN_NAME
        original_plan = plan_path.read_bytes()
        plan = json.loads(original_plan)
        plan["inputs"]["records"][0]["path"] = "../escaped.env"
        plan_path.write_bytes(bundle.json_bytes(plan))
        self.assert_error("unsafe_member_path", lambda: bundle.check(self.output))
        self.assertFalse((self.project / "escaped.env").exists())
        plan_path.write_bytes(original_plan)
        archive_path = self.output / bundle.ZIP_NAME
        raw = bytearray(archive_path.read_bytes())
        central_offset = struct.unpack("<4s4H2LH", raw[-22:])[6]
        struct.pack_into("<I", raw, central_offset + 24, bundle.audit.MAX_ARTIFACT_BYTES + 1)
        archive_path.write_bytes(raw)
        plan = json.loads(original_plan)
        plan["zip"]["sha256"] = hashlib.sha256(raw).hexdigest()
        plan_path.write_bytes(bundle.json_bytes(plan))
        self.assert_error("zip_content_bound_exceeded", lambda: bundle.check(self.output))

    def test_checker_rechecks_zip_content_identity_and_symlinks_after_reaudit(self):
        self.prepare()
        archive = self.output / bundle.ZIP_NAME
        original = archive.read_bytes()
        initial_snapshot = bundle.snapshot_release
        replacement = self.project / "build/replacement.zip"
        for kind in ("content", "replacement", "symlink"):
            with self.subTest(kind=kind):
                def mutate_after_reaudit(*args, **kwargs):
                    result = initial_snapshot(*args, **kwargs)
                    if kind == "content":
                        changed = bytearray(original)
                        changed[len(changed) // 2] ^= 1
                        archive.write_bytes(changed)
                    else:
                        replacement.write_bytes(original)
                        if kind == "replacement":
                            replacement.replace(archive)
                        else:
                            archive.unlink()
                            archive.symlink_to(replacement)
                    return result

                try:
                    with mock.patch.object(bundle, "snapshot_release", side_effect=mutate_after_reaudit):
                        self.assert_error("symlink_path_rejected" if kind == "symlink" else "review_files_changed_during_check",
                                          lambda: bundle.check(self.output))
                finally:
                    if archive.is_symlink():
                        archive.unlink()
                    archive.write_bytes(original)

    def test_forged_central_directory_size_is_rejected_before_zipfile_allocation(self):
        plan = self.prepare()
        archive = self.output / bundle.ZIP_NAME
        raw = archive.read_bytes()
        end = list(struct.unpack("<4s4H2LH", raw[-22:]))
        padding = bytes(1024 * 1024)
        end[5] += len(padding)
        forged = raw[:-22] + padding + struct.pack("<4s4H2LH", *end)
        archive.write_bytes(forged)
        with mock.patch.object(bundle.zipfile, "ZipFile", side_effect=AssertionError("Unbounded central directory reached ZipFile")) as constructor:
            self.assert_error("invalid_zip_layout", lambda: bundle.verify_zip(
                archive, plan["inputs"]["records"], hashlib.sha256(forged).hexdigest()))
        constructor.assert_not_called()

    def test_public_https_rejects_private_aliases_without_dns_resolution(self):
        private = (
            "https://localhost./project", "https://app.localhost/project", "https://APP.LOCALHOST./project",
            "https://localhost\u3002/project", "https://app.local./project", "https://app.internal./project",
            "https://127.1/project", "https://127.0.1/project", "https://127.0.0.01/project",
            "https://0177.0.0.1/project", "https://0x7f000001/project", "https://0x7f.1/project",
            "https://2130706433/project", "https://%31%32%37.0.0.1/project", "https://10.0.0.1/project",
            "https://192.168.1.1/project", "https://169.254.169.254/project", "https://[::1]/project",
            "https://[::ffff:127.0.0.1]/project", "https://[fe80::1%25en0]/project", "https://[fd00::1]/project",
        )
        for value in private:
            with self.subTest(value=value):
                self.assertFalse(bundle.public_https(value))
        for value in ("https://example.com/project", "https://example.com./project", "https://github.com/example/project",
                      "https://www.apache.org/licenses/LICENSE-2.0.txt", "https://8.8.8.8/project",
                      "https://[2606:4700:4700::1111]/project", "https://b\u00fccher.example/project"):
            with self.subTest(value=value):
                self.assertTrue(bundle.public_https(value))

    def test_zip_mutation_at_constructor_cannot_expand_metadata_allocation(self):
        plan = self.prepare()
        archive = self.output / bundle.ZIP_NAME
        original = archive.read_bytes()
        end = list(struct.unpack("<4s4H2LH", original[-22:]))
        padding = bytes(1024 * 1024)
        end[5] += len(padding)
        forged = original[:-22] + padding + struct.pack("<4s4H2LH", *end)
        constructor = bundle.zipfile.ZipFile

        def mutate_then_construct(source, *args, **kwargs):
            self.assertIsInstance(source, bundle.ZipMetadataReader)
            # Initial EOCD validation and digest have already passed. The same
            # descriptor now sees a larger directory on ZipFile's second read.
            archive.write_bytes(forged)
            return constructor(source, *args, **kwargs)

        with mock.patch.object(bundle.zipfile, "ZipFile", side_effect=mutate_then_construct):
            self.assert_error("zip_metadata_read_bound_exceeded", lambda: bundle.verify_zip(
                archive, plan["inputs"]["records"], hashlib.sha256(original).hexdigest()))

    def test_private_url_aliases_cannot_pass_the_secondary_pom_gate(self):
        path = self.target("core", ".pom")
        original = path.read_bytes()
        for value in ("https://localhost./project", "https://app.localhost/project", "https://127.1/project"):
            with self.subTest(value=value):
                self.save(path, original.replace(b"https://example.com/project", value.encode(), 1))
                self.assert_error("invalid_pom_public_url", self.prepare)

    def test_bounds_and_snapshot_coordinates_fail_closed(self):
        self.assert_error("immutable_release_required", lambda: bundle.prepare(self.staging, self.group, "1.0-SNAPSHOT", self.output))
        with mock.patch.object(bundle, "MAX_SELECTED_BYTES", 1):
            self.assert_error("selected_input_bound_exceeded", self.prepare)
        with mock.patch.object(bundle, "MAX_FILES", 1):
            self.assert_error("selected_input_bound_exceeded", self.prepare)

    def test_cli_outputs_safe_summary_and_has_no_sign_or_upload_mode(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            status = bundle.main(["prepare", "--repository", str(self.staging), "--group", self.group,
                                  "--version", self.version, "--output", str(self.output)])
        self.assertEqual(0, status)
        self.assertFalse(json.loads(output.getvalue())["uploadReady"])
        self.assertNotIn(str(self.project), output.getvalue())
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            status = bundle.main(["check", "--directory", str(self.output)])
        self.assertEqual(0, status)
        self.assertEqual("valid-unsigned-review", json.loads(output.getvalue())["status"])
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            bundle.main(["sign"])


if __name__ == "__main__":
    unittest.main()
