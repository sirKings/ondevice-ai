"""Offline producer checks: authored source files and mocked build tools only."""

import contextlib
import hashlib
import io
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

import build_distribution_framework as producer


class ProducerTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.repo = self.root / "repo"
        self.repo.mkdir()
        self.output = self.root / "evidence"
        self.names = ["settings.gradle.kts", "build.gradle.kts", "gradle.properties", "gradlew", "LICENSE",
                      "gradle/libs.versions.toml", "core/src/commonMain/kotlin/Fixture.kt",
                      "sessions/src/commonMain/kotlin/Session.kt",
                      "structured-output/src/commonMain/kotlin/Schema.kt",
                      "validation/consumers/apple-kmp/build.gradle.kts",
                      "validation/consumers/apple-kmp/settings.gradle.kts",
                      "validation/consumers/apple-kmp/src/commonMain/kotlin/Consumer.kt",
                      "apple/scripts/build_distribution_framework.py", "apple/scripts/package_distribution.py"]
        for name in self.names:
            self.write(name, "// authored fixture\n")
        self.write("gradle/libs.versions.toml", '[versions]\nkotlin = "2.4.21"\n')
        self.staged_group = self.repo / "build/maven-staging-alpha/io/github/sirkings/ondeviceai"
        self.staged_file = self.staged_group / "core/0.1.0-alpha1/core-0.1.0-alpha1.klib"
        self.staged_file.parent.mkdir(parents=True)
        self.staged_file.write_bytes(b"authored staged artifact fixture")
        self.gradles = []
        self.gradle_returncode = 0
        self.gradle_effect = None
        self.private_marker = b"/private/authored-fixture-workspace/private-build-detail\n"
        self.revision = "a" * 40
        self.xcode = "Xcode 27.2\nBuild version 18C100\n"
        self.module = SimpleNamespace(framework_tree=mock.Mock(return_value=([], "f" * 64)))
        self.spec = SimpleNamespace(loader=SimpleNamespace(exec_module=mock.Mock()))
        self.start_patch(producer.subprocess, "run", side_effect=self.run_tool)
        self.start_patch(producer.subprocess, "check_output", side_effect=self.check_output)
        self.start_patch(producer.importlib.util, "spec_from_file_location", return_value=self.spec)
        self.start_patch(producer.importlib.util, "module_from_spec", return_value=self.module)

    def start_patch(self, target, name, **kwargs):
        patch = mock.patch.object(target, name, **kwargs)
        result = patch.start()
        self.addCleanup(patch.stop)
        return result

    def write(self, name, value):
        path = self.repo / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(value)
        return path

    def run_tool(self, command, **kwargs):
        if command[:1] == ["git"]:
            self.assertEqual(["git", "-C", str(self.repo), "ls-files", "-z", "--cached", "--others", "--exclude-standard"], command)
            return subprocess.CompletedProcess(command, 0, stdout=("\0".join(self.names) + "\0").encode())
        self.assertEqual(str(self.repo / "gradlew"), command[0], "Only the mocked Gradle command may execute")
        self.gradles.append((command, kwargs))
        kwargs["stdout"].write(self.private_marker)
        kwargs["stdout"].flush()
        if self.gradle_effect:
            self.gradle_effect()
        return subprocess.CompletedProcess(command, self.gradle_returncode)

    def check_output(self, command, **kwargs):
        if command == ["git", "-C", str(self.repo), "rev-parse", "HEAD"]:
            return self.revision + "\n"
        if command == ["xcodebuild", "-version"]:
            return self.xcode
        if command == ["/usr/libexec/java_home", "-v", "17"]:
            return "/private/authored-jdk-17\n"
        self.fail("Unexpected tool invocation")

    def test_standalone_plan_requires_explicit_release_task_and_alpha_coordinates(self):
        selected = producer.plan("standalone", self.repo)
        self.assertEqual(":apple-bindings:assembleOnDeviceAIReleaseXCFramework", selected["task"])
        self.assertEqual(selected["task"], selected["command"][-1])
        self.assertIn("--offline", selected["command"])
        self.assertIn("-Prelease.group=io.github.sirkings.ondeviceai", selected["command"])
        self.assertIn("-Prelease.version=0.1.0-alpha1", selected["command"])
        self.assertNotIn("-p", selected["command"])
        self.assertNotIn("Debug", " ".join(selected["command"]))
        self.assertEqual(self.repo / "apple-bindings/build/XCFrameworks/release/OnDeviceAI.xcframework", selected["framework"])

    def test_alpha2_selection_controls_both_gradle_and_recorded_provenance(self):
        result = producer.build("standalone", self.output, self.repo, version="0.1.0-alpha2")
        self.assertEqual("0.1.0-alpha2", result["version"])
        self.assertIn("-Prelease.version=0.1.0-alpha2", self.gradles[0][0])
        self.assertNotIn("-Prelease.version=0.1.0-alpha1", self.gradles[0][0])
        self.assertEqual(result, json.loads((self.output / "provenance.json").read_text()))

    def test_unapproved_versions_are_rejected_before_build_or_output_creation(self):
        for version in ("0.1.0-alpha3", "0.2.0", "0.1.0-alpha2/other", None):
            with self.subTest(version=version), self.assertRaisesRegex(producer.ProducerError, "Unsupported release version"):
                producer.build("standalone", self.output, self.repo, version=version)
        self.assertFalse(self.output.exists())
        self.assertFalse(self.gradles)

    def test_kmp_plan_selects_independent_project_and_exclusive_alpha_staging(self):
        selected = producer.plan("kmp", self.repo)
        project = self.repo / "validation/consumers/apple-kmp"
        self.assertEqual(project, selected["project"])
        self.assertEqual("assembleOnDeviceAIReleaseXCFramework", selected["task"])
        self.assertEqual(str(project), selected["command"][selected["command"].index("-p") + 1])
        self.assertIn("-PconsumerSdkGroup=io.github.sirkings.ondeviceai", selected["command"])
        self.assertIn("-PconsumerSdkVersion=0.1.0-alpha1", selected["command"])
        self.assertIn("-PconsumerStagingDirectory=" + str(self.repo / "build/maven-staging-alpha"), selected["command"])
        self.assertFalse(any(argument.startswith("-Prelease.") for argument in selected["command"]))
        self.assertEqual("app-owned", selected["role"])
        self.assertEqual("dev.ondevice.ai.validation", selected["group"])

    def test_input_selection_is_sorted_deduplicated_and_hashes_new_source_bytes(self):
        self.write("README.md", "authored unrelated markdown\n")
        self.write("apple/Sources/Fixture.swift", "// authored unrelated Swift\n")
        self.write("core/src/commonTest/kotlin/TestOnly.kt", "// test-only source\n")
        first = producer.source_inputs(self.repo)
        self.assertEqual([path.as_posix() for path in sorted({Path(entry["path"]) for entry in first})],
                         [entry["path"] for entry in first])
        self.assertNotIn("README.md", {entry["path"] for entry in first})
        self.assertNotIn("apple/Sources/Fixture.swift", {entry["path"] for entry in first})
        self.assertNotIn("core/src/commonTest/kotlin/TestOnly.kt", {entry["path"] for entry in first})
        self.assertEqual(first, producer.source_inputs(self.repo))
        name = "runtime/src/commonMain/kotlin/NewUntrackedSource.kt"
        self.write(name, "package authored\nclass NewSource\n")
        self.names.append(name)
        second = producer.source_inputs(self.repo)
        entry = next(item for item in second if item["path"] == name)
        self.assertEqual(hashlib.sha256((self.repo / name).read_bytes()).hexdigest(), entry["sha256"])
        self.assertNotEqual(hashlib.sha256(producer.canonical(first)).hexdigest(), hashlib.sha256(producer.canonical(second)).hexdigest())

    def test_ignored_main_sources_and_non_kotlin_resource_bytes_are_fingerprinted(self):
        self.write(".gitignore", "Ignored.kt\n")
        name = "core/src/commonMain/kotlin/Ignored.kt"
        self.write(name, "// physically present, intentionally absent from git mock\n")
        resource = "core/src/commonMain/resources/authored.json"
        self.write(resource, '{"fixture":true}\n')
        inputs = producer.source_inputs(self.repo)
        paths = {entry["path"] for entry in inputs}
        self.assertIn(name, paths)
        self.assertIn(resource, paths)
        self.assertIn("apple/scripts/build_distribution_framework.py", paths)
        self.assertIn("apple/scripts/package_distribution.py", paths)
        self.assertIn("LICENSE", paths)

    def test_relevant_symlink_and_oversize_source_inputs_fail_closed(self):
        name = "core/src/commonMain/kotlin/Fixture.kt"
        path = self.repo / name
        path.unlink()
        target = self.write("authored-external.txt", "authored\n")
        path.symlink_to(target)
        with self.assertRaisesRegex(producer.ProducerError, "symlinks"):
            producer.source_inputs(self.repo)
        path.unlink()
        with path.open("wb") as source:
            source.truncate(8 * 1024 * 1024 + 1)
        with self.assertRaisesRegex(producer.ProducerError, "Invalid producer input"):
            producer.source_inputs(self.repo)

    def test_kmp_staged_inputs_bind_only_selected_group_and_missing_stage_fails(self):
        inputs = producer.source_inputs(self.repo, mode="kmp")
        staged_path = self.staged_file.relative_to(self.repo).as_posix()
        self.assertIn(staged_path, {entry["path"] for entry in inputs})
        self.assertNotIn(staged_path, {entry["path"] for entry in producer.source_inputs(self.repo)})
        self.write("build/maven-staging-alpha/other/group/ignored.jar", "not selected\n")
        self.assertEqual(inputs, producer.source_inputs(self.repo, mode="kmp"))
        shutil.rmtree(self.staged_group)
        with self.assertRaises(producer.ProducerError):
            producer.source_inputs(self.repo, mode="kmp")

    def test_mutating_selected_kmp_artifact_during_build_prevents_success(self):
        self.gradle_effect = lambda: self.staged_file.write_bytes(b"changed staged artifact bytes")
        with self.assertRaisesRegex(producer.ProducerError, "inputs changed"):
            producer.build("kmp", self.output, self.repo)
        self.assertFalse((self.output / "provenance.json").exists())
        self.module.framework_tree.assert_not_called()

    def test_standalone_success_binds_framework_inputs_log_and_public_tool_versions(self):
        expected_inputs = producer.source_inputs(self.repo)
        result = producer.build("standalone", self.output, self.repo)
        self.assertEqual("RELEASE", result["buildType"])
        self.assertEqual("standalone", result["role"])
        self.assertEqual("worktree_candidate_over_revision", result["sourceState"])
        self.assertEqual(self.revision, result["sourceRevision"])
        self.assertEqual("f" * 64, result["frameworkTreeSha256"])
        self.assertEqual("2.4.21", result["kotlinVersion"])
        self.assertEqual("18C100", result["xcodeBuild"])
        self.assertEqual(hashlib.sha256(producer.canonical(expected_inputs)).hexdigest(), result["sourceInputsSha256"])
        self.assertEqual(hashlib.sha256(self.private_marker).hexdigest(), result["buildLogSha256"])
        self.assertEqual(len(self.private_marker), result["buildLogSizeBytes"])
        self.assertEqual(self.private_marker, (self.output / "build.log").read_bytes())
        self.assertEqual(expected_inputs, json.loads((self.output / "source-inputs.json").read_text()))
        self.assertEqual(result, json.loads((self.output / "provenance.json").read_text()))
        self.assertNotIn(str(self.root), json.dumps(result))
        self.assertNotIn("private-build-detail", json.dumps(result))
        self.assertEqual(0o700, self.output.stat().st_mode & 0o777)
        self.module.framework_tree.assert_called_once_with(self.repo / "apple-bindings/build/XCFrameworks/release/OnDeviceAI.xcframework")
        self.assertEqual(1, len(self.gradles))
        _, arguments = self.gradles[0]
        self.assertEqual(self.repo, arguments["cwd"])
        self.assertEqual("/private/authored-jdk-17", arguments["env"]["JAVA_HOME"])
        self.assertEqual(subprocess.STDOUT, arguments["stderr"])
        self.assertFalse(arguments["check"])
        self.assertGreater(arguments["timeout"], 0)

    def test_kmp_provenance_keeps_app_identity_and_selected_sdk_coordinates(self):
        result = producer.build("kmp", self.output, self.repo)
        self.assertEqual("app-owned", result["role"])
        self.assertEqual("dev.ondevice.ai.validation", result["group"])
        self.assertEqual({"group": "io.github.sirkings.ondeviceai", "version": "0.1.0-alpha1"}, result["sdkCoordinates"])
        self.assertEqual(["ios-arm64", "ios-arm64-simulator"], result["targetPlatforms"])

    def test_failed_gradle_retains_private_log_but_cannot_emit_provenance(self):
        self.gradle_returncode = 1
        with self.assertRaisesRegex(producer.ProducerError, "Release framework build failed"):
            producer.build("standalone", self.output, self.repo)
        self.assertEqual(self.private_marker, (self.output / "build.log").read_bytes())
        self.assertFalse((self.output / "provenance.json").exists())
        self.module.framework_tree.assert_not_called()

    def test_mutation_during_build_prevents_success_evidence(self):
        self.gradle_effect = lambda: self.write("core/src/commonMain/kotlin/Fixture.kt", "// changed during build\n")
        with self.assertRaisesRegex(producer.ProducerError, "inputs changed"):
            producer.build("standalone", self.output, self.repo)
        self.assertTrue((self.output / "build.log").is_file())
        self.assertFalse((self.output / "provenance.json").exists())
        self.module.framework_tree.assert_not_called()

    def test_build_timeout_and_invalid_framework_do_not_emit_success_evidence(self):
        def timeout():
            raise subprocess.TimeoutExpired("authored-gradle", 1200)
        self.gradle_effect = timeout
        with self.assertRaises(subprocess.TimeoutExpired):
            producer.build("standalone", self.output, self.repo)
        self.assertFalse((self.output / "provenance.json").exists())
        self.gradle_effect = None
        self.module.framework_tree.side_effect = ValueError("authored-invalid-framework")
        with self.assertRaisesRegex(ValueError, "authored-invalid-framework"):
            producer.build("standalone", self.root / "second-output", self.repo)
        self.assertFalse((self.root / "second-output/provenance.json").exists())

    def test_existing_output_is_preserved_without_invoking_build_tools(self):
        self.output.mkdir()
        marker = self.output / "keep.txt"
        marker.write_text("keep\n")
        with self.assertRaisesRegex(producer.ProducerError, "must be new"):
            producer.build("standalone", self.output, self.repo)
        self.assertEqual("keep\n", marker.read_text())
        self.assertEqual([], self.gradles)

    def test_symlink_output_and_symlink_parent_are_rejected_before_build(self):
        target = self.root / "target"
        target.mkdir()
        self.output.symlink_to(target, target_is_directory=True)
        with self.assertRaisesRegex(producer.ProducerError, "regular parents"):
            producer.build("standalone", self.output, self.repo)
        self.output.unlink()
        linked_parent = self.root / "linked-parent"
        linked_parent.symlink_to(target, target_is_directory=True)
        with self.assertRaisesRegex(producer.ProducerError, "regular parents"):
            producer.build("standalone", linked_parent / "new-output", self.repo)
        self.assertEqual([], self.gradles)
        self.assertFalse((target / "new-output").exists())

    def test_invalid_revision_or_tool_version_cannot_create_candidate_evidence(self):
        self.revision = "branch-name"
        with self.assertRaisesRegex(producer.ProducerError, "source revision"):
            producer.build("standalone", self.output, self.repo)
        self.assertFalse(self.output.exists())
        self.revision = "a" * 40
        self.xcode = "Xcode unknown\nprivate-install-path\n"
        with self.assertRaisesRegex(producer.ProducerError, "Xcode build version"):
            producer.build("standalone", self.output, self.repo)
        self.assertFalse(self.output.exists())

    def test_main_reports_only_small_public_success_or_sanitized_failure(self):
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(producer, "build", return_value={"role": "standalone", "frameworkTreeSha256": "f" * 64}), \
                contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            self.assertEqual(0, producer.main(["standalone", "--output", str(self.output)]))
        self.assertEqual({"role": "standalone", "buildType": "RELEASE", "frameworkTreeSha256": "f" * 64}, json.loads(stdout.getvalue()))
        self.assertEqual("", stderr.getvalue())
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(producer, "build", side_effect=producer.ProducerError(str(self.root))), \
                contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            self.assertEqual(1, producer.main(["standalone", "--output", str(self.output)]))
        self.assertEqual("", stdout.getvalue())
        self.assertNotIn(str(self.root), stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
