"""Parse production workflow policy; no network, credentials or hosted runs."""

import ast
import hashlib
import json
from pathlib import Path
import re
import subprocess
import unittest

import test_workflow as yaml_fixture


ROOT = Path(__file__).resolve().parents[2]


class ReleaseWorkflowTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.producer = yaml_fixture.load_yaml(ROOT / ".github/workflows/ci.yml")
        cls.signing = yaml_fixture.load_yaml(ROOT / ".github/workflows/release-signing.yml")
        cls.policy = json.loads((ROOT / "validation/releases/signing-policy.json").read_bytes())

    def test_candidate_preparation_is_manual_main_opt_in_after_all_existing_checks(self):
        events = self.producer.get("on", self.producer.get("true"))
        option = events["workflow_dispatch"]["inputs"]["prepare_release_candidate"]
        self.assertEqual("boolean", option["type"])
        self.assertIs(False, option["default"])
        steps = self.producer["jobs"]["apple-tests"]["steps"]
        prepare = next(step for step in steps if step.get("id") == "release_candidate")
        existing_consumer = next(step for step in steps if "compileKotlinIosSimulatorArm64" in step.get("run", ""))
        self.assertGreater(steps.index(prepare), steps.index(existing_consumer))
        for value in ("workflow_dispatch", "refs/heads/main", "inputs.prepare_release_candidate"):
            self.assertIn(value, prepare["if"])
        self.assertIn("stageLibraries validateReleaseMetadata", prepare["run"])
        self.assertIn("-Prelease.documentation=true", prepare["run"])
        self.assertIn("candidate.py prepare", prepare["run"])
        self.assertIn('"$GITHUB_RUN_ATTEMPT"', prepare["run"])
        self.assertNotIn("${{", prepare["run"])
        self.assertNotIn("secrets.", json.dumps(self.producer))
        self.assertEqual("build/release-source", prepare["working-directory"])
        self.assertEqual(2, prepare["run"].count('source_state.py --expected-sha "$GITHUB_SHA"'))

    def test_candidate_uses_a_separate_exact_checkout_and_preserves_test_tree_diagnostics(self):
        steps = self.producer["jobs"]["apple-tests"]["steps"]
        checkout = next(step for step in steps if step.get("id") == "release_source")
        prepare = next(step for step in steps if step.get("id") == "release_candidate")
        inspect = next(step for step in steps if "source_state.check" in step.get("run", ""))
        self.assertEqual("${{ github.sha }}", checkout["with"]["ref"])
        self.assertEqual("build/release-source", checkout["with"]["path"])
        self.assertEqual(1, checkout["with"]["fetch-depth"])
        self.assertIs(False, checkout["with"]["persist-credentials"])
        self.assertLess(steps.index(inspect), steps.index(checkout))
        self.assertLess(steps.index(checkout), steps.index(prepare))
        self.assertEqual(prepare["if"], checkout["if"])
        self.assertEqual(prepare["if"], inspect["if"])
        self.assertIn('not report["headMatches"] or not report["stable"] or report["trackedCount"] != 0', inspect["run"])
        self.assertNotIn("continue-on-error", prepare)
        self.assertNotRegex(prepare["run"], r"git\s+(?:reset|clean)\b|\|\|\s*true")
        upload = next(step for step in steps if step.get("uses", "").startswith("actions/upload-artifact@"))
        self.assertEqual("build/release-source/build/release-candidate/", upload["with"]["path"])

    def test_fresh_candidate_checkout_prepares_pinned_native_inputs_before_staging(self):
        steps = self.producer["jobs"]["apple-tests"]["steps"]
        prepare = next(step for step in steps if step.get("id") == "release_candidate")
        command = prepare["run"]
        onnx = "python3 apple/scripts/prepare-onnx.py --cache-inner-archive build/native-ios-cache/onnxruntime.xcframework.zip"
        litert = "python3 build-support/litert-static/prepare_bundle.py"
        self.assertEqual("build/release-source", prepare["working-directory"])
        self.assertEqual(1, command.count(onnx))
        self.assertEqual(1, command.count(litert))
        self.assertLess(command.index("--output build/source-state-before.json"), command.index(onnx))
        self.assertLess(command.index(onnx), command.index(litert))
        self.assertLess(command.index(litert), command.index("./gradlew -Prelease.documentation=true"))
        self.assertLess(command.index("stageLibraries validateReleaseMetadata"), command.index("--output build/source-state-after.json"))
        self.assertIn("-Prelease.version=" + self.policy["version"], command)
        self.assertIn("--group " + self.policy["group"] + " --version " + self.policy["version"], command)

    def test_signing_has_no_automatic_trigger_and_only_read_permissions(self):
        events = self.signing.get("on", self.signing.get("true"))
        self.assertEqual({"workflow_dispatch"}, set(events))
        self.assertEqual({"candidate_run_id", "candidate_run_attempt", "expected_plan_sha256"}, set(events["workflow_dispatch"]["inputs"]))
        self.assertEqual({"contents": "read"}, self.signing["permissions"])
        self.assertIs(False, self.signing["concurrency"]["cancel-in-progress"])
        job = self.signing["jobs"]["sign"]
        self.assertEqual("release-signing", job["environment"])
        self.assertEqual({"contents": "read", "actions": "read"}, job["permissions"])
        for value in ("workflow_dispatch", "refs/heads/main", self.policy["repository"]):
            self.assertIn(value, job["if"])
        self.assertNotIn("secrets.", json.dumps(job.get("env", {})))

    def test_only_sign_step_receives_key_secrets_after_approval_checks_and_prewarm(self):
        steps = self.signing["jobs"]["sign"]["steps"]
        bearing = [step for step in steps if "secrets." in json.dumps(step)]
        self.assertEqual(1, len(bearing))
        sign = bearing[0]
        self.assertEqual("${{ secrets.MAVEN_SIGNING_KEY }}", sign["env"]["MAVEN_SIGNING_KEY"])
        self.assertEqual("${{ secrets.MAVEN_SIGNING_PASSWORD }}", sign["env"]["MAVEN_SIGNING_PASSWORD"])
        self.assertIn("run_signer.py", sign["run"])
        self.assertNotIn("${{", sign["run"])
        before = steps[:steps.index(sign)]
        commands = "\n".join(step.get("run", "") for step in before)
        self.assertIn("candidate.py check", commands)
        self.assertIn('"$EXPECTED_PLAN_SHA256"', commands)
        self.assertIn("--previous-metadata build/signing-api/metadata-before.json", commands)
        self.assertIn("verify_signatures.inspect_key", commands)
        self.assertIn("help --no-daemon", commands)
        for name in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "JAVA_OPTS", "GRADLE_OPTS"):
            self.assertIn("-u " + name, commands)

    def test_download_is_one_validated_same_repo_artifact_and_source_checkout_is_exact(self):
        steps = self.signing["jobs"]["sign"]["steps"]
        checkout = next(step for step in steps if step.get("uses", "").startswith("actions/checkout@"))
        self.assertEqual("${{ github.sha }}", checkout["with"]["ref"])
        self.assertIs(False, checkout["with"]["persist-credentials"])
        download = next(step for step in steps if step.get("uses", "").startswith("actions/download-artifact@"))
        self.assertEqual("${{ steps.producer.outputs.artifact-id }}", download["with"]["artifact-ids"])
        self.assertEqual("${{ github.repository }}", download["with"]["repository"])
        self.assertEqual("${{ inputs.candidate_run_id }}", download["with"]["run-id"])
        self.assertNotIn("pattern", download["with"])
        self.assertEqual("error", download["with"]["digest-mismatch"])

    def test_output_upload_requires_complete_verification_and_excludes_caches_or_api_logs(self):
        steps = self.signing["jobs"]["sign"]["steps"]
        upload = next(step for step in steps if step.get("uses", "").startswith("actions/upload-artifact@"))
        verify = next(step for step in steps if "verify_signatures.py verify-all" in step.get("run", ""))
        self.assertGreater(steps.index(upload), steps.index(verify))
        self.assertNotIn("if", upload)
        self.assertEqual("build/release-signing-output/", upload["with"]["path"])
        self.assertEqual(3, upload["with"]["retention-days"])
        self.assertIs(False, upload["with"]["include-hidden-files"])
        self.assertIs(False, upload["with"]["overwrite"])
        for workflow in (self.producer, self.signing):
            for job in workflow["jobs"].values():
                for step in job["steps"]:
                    if step.get("uses", "").startswith("actions/upload-artifact@"):
                        self.assertEqual("error", step["with"]["if-no-files-found"])
                        self.assertIn("${{ github.run_attempt }}", step["with"]["name"])

    def test_public_policy_and_certificate_are_pinned_without_private_material(self):
        self.assertEqual("io.github.sirkings.ondeviceai", self.policy["group"])
        self.assertEqual("0.1.0-alpha2", self.policy["version"])
        self.assertRegex(self.policy["primaryFingerprint"], r"^[0-9A-F]{40}$")
        certificate = (ROOT / self.policy["publicCertificate"]).read_bytes()
        self.assertTrue(certificate.startswith(b"-----BEGIN PGP PUBLIC KEY BLOCK-----"))
        self.assertNotIn(b"PRIVATE", certificate)
        self.assertEqual(self.policy["publicCertificateSha256"], hashlib.sha256(certificate).hexdigest())

    def test_every_action_is_pinned_and_no_publication_or_failure_bypass_is_enabled(self):
        serialized = json.dumps(self.signing)
        for value in ("contents: write", "CENTRAL_TOKEN", "SONATYPE_TOKEN", "--scan", "workflow_run", "pull_request_target"):
            self.assertNotIn(value, serialized)
        for job in self.signing["jobs"].values():
            self.assertNotIn("continue-on-error", job)
            for step in job["steps"]:
                self.assertNotIn("continue-on-error", step)
                if "uses" in step:
                    self.assertRegex(step["uses"], r"@[0-9a-f]{40}$")
                self.assertNotRegex(step.get("run", ""), r"\bgit\s+(?:push|tag)\b|\bgh\s+release\b")

    def test_shell_and_embedded_python_parse_without_execution(self):
        for job in self.signing["jobs"].values():
            for step in job["steps"]:
                source = step.get("run")
                if source:
                    subprocess.run(["/bin/sh", "-n"], input=source, text=True, check=True,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
                    if "python3 - <<'PY'\n" in source:
                        ast.parse(source.split("python3 - <<'PY'\n", 1)[1].split("\nPY", 1)[0])


if __name__ == "__main__":
    unittest.main()
