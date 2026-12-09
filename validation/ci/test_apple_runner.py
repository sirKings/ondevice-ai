"""Test optional local scheduling without registering or contacting any runner."""

import ast
import contextlib
import io
import itertools
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import unittest
from unittest import mock

import test_workflow as yaml_fixture


ROOT = Path(__file__).resolve().parents[2]
SOURCE = "a" * 40
LOCAL_CONDITION = (
    "github.event_name == 'workflow_dispatch' && github.ref == 'refs/heads/main' && "
    "github.repository == 'sirKings/ondevice-ai' && inputs.apple_runner == 'local_ephemeral'"
)
HOSTED_DIRECTORY = "/Applications/Xcode_27.2.app/Contents/Developer"
LOCAL_DIRECTORY = "/Applications/Xcode.app/Contents/Developer"


def expression(value):
    return " ".join(value.split())


def selected_local(condition, values):
    """Evaluate only the four permitted equality clauses from the actual workflow."""
    clauses = condition.split(" && ")
    result = []
    for clause in clauses:
        match = re.fullmatch(r"((?:github|inputs)\.[a-z_]+) == '([^']+)'", clause)
        if match is None:
            raise AssertionError("Unexpected runner selection expression")
        key, expected = match.groups()
        result.append(values.get(key) == expected)
    return all(result)


class AppleRunnerPolicyTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = yaml_fixture.load_yaml(ROOT / ".github/workflows/ci.yml")
        cls.job = cls.workflow["jobs"]["apple-tests"]
        cls.steps = cls.job["steps"]
        cls.guard = cls.steps[0]
        cls.guard_source = cls.guard["run"].split("python3 - <<'PY'\n", 1)[1].split("\nPY", 1)[0]

    def test_local_execution_is_an_optional_manual_choice_and_hosted_is_the_default(self):
        events = self.workflow.get("on", self.workflow.get("true"))
        self.assertEqual({"push", "pull_request", "workflow_dispatch"}, set(events))
        option = events["workflow_dispatch"]["inputs"]["apple_runner"]
        self.assertEqual("choice", option["type"])
        self.assertEqual("hosted", option["default"])
        self.assertEqual(["hosted", "local_ephemeral"], option["options"])

    def test_only_manual_main_in_this_repository_can_target_the_full_source_label(self):
        scheduling = expression(self.job["runs-on"])
        suffix = " && format('ondevice-ai-apple-{0}', github.sha) || 'xcode-27' }}"
        self.assertTrue(scheduling.startswith("${{ "))
        self.assertTrue(scheduling.endswith(suffix))
        actual_condition = scheduling[4:-len(suffix)]
        self.assertEqual(LOCAL_CONDITION, actual_condition)
        for event, ref, repository, mode in itertools.product(
                ("push", "pull_request", "workflow_dispatch"),
                ("refs/heads/main", "refs/heads/codex/review", "refs/pull/1/merge"),
                ("sirKings/ondevice-ai", "a-fork/ondevice-ai"),
                ("hosted", "local_ephemeral", "")):
            values = {"github.event_name": event, "github.ref": ref,
                      "github.repository": repository, "inputs.apple_runner": mode}
            actual = selected_local(actual_condition, values)
            expected = (event == "workflow_dispatch" and ref == "refs/heads/main"
                        and repository == "sirKings/ondevice-ai" and mode == "local_ephemeral")
            self.assertEqual(expected, actual, values)
            label = "ondevice-ai-apple-" + SOURCE if actual else "xcode-27"
            if actual:
                self.assertRegex(label, r"^ondevice-ai-apple-[0-9a-f]{40}$")
            else:
                self.assertEqual("xcode-27", label)
        self.assertNotIn("'self-hosted'", scheduling)
        self.assertNotIn("'macOS'", scheduling)
        self.assertNotIn("github.ref_name", scheduling)

    def test_runner_mode_and_xcode_directory_use_the_identical_restricted_condition(self):
        self.assertEqual(
            "${{ " + LOCAL_CONDITION + " && 'local_ephemeral' || 'hosted' }}",
            expression(self.job["env"]["CI_APPLE_RUNNER_MODE"]),
        )
        self.assertEqual(
            "${{ " + LOCAL_CONDITION + " && '" + LOCAL_DIRECTORY + "' || '" + HOSTED_DIRECTORY + "' }}",
            expression(self.job["env"]["DEVELOPER_DIR"]),
        )

    def test_environment_validation_precedes_checkout_and_does_not_start_external_commands(self):
        self.assertEqual("Verify the selected Apple runner environment", self.guard["name"])
        self.assertNotIn("if", self.guard)
        self.assertNotIn("continue-on-error", self.guard)
        imports = {alias.name for node in ast.walk(ast.parse(self.guard_source))
                   if isinstance(node, ast.Import) for alias in node.names}
        self.assertEqual({"os", "re", "sys"}, imports)
        self.assertNotRegex(self.guard_source, r"\b(?:subprocess|system|popen|exec|eval)\s*\(")
        self.assertTrue(self.steps[1]["uses"].startswith("actions/checkout@"))
        self.assertIs(False, self.steps[1]["with"]["persist-credentials"])

    def execute_guard(self, *, platform="darwin", **changes):
        environment = {"CI_APPLE_RUNNER_MODE": "local_ephemeral", "GITHUB_ACTIONS": "true",
                       "RUNNER_ENVIRONMENT": "self-hosted", "RUNNER_OS": "macOS", "GITHUB_SHA": SOURCE,
                       "GITHUB_EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/main",
                       "GITHUB_REPOSITORY": "sirKings/ondevice-ai", "ONDEVICE_LOCAL_APPLE_SOURCE_SHA": SOURCE,
                       **changes}
        environment = {key: value for key, value in environment.items() if value is not None}
        with mock.patch.dict(os.environ, environment, clear=True), mock.patch.object(sys, "platform", platform), \
                contextlib.redirect_stdout(io.StringIO()):
            exec(compile(self.guard_source, "<apple-runner-policy>", "exec"), {})

    def test_environment_validation_accepts_only_matching_runner_modes(self):
        self.execute_guard()
        self.execute_guard(CI_APPLE_RUNNER_MODE="hosted", RUNNER_ENVIRONMENT="github-hosted",
                           GITHUB_EVENT_NAME="push", ONDEVICE_LOCAL_APPLE_SOURCE_SHA=None)
        with self.assertRaises(SystemExit):
            self.execute_guard(platform="linux")
        for changes in ({"CI_APPLE_RUNNER_MODE": "unexpected"}, {"RUNNER_ENVIRONMENT": "github-hosted"},
                        {"CI_APPLE_RUNNER_MODE": "hosted"}, {"RUNNER_OS": "Linux"}, {"GITHUB_ACTIONS": "false"},
                        {"GITHUB_SHA": SOURCE[:12]}, {"GITHUB_SHA": "g" * 40},
                        {"GITHUB_EVENT_NAME": "push"}, {"GITHUB_REF": "refs/heads/codex/review"},
                        {"GITHUB_REPOSITORY": "a-fork/ondevice-ai"}, {"ONDEVICE_LOCAL_APPLE_SOURCE_SHA": None},
                        {"ONDEVICE_LOCAL_APPLE_SOURCE_SHA": "b" * 40}):
            with self.subTest(changes=changes), self.assertRaises(SystemExit):
                self.execute_guard(**changes)

    def test_global_isolation_is_skipped_in_local_mode_and_owned_test_callers_remain(self):
        for identity, caller in (("swift_checks", "apple/scripts/test.sh"),
                                 ("sample_checks", "samples/scripts/test-apple-samples.sh")):
            step = next(step for step in self.steps if step.get("id") == identity)
            commands = [line.strip() for line in step["run"].splitlines() if line.strip()]
            tail = commands[-4:-1]
            self.assertEqual(['if [ "$CI_APPLE_RUNNER_MODE" = hosted ]; then',
                              "python3 apple/scripts/hosted_simulator.py isolate", "fi"], tail)
            self.assertEqual(caller, commands[-1])
            snippet = "\n".join(tail)
            for mode, expected in (("hosted", "apple/scripts/hosted_simulator.py isolate\n"), ("local_ephemeral", "")):
                result = subprocess.run(["/bin/sh", "-c", 'python3() { printf "%s\\n" "$*"; }\n' + snippet],
                                        env={**os.environ, "CI_APPLE_RUNNER_MODE": mode}, text=True, check=True,
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
                self.assertEqual(expected, result.stdout)
        for relative in ("apple/scripts/test.sh", "samples/scripts/test-apple-samples.sh"):
            self.assertNotRegex((ROOT / relative).read_text(), r"simctl\s+(?:shutdown|delete)\s+all\b")

    def test_validation_shared_checks_and_signing_remain_on_hosted_ubuntu_without_producer_secrets(self):
        for name in ("validation", "shared-tests"):
            self.assertEqual("ubuntu-latest", self.workflow["jobs"][name]["runs-on"])
        signing = yaml_fixture.load_yaml(ROOT / ".github/workflows/release-signing.yml")
        self.assertEqual("ubuntu-latest", signing["jobs"]["sign"]["runs-on"])
        self.assertNotIn("secrets.", json.dumps(self.workflow))
        self.assertEqual({"contents": "read"}, self.workflow["permissions"])
        self.assertNotIn("continue-on-error", self.job)
        self.assertIn("xcodebuild -version", "\n".join(step.get("run", "") for step in self.steps))
        self.assertIn("xcodebuild", next(step for step in self.steps if step.get("id") == "konan_key")["run"])


if __name__ == "__main__":
    unittest.main()
