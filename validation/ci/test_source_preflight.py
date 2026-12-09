"""Keep the manual source preflight small, read-only and separate from releases."""

import json
from pathlib import Path
import shlex
import subprocess
import unittest

import test_workflow as yaml_fixture


ROOT = Path(__file__).resolve().parents[2]


class SourcePreflightTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = yaml_fixture.load_yaml(ROOT / ".github/workflows/source-preflight.yml")
        cls.producer = yaml_fixture.load_yaml(ROOT / ".github/workflows/ci.yml")
        cls.job = cls.workflow["jobs"]["source-preflight"]
        cls.steps = cls.job["steps"]

    def test_only_explicit_manual_runs_in_the_project_can_start_the_job(self):
        events = self.workflow.get("on", self.workflow.get("true"))
        self.assertEqual({"workflow_dispatch"}, set(events))
        self.assertFalse(events["workflow_dispatch"])
        self.assertEqual(
            "${{ github.repository == 'sirKings/ondevice-ai' && github.event_name == 'workflow_dispatch' }}",
            self.job["if"],
        )

    def test_one_short_ubuntu_job_has_only_read_permissions(self):
        self.assertEqual({"source-preflight"}, set(self.workflow["jobs"]))
        self.assertEqual({"contents": "read"}, self.workflow["permissions"])
        self.assertEqual("ubuntu-latest", self.job["runs-on"])
        self.assertEqual(10, self.job["timeout-minutes"])
        for name in ("permissions", "strategy", "environment", "services", "container", "outputs"):
            self.assertNotIn(name, self.job)

    def test_the_only_actions_reuse_producer_pins_and_checkout_the_exact_source(self):
        actions = [step for step in self.steps if "uses" in step]
        self.assertEqual(2, len(actions))
        producer_steps = self.producer["jobs"]["validation"]["steps"]
        for action, prefix in zip(actions, ("actions/checkout@", "actions/setup-python@")):
            expected = next(step for step in producer_steps if step.get("uses", "").startswith(prefix))
            self.assertEqual(expected["uses"], action["uses"])
            self.assertRegex(action["uses"], r"@[0-9a-f]{40}$")
        self.assertEqual(
            {"ref": "${{ github.sha }}", "fetch-depth": 1, "persist-credentials": False},
            actions[0]["with"],
        )
        self.assertEqual({"python-version": "3.12"}, actions[1]["with"])

    def test_exact_source_checks_surround_only_the_offline_notice_tests(self):
        commands = [step for step in self.steps if "run" in step]
        self.assertEqual(3, len(commands))
        for step, suffix in ((commands[0], "before"), (commands[2], "after")):
            self.assertEqual(
                ["python3", "validation/releases/source_state.py", "--expected-sha", "$GITHUB_SHA",
                 "--output", "build/source-preflight-" + suffix + ".json"],
                shlex.split(step["run"]),
            )
        self.assertEqual(
            ["python3", "-m", "unittest", "discover", "-s", "apple/scripts", "-p", "test_prepare_onnx.py"],
            shlex.split(commands[1]["run"]),
        )
        self.assertEqual(self.steps[:2], [step for step in self.steps if "uses" in step])

    def test_no_credentials_artifacts_expensive_builds_or_release_actions_are_available(self):
        serialized = json.dumps(self.workflow)
        for value in ("secrets.", "GITHUB_TOKEN", "id-token", "write", "artifact", "gradle", "xcode",
                      "inference", "candidate.py", "signer", "publish", "workflow_run", "pull_request_target"):
            self.assertNotIn(value, serialized)
        self.assertNotIn("env", self.workflow)
        self.assertNotIn("env", self.job)
        for step in self.steps:
            for name in ("env", "if", "continue-on-error", "working-directory"):
                self.assertNotIn(name, step)
        self.assertNotIn("continue-on-error", self.job)

    def test_shell_commands_parse_without_execution(self):
        for step in self.steps:
            if "run" in step:
                subprocess.run(["/bin/sh", "-n"], input=step["run"], text=True, check=True,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)


if __name__ == "__main__":
    unittest.main()
