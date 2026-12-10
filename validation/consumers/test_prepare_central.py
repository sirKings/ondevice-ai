"""Offline consumer-preparation isolation and input-binding checks; no Gradle/network."""

import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path
import shutil
import stat
import tempfile
import unittest
from unittest import mock

import prepare_central as prepare


class CentralConsumerTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve() / "project"
        self.root.mkdir()
        (self.root / "build").mkdir()
        self.policy = self.root / "validation/releases/signing-policy.json"
        paths = ["validation/releases/signing-policy.json", "gradle/libs.versions.toml", *prepare.WRAPPER_FILES]
        for project in prepare.PROJECTS:
            paths += ["validation/consumers/" + project + "/" + name
                      for name in ("build.gradle.kts", *prepare.SOURCES[project])]
        self.originals = {}
        for name in paths:
            raw = (prepare.ROOT / name).read_bytes()
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(raw)
            self.originals[name] = raw
        patch = mock.patch.object(prepare, "ROOT", self.root)
        patch.start()
        self.addCleanup(patch.stop)
        self.output = self.root / "build/central-consumers"

    def create(self, output=None):
        return prepare.prepare(self.policy, output or self.output)

    def error(self, classification, operation):
        with self.assertRaises(prepare.bounds.BundleError) as raised:
            operation()
        self.assertEqual(classification, raised.exception.classification)

    def plan(self):
        return json.loads((self.output / prepare.PLAN_NAME).read_bytes())

    def save_changed_copy(self, name, data):
        (self.output / name).write_bytes(data)
        plan = self.plan()
        row = next(row for row in plan["files"] if row["path"] == name)
        row.update(sizeBytes=len(data), sha256=hashlib.sha256(data).hexdigest())
        (self.output / prepare.PLAN_NAME).write_bytes(prepare.bounds.json_bytes(plan))

    def test_independent_projects_public_origin_exact_gav_and_guava_graphs(self):
        plan = self.create()
        self.assertEqual(plan, prepare.check(self.output))
        self.assertEqual(26, len(plan["files"]))
        self.assertEqual(prepare.expected_names(), {row["path"] for row in plan["files"]})
        self.assertTrue(all(value is False for value in plan["controls"].values()))
        self.assertNotIn(str(self.root), json.dumps(plan))
        for project in prepare.PROJECTS:
            root = self.output / project
            settings = (root / "settings.gradle.kts").read_text()
            build = (root / "build.gradle.kts").read_text()
            self.assertIn('url = uri("https://repo.maven.apache.org/maven2")', settings)
            self.assertIn('filter { includeGroup("io.github.sirkings.ondeviceai") }', settings)
            self.assertNotIn("../", settings)
            for forbidden in ("maven-staging", "mavenLocal", "includeBuild", "project(", "0.1.0-SNAPSHOT"):
                self.assertNotIn(forbidden, settings + build)
            self.assertEqual(self.originals["gradle/libs.versions.toml"], (root / "version-catalog.toml").read_bytes())
            self.assertEqual(0o700, stat.S_IMODE((root / "gradlew").stat().st_mode))
            for name in prepare.WRAPPER_FILES:
                self.assertEqual(self.originals[name], (root / name).read_bytes())
        android = (self.output / "android/build.gradle.kts").read_text()
        self.assertIn('val publishedSdkVersion = "0.1.0-alpha1"', android)
        self.assertIn('dependencies.add(isolated.name, "io.github.sirkings.ondeviceai:$adapter:$publishedSdkVersion")', android)
        self.assertIn('it.group == "io.github.sirkings.ondeviceai"', android)
        self.assertIn("it.version == publishedSdkVersion", android)
        for name, raw in self.originals.items():
            self.assertEqual(raw, (self.root / name).read_bytes())

    def test_gav_is_selected_from_the_copied_policy_not_fixture_defaults(self):
        policy = json.loads(self.policy.read_bytes())
        policy.update(group="io.example.sdk", version="1.2.3-beta2")
        self.policy.write_bytes(prepare.bounds.json_bytes(policy))
        plan = self.create()
        self.assertEqual(("io.example.sdk", "1.2.3-beta2"), (plan["group"], plan["version"]))
        for project in prepare.PROJECTS:
            source = (self.output / project / "build.gradle.kts").read_text()
            self.assertIn("io.example.sdk:", source)
            self.assertIn("1.2.3-beta2", source)
            self.assertNotIn("0.1.0-SNAPSHOT", source)
        self.assertEqual(plan, prepare.check(self.output))

    def test_prepared_check_reads_no_original_fixture_catalog_wrapper_or_policy(self):
        plan = self.create()
        digest = hashlib.sha256(prepare.bounds.json_bytes(plan)).hexdigest()
        shutil.rmtree(self.root / "validation")
        shutil.rmtree(self.root / "gradle")
        (self.root / "gradlew").unlink()
        (self.root / "gradlew.bat").unlink()
        with mock.patch.object(prepare, "read_file", side_effect=AssertionError("No source-checkout dependency")):
            self.assertEqual(plan, prepare.check(self.output, digest))

    def test_invalid_or_secret_bearing_policy_fails_before_output(self):
        original = json.loads(self.policy.read_bytes())
        variants = [{**original, "group": 'io.example");evil('}, {**original, "version": "1.0.0-SNAPSHOT"},
                    {**original, "version": '1.0.0\";evil'}, {**original, "password": "authored not-for-copy fixture"},
                    {**original, "schemaVersion": True}]
        for value in variants:
            with self.subTest(value=value):
                self.policy.write_bytes(prepare.bounds.json_bytes(value))
                with self.assertRaises(prepare.bounds.BundleError):
                    self.create()
                self.assertFalse(self.output.exists())

    def test_fixture_sdk_project_or_composite_fallback_is_not_carried_over(self):
        target = self.root / "validation/consumers/jvm/build.gradle.kts"
        raw = target.read_bytes()
        for injected in ('\ndependencies { implementation(project(":runtime")) }\n',
                         '\nincludeBuild("../../../sdk")\n', '\nrepositories { mavenLocal() }\n'):
            target.write_bytes(raw + injected.encode())
            self.error("consumer_sdk_fallback_or_identity_mismatch", self.create)
            self.assertFalse(self.output.exists())

    def test_changed_public_repository_and_guava_graph_rejected_even_with_updated_copy_hash(self):
        self.create()
        name = "jvm/settings.gradle.kts"
        original = (self.output / name).read_bytes()
        self.save_changed_copy(name, original.replace(prepare.CENTRAL.encode(), b"https://example.com/fallback"))
        self.error("consumer_public_repository_mismatch", lambda: prepare.check(self.output))
        self.save_changed_copy(name, original)
        name = "android/build.gradle.kts"
        raw = (self.output / name).read_bytes()
        self.save_changed_copy(name, raw.replace(b'it.group == "io.github.sirkings.ondeviceai"', b'it.group == "dev.ondevice.ai"'))
        self.error("consumer_guava_graph_identity_mismatch", lambda: prepare.check(self.output))

    def test_copied_file_changes_missing_wrapper_and_extra_files_fail(self):
        self.create()
        target = self.output / "jvm/version-catalog.toml"
        raw = target.read_bytes()
        target.write_bytes(raw + b"\n")
        self.error("consumer_file_binding_mismatch", lambda: prepare.check(self.output))
        target.write_bytes(raw)
        target = self.output / "kmp/gradle/wrapper/gradle-wrapper.jar"
        raw = target.read_bytes()
        target.unlink()
        self.error("unexpected_workspace_entry", lambda: prepare.check(self.output))
        target.write_bytes(raw)
        (self.output / "android/local.properties").write_bytes(b"must not become an input")
        self.error("unexpected_workspace_entry", lambda: prepare.check(self.output))

    def test_existing_output_traversal_and_symlink_do_not_clobber(self):
        self.output.mkdir()
        marker = self.output / "marker"
        marker.write_bytes(b"preserve")
        self.error("consumer_output_must_be_new", self.create)
        self.assertEqual(b"preserve", marker.read_bytes())
        self.error("lexical_parent_path_rejected", lambda: self.create(self.root / "build/../outside"))
        outside = self.root / "outside"
        outside.mkdir()
        (self.root / "build/link").symlink_to(outside, target_is_directory=True)
        self.error("symlink_path_rejected", lambda: self.create(self.root / "build/link/output"))
        self.assertFalse(any(outside.iterdir()))

    def test_source_change_during_copy_rejects_and_removes_owned_output(self):
        original = prepare.directories.Directory.create_file
        changed = False

        def mutate(directory, name):
            nonlocal changed
            if directory.path == self.output and not changed:
                changed = True
                with (self.root / "gradle/libs.versions.toml").open("ab") as target:
                    target.write(b"\n")
            return original(directory, name)

        with mock.patch.object(prepare.directories.Directory, "create_file", mutate):
            self.error("consumer_source_changed_during_preparation", self.create)
        self.assertTrue(changed)
        self.assertFalse(self.output.exists())

    def test_output_parent_replacement_does_not_write_outside_build(self):
        self.output = self.root / "build/parent/consumers"
        outside = self.root / "outside"
        outside.mkdir()
        original = prepare.directories.Directory.create_file
        changed = False

        def mutate(directory, name):
            nonlocal changed
            if directory.path == self.output and not changed:
                changed = True
                self.output.parent.rename(self.output.parent.with_name("original-parent"))
                self.output.parent.symlink_to(outside, target_is_directory=True)
            return original(directory, name)

        with mock.patch.object(prepare.directories.Directory, "create_file", mutate), self.assertRaises(prepare.bounds.BundleError):
            self.create()
        self.assertTrue(changed)
        self.assertFalse(any(outside.iterdir()))

    def test_oversized_source_and_symlink_sources_fail_before_output(self):
        target = self.root / "gradle/libs.versions.toml"
        raw = target.read_bytes()
        target.write_bytes(b"x" * (prepare.MAX_FILE_BYTES + 1))
        self.error("workspace_file_bound_exceeded", self.create)
        self.assertFalse(self.output.exists())
        target.unlink()
        outside = self.root / "catalog-copy"
        outside.write_bytes(raw)
        target.symlink_to(outside)
        self.error("symlink_path_rejected", self.create)

    def test_reviewed_plan_digest_and_duplicate_json_controls_are_checked(self):
        plan = self.create()
        digest = hashlib.sha256(prepare.bounds.json_bytes(plan)).hexdigest()
        self.assertEqual(plan, prepare.check(self.output, digest))
        self.error("consumer_plan_digest_mismatch", lambda: prepare.check(self.output, "0" * 64))
        changed = copy.deepcopy(plan)
        changed["controls"]["buildExecuted"] = True
        path = self.output / prepare.PLAN_NAME
        path.write_bytes(prepare.bounds.json_bytes(changed))
        self.error("invalid_consumer_plan", lambda: prepare.check(self.output))
        path.write_bytes(prepare.bounds.json_bytes(plan).replace(b'"schemaVersion": 1', b'"schemaVersion": 1, "schemaVersion": 1'))
        self.error("duplicate_json_key", lambda: prepare.check(self.output))

    def test_cli_summary_never_resolves_or_runs_gradle(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = prepare.main(["prepare", "--policy", str(self.policy), "--output", str(self.output)])
        self.assertEqual(0, code)
        result = json.loads(output.getvalue())
        self.assertEqual("prepared_not_executed", result["status"])
        self.assertNotIn(str(self.root), output.getvalue())
        self.assertTrue(all(value is False for value in result["controls"].values()))


if __name__ == "__main__":
    unittest.main()
