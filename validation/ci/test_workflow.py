"""Offline structural checks using Ruby's standard-library safe YAML parser.

Requires Ruby's standard YAML library; a missing parser fails this check.
No third-party Python parser or package installation is needed.
"""

import ast
import json
from pathlib import Path
import re
import subprocess
import unittest


ROOT = Path(__file__).resolve().parents[2]
PARSER = r'''
require "yaml"
require "json"
def unique_keys(node)
  if node.is_a?(Psych::Nodes::Mapping)
    keys = node.children.each_slice(2).map { |key, _| key.value }
    raise "Duplicate YAML key" if keys.uniq.length != keys.length
  end
  if node.respond_to?(:children) && node.children
    node.children.each { |child| unique_keys(child) }
  end
end
unique_keys(Psych.parse_file(ARGV[0]))
puts JSON.generate(YAML.safe_load_file(ARGV[0], permitted_classes: [], permitted_symbols: [], aliases: false))
'''


def load_yaml(path):
    raw = subprocess.check_output(["ruby", "-e", PARSER, str(path)], stderr=subprocess.PIPE, timeout=10)
    return json.loads(raw)


def normalize(text):
    return " ".join(line for line in text.split() if line != "\\")


class WorkflowPolicyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = load_yaml(ROOT / ".github/workflows/ci.yml")
        cls.dependabot = load_yaml(ROOT / ".github/dependabot.yml")

    def test_every_trigger_uses_job_conditions_instead_of_path_filters(self):
        # Psych follows YAML1.1 and represents the unquoted GitHub `on` key as true.
        triggers = self.workflow.get("on", self.workflow.get("true"))
        self.assertEqual(set(triggers), {"push", "pull_request", "workflow_dispatch"})
        for event in ["push", "pull_request"]:
            self.assertFalse({"paths", "paths-ignore"} & set(triggers[event] or {}))
        force = triggers["workflow_dispatch"]["inputs"]["force_full"]
        self.assertEqual(force["type"], "boolean")
        self.assertIs(force["default"], True)

    def test_validation_runs_unconditionally_and_gates_both_heavy_jobs(self):
        jobs = self.workflow["jobs"]
        self.assertEqual(set(jobs), {"validation", "shared-tests", "apple-tests"})
        validation = jobs["validation"]
        self.assertEqual(validation["runs-on"], "ubuntu-latest")
        self.assertNotIn("if", validation)
        self.assertNotIn("needs", validation)
        self.assertEqual(validation["outputs"]["run-heavy"], "${{ steps.scope.outputs.run-heavy }}")
        for name in ["shared-tests", "apple-tests"]:
            self.assertEqual(jobs[name]["needs"], "validation")
            self.assertEqual(jobs[name]["if"], "${{ needs.validation.outputs.run-heavy == 'true' }}")

    def test_docs_cannot_cancel_full_verification_before_or_after_heavy_jobs_start(self):
        self.assertNotIn("concurrency", self.workflow)
        jobs = self.workflow["jobs"]
        self.assertNotIn("concurrency", jobs["validation"])
        groups = set()
        for name in ["shared-tests", "apple-tests"]:
            self.assertEqual(jobs[name]["if"], "${{ needs.validation.outputs.run-heavy == 'true' }}")
            selected = jobs[name]["concurrency"]
            self.assertIs(selected["cancel-in-progress"], True)
            self.assertIn("${{ github.ref }}", selected["group"])
            self.assertIn("${{ github.workflow }}", selected["group"])
            groups.add(selected["group"])
        self.assertEqual(len(groups), 2)

    def test_secret_guard_checks_the_selected_commit_and_reachable_history_on_docs_too(self):
        steps = self.workflow["jobs"]["validation"]["steps"]
        checkout = next(step for step in steps if step.get("uses", "").startswith("actions/checkout@"))
        self.assertEqual(checkout["with"]["fetch-depth"], 0)
        guard = next(step for step in steps if "validation/security/guard.py" in step.get("run", ""))
        self.assertNotIn("if", guard)
        self.assertIn("--repo . --revision HEAD", guard["run"])
        self.assertIn("$GITHUB_RUN_ID-$GITHUB_RUN_ATTEMPT", guard["run"])
        self.assertNotIn("--offline", guard["run"])
        classifier = next(step for step in steps if step.get("id") == "scope")
        fixtures = next(step for step in steps if "-m unittest" in step.get("run", ""))
        self.assertLess(steps.index(guard), steps.index(classifier))
        self.assertLess(steps.index(guard), steps.index(fixtures))

    def test_scope_inputs_are_quoted_environment_values(self):
        steps = self.workflow["jobs"]["validation"]["steps"]
        selected = next(step for step in steps if step.get("id") == "scope")
        self.assertEqual(selected["env"]["CI_EVENT_NAME"], "${{ github.event_name }}")
        self.assertIn("pull_request.base.sha", selected["env"]["CI_BASE_SHA"])
        self.assertIn("pull_request.head.sha", selected["env"]["CI_HEAD_SHA"])
        for name in ["CI_EVENT_NAME", "CI_BASE_SHA", "CI_HEAD_SHA", "CI_FORCE_FULL", "GITHUB_OUTPUT"]:
            self.assertIn('"$' + name + '"', selected["run"])
        self.assertNotIn("${{", selected["run"])

    def test_offline_python_suites_are_not_duplicated_in_heavy_jobs(self):
        commands = "\n".join(step.get("run", "") for job in self.workflow["jobs"].values() for step in job["steps"])
        cheap = "\n".join(step.get("run", "") for step in self.workflow["jobs"]["validation"]["steps"])
        for suite in ["validation/ci", "validation/embeddings", "apple/scripts", "samples/android", "validation/device",
                      "validation/text-models", "validation/consumers", "validation/consumers/apple-swift",
                      "validation/security", "validation/dependencies",
                      "validation/notices", "validation/releases"]:
            command = "python3 -m unittest discover -s " + suite + " -p 'test_*.py'"
            self.assertEqual(commands.count(command), 1)
            self.assertIn(command, cheap)

    def test_read_only_permissions_pinned_actions_and_failures_are_preserved(self):
        self.assertEqual(self.workflow["permissions"], {"contents": "read"})
        for job in self.workflow["jobs"].values():
            self.assertNotIn("permissions", job)
            self.assertNotIn("continue-on-error", job)
            for step in job["steps"]:
                self.assertNotIn("continue-on-error", step)
                if "uses" in step:
                    self.assertRegex(step["uses"], r"@[a-f0-9]{40}$")

    def test_only_guard_job_fetches_full_history_and_no_job_persists_git_credentials(self):
        for name, job in self.workflow["jobs"].items():
            checkout = next(step for step in job["steps"] if step.get("uses", "").startswith("actions/checkout@"))
            self.assertIs(checkout["with"]["persist-credentials"], False)
            self.assertEqual(checkout["with"].get("fetch-depth", 1), 0 if name == "validation" else 1)
            # Scope/guard/staging/consumer commands use local Git or public dependency
            # reads; they do not require authenticated Git after checkout.
            for step in job["steps"]:
                command = step.get("run", "")
                self.assertNotRegex(command, r"\bgit\s+(?:fetch|pull|push|clone)\b")
                self.assertNotIn("${{ secrets.", command)
                self.assertNotIn("GITHUB_TOKEN", step.get("env", {}))

    def test_existing_heavy_verification_commands_remain(self):
        commands = {name: " ".join(normalize(step.get("run", "")) for step in self.workflow["jobs"][name]["steps"])
                    for name in ["shared-tests", "apple-tests"]}
        shared = [
            "jvmTest testAndroidHostTest ktlintCheck checkKotlinAbi koverXmlReport koverVerify",
            ":session-storage-sqldelight:verifySqlDelightMigration",
            ":retrieval-storage-sqldelight:verifySqlDelightMigration",
            "-PembeddingAcceptance=true :adapter-onnx:compileAndroidHostTest :adapter-onnx:ktlintCheck",
            "-p validation/embeddings/android :app:compileDebugAndroidTestKotlin :app:ktlintCheck",
            ":sample-android:testAutomationDebugUnitTest :sample-android:testQwenDebugUnitTest",
            ":sample-android:assembleDemoDebug :sample-android:assembleQwenDebug",
            ":sample-android:compileAutomationDebugAndroidTestKotlin :sample-android:ktlintCheck",
            ":sample-cmp-shared:testAndroidHostTest",
            ":sample-cmp-android:assembleDebug :sample-cmp-android:compileDebugAndroidTestKotlin",
            ":sample-cmp-shared:ktlintCheck :sample-cmp-android:ktlintCheck",
            "-PsampleLargerModelTests=true -PsampleModelTests=false",
            "-PsampleBenchmarkTests=true -PsampleModelTests=false -PsampleLargerModelTests=false",
            ":sample-android:assembleAutomationBenchmark :sample-android:assembleAutomationBenchmarkAndroidTest",
        ]
        apple = [
            "iosSimulatorArm64Test compileKotlinIosArm64 checkKotlinAbi", "python3 apple/scripts/prepare-onnx.py",
            "python3 build-support/litert-static/prepare_bundle.py", "python3 apple-bridge/scripts/run_tests.py",
            ":adapter-apple:syncAppleFramework", "apple/scripts/test.sh",
            ":sample-cmp-shared:linkDebugFrameworkIosSimulatorArm64", "samples/scripts/test-apple-samples.sh",
            "-scheme OnDeviceAIEmbeddingValidation-Package", "generic/platform=iOS Simulator",
            "validation/device/ios/OnDeviceAIPhysicalAcceptance.xcodeproj", "build-for-testing",
            "./gradlew stageLibraries", "validation/consumers/audit_staging.py --repository build/maven-staging",
            "-p validation/consumers/jvm run", "-p validation/consumers/android assembleDebug verifyPatchedGuava",
            "-p validation/consumers/kmp compileCommonMainKotlinMetadata compileKotlinJvm compileKotlinIosArm64 compileKotlinIosSimulatorArm64",
        ]
        for name, required in [("shared-tests", shared), ("apple-tests", apple)]:
            for command in required:
                with self.subTest(job=name, command=command):
                    self.assertIn(command, commands[name])
        self.assertTrue(self.workflow["jobs"]["apple-tests"]["env"]["DEVELOPER_DIR"].endswith(
            "|| '/Applications/Xcode_27.2.app/Contents/Developer' }}"))

    def test_native_producer_inputs_are_prepared_before_mandatory_native_checks(self):
        steps = self.workflow["jobs"]["apple-tests"]["steps"]
        native = next(i for i, step in enumerate(steps) if step.get("id") == "native_checks")
        for command in ("apple/scripts/prepare-onnx.py", "build-support/litert-static/prepare_bundle.py"):
            # The separate clean release checkout repeats preparation for its own
            # candidate. Only the tested checkout's mandatory preparation orders
            # the native checks; it must still appear exactly once and precede them.
            matching = [(i, step) for i, step in enumerate(steps)
                        if command in step.get("run", "") and step.get("id") != "release_candidate"]
            self.assertEqual(len(matching), 1)
            index, step = matching[0]
            self.assertLess(index, native)
            self.assertNotIn("continue-on-error", step)
            self.assertNotIn("if", step)
        commands = " ".join(step.get("run", "") for step in steps)
        self.assertNotIn("bazel build", commands)

    def test_native_packaging_helpers_and_consumer_have_cheap_offline_checks(self):
        commands = " ".join(step.get("run", "") for step in self.workflow["jobs"]["validation"]["steps"])
        for directory in ("build-support/litert-static", "build-support/ios-interop", "validation/consumers/kmp-ios-native"):
            self.assertIn(f"unittest discover -s {directory}", commands)

    def test_shell_commands_and_embedded_python_parse_without_execution(self):
        for job in self.workflow["jobs"].values():
            for step in job["steps"]:
                source = step.get("run")
                if source:
                    subprocess.run(["/bin/sh", "-n"], input=source, text=True, check=True,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
                    if "python3 - <<'PY'\n" in source:
                        ast.parse(source.split("python3 - <<'PY'\n", 1)[1].split("\nPY", 1)[0])

    def test_dependabot_batches_only_non_major_version_updates(self):
        self.assertEqual(self.dependabot["version"], 2)
        updates = self.dependabot["updates"]
        self.assertEqual({row["package-ecosystem"] for row in updates}, {"gradle", "github-actions"})
        for row in updates:
            self.assertEqual(row["schedule"]["interval"], "weekly")
            self.assertEqual(row["open-pull-requests-limit"], 3)
            self.assertNotIn("ignore", row)
            self.assertEqual(len(row["groups"]), 1)
            group = next(iter(row["groups"].values()))
            self.assertEqual(group["patterns"], ["*"])
            self.assertEqual(set(group["update-types"]), {"minor", "patch"})


if __name__ == "__main__":
    unittest.main()
