"""Enforce inexpensive Apple startup checks and hosted-only CI phase isolation."""

import json
from pathlib import Path
import shlex
import subprocess
import unittest

import test_workflow as yaml_fixture


ROOT = Path(__file__).resolve().parents[2]
ISOLATE = "python3 apple/scripts/hosted_simulator.py isolate"


class ApplePreflightTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = yaml_fixture.load_yaml(ROOT / ".github/workflows/apple-preflight.yml")
        cls.producer = yaml_fixture.load_yaml(ROOT / ".github/workflows/ci.yml")
        cls.job = cls.workflow["jobs"]["apple-preflight"]
        cls.steps = cls.job["steps"]

    def test_only_an_explicit_manual_run_in_the_project_can_start_preflight(self):
        events = self.workflow.get("on", self.workflow.get("true"))
        self.assertEqual({"workflow_dispatch"}, set(events))
        self.assertFalse(events["workflow_dispatch"])
        self.assertEqual(
            "${{ github.repository == 'sirKings/ondevice-ai' && github.event_name == 'workflow_dispatch' }}",
            self.job["if"],
        )

    def test_one_short_apple_job_has_only_read_permissions_and_the_producer_toolchain(self):
        self.assertEqual({"apple-preflight"}, set(self.workflow["jobs"]))
        self.assertEqual({"contents": "read"}, self.workflow["permissions"])
        self.assertEqual("xcode-27", self.job["runs-on"])
        self.assertEqual(10, self.job["timeout-minutes"])
        self.assertEqual(
            {"DEVELOPER_DIR": "/Applications/Xcode_27.2.app/Contents/Developer"}, self.job["env"],
        )
        producer_directory = self.producer["jobs"]["apple-tests"]["env"]["DEVELOPER_DIR"]
        self.assertTrue(producer_directory.endswith("|| '" + self.job["env"]["DEVELOPER_DIR"] + "' }}"))
        for name in ("permissions", "strategy", "environment", "services", "container", "outputs"):
            self.assertNotIn(name, self.job)

    def test_the_only_actions_reuse_ci_pins_and_select_the_exact_shallow_source(self):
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
        self.assertEqual(actions, self.steps[:2])

    def test_clean_exact_source_checks_surround_only_the_hosted_probe(self):
        commands = [step for step in self.steps if "run" in step]
        self.assertEqual(3, len(commands))
        for step, suffix in ((commands[0], "before"), (commands[2], "after")):
            self.assertEqual(
                ["python3", "validation/releases/source_state.py", "--expected-sha", "$GITHUB_SHA",
                 "--output", "build/apple-preflight-" + suffix + ".json"],
                shlex.split(step["run"]),
            )
        self.assertEqual(
            ["python3", "apple/scripts/hosted_simulator.py", "probe"], shlex.split(commands[1]["run"]),
        )

    def test_preflight_has_no_secrets_artifacts_builds_models_or_release_commands(self):
        serialized = json.dumps(self.workflow)
        for value in ("secrets.", "GITHUB_TOKEN", "id-token", "write", "artifact", "gradle", "xcodebuild",
                      "swift ", "model", "inference", "candidate.py", "signer", "publish", "workflow_run",
                      "pull_request_target"):
            self.assertNotIn(value, serialized)
        self.assertNotIn("env", self.workflow)
        self.assertNotIn("continue-on-error", self.job)
        for step in self.steps:
            for name in ("env", "if", "continue-on-error", "working-directory"):
                self.assertNotIn(name, step)

    def test_commands_parse_without_running_any_apple_tools(self):
        for step in self.steps:
            if "run" in step:
                subprocess.run(["/bin/sh", "-n"], input=step["run"], text=True, check=True,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)


class HostedSimulatorIsolationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.producer = yaml_fixture.load_yaml(ROOT / ".github/workflows/ci.yml")
        cls.steps = cls.producer["jobs"]["apple-tests"]["steps"]

    def test_hosted_isolation_follows_gradle_stop_immediately_before_both_owned_test_callers(self):
        for identity, caller in (("swift_checks", "apple/scripts/test.sh"),
                                 ("sample_checks", "samples/scripts/test-apple-samples.sh")):
            step = next(step for step in self.steps if step.get("id") == identity)
            commands = [line.strip() for line in step["run"].splitlines() if line.strip()]
            self.assertEqual(["./gradlew --stop", 'if [ "$CI_APPLE_RUNNER_MODE" = hosted ]; then',
                              ISOLATE, "fi", caller], commands[-5:])
            self.assertNotIn("if", step)
            self.assertNotIn("continue-on-error", step)
            self.assertEqual(1, commands.count(ISOLATE))
        all_commands = "\n".join(step.get("run", "") for job in self.producer["jobs"].values()
                                 for step in job["steps"])
        self.assertEqual(2, all_commands.count(ISOLATE))
        self.assertNotIn("simctl shutdown all", all_commands)

    def test_acceptance_staging_consumers_and_candidate_cannot_continue_after_failed_sample_checks(self):
        sample = next(step for step in self.steps if step.get("id") == "sample_checks")
        downstream = self.steps[self.steps.index(sample) + 1:]
        self.assertEqual(11, len(downstream))
        for step in downstream:
            condition = step.get("if", "")
            self.assertIn("steps.sample_checks.outcome == 'success'", condition, step.get("name"))
            self.assertNotIn("||", condition)
            self.assertNotIn("always()", condition)
            self.assertNotIn("continue-on-error", step)
        native = next(step for step in self.steps if step.get("id") == "native_checks")
        swift = next(step for step in self.steps if step.get("id") == "swift_checks")
        self.assertLess(self.steps.index(native), self.steps.index(swift))
        self.assertLess(self.steps.index(swift), self.steps.index(sample))
        self.assertNotIn("if", sample)  # Implicit success() prevents this step after a failed Swift phase.
        self.assertNotIn("continue-on-error", self.producer["jobs"]["apple-tests"])

    def test_local_test_callers_keep_owned_device_cleanup_without_global_shutdown(self):
        for relative in ("apple/scripts/test.sh", "samples/scripts/test-apple-samples.sh"):
            source = (ROOT / relative).read_text()
            self.assertNotIn("hosted_simulator.py", source)
            self.assertNotRegex(source, r"simctl\s+(?:shutdown|delete)\s+all\b")
            self.assertIn("--timeout-seconds 180", source)


if __name__ == "__main__":
    unittest.main()
