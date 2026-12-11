"""Authored unsigned publication and API fixtures; no network or credentials."""

import contextlib
import copy
import datetime
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

import candidate
import prepare_bundle as bundle
import test_prepare_bundle as fixtures


class ProductionReleasePolicyTests(unittest.TestCase):
    def test_alpha2_policy_and_candidate_require_the_same_selected_version(self):
        self.assertEqual("0.1.0-alpha2", candidate.VERSION)
        selected = candidate.policy_snapshot(Path(__file__).parent / "signing-policy.json")
        self.assertEqual(candidate.VERSION, bundle.strict_json(selected["raw"])["version"])

    def test_previous_alpha_policy_is_rejected_by_current_candidate(self):
        policy = json.loads((Path(__file__).parent / "signing-policy.json").read_bytes())
        policy["version"] = "0.1.0-alpha1"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / "old-policy.json"
            path.write_bytes(bundle.json_bytes(policy))
            with self.assertRaises(bundle.BundleError) as caught:
                candidate.policy_snapshot(path)
            self.assertEqual("unapproved_candidate_policy", caught.exception.classification)


class CandidateTests(unittest.TestCase):
    def setUp(self):
        self.fixture = fixtures.BundleTests(methodName="runTest")
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        for patch in (mock.patch.object(candidate, "GROUP", self.fixture.group),
                      mock.patch.object(candidate, "VERSION", self.fixture.version)):
            patch.start()
            self.addCleanup(patch.stop)
        self.plan = self.fixture.prepare()
        self.review = self.fixture.output
        self.output = self.fixture.project / "build/candidate"
        self.policy = self.fixture.project / "signing-policy.json"
        self.policy.write_bytes(bundle.json_bytes({"schemaVersion": 1, "repository": candidate.REPOSITORY,
            "producerWorkflow": candidate.WORKFLOW, "allowedBranch": candidate.BRANCH,
            "group": self.fixture.group, "version": self.fixture.version,
            "primaryFingerprint": "F" * 40}))
        self.source, self.run_id, self.attempt = "a" * 40, 1234, 2
        self.plan_hash = bundle.sha256((self.review / bundle.PLAN_NAME).read_bytes())
        self.run = {"id": self.run_id, "run_attempt": self.attempt, "workflow_id": 5678,
                    "event": "workflow_dispatch", "status": "completed", "conclusion": "success",
                    "path": candidate.WORKFLOW, "head_branch": candidate.BRANCH, "head_sha": self.source,
                    "repository": {"id": 42, "full_name": candidate.REPOSITORY},
                    "head_repository": {"id": 42, "full_name": candidate.REPOSITORY}}
        self.artifact = {"id": 9876, "name": candidate.artifact_name(self.run_id, self.attempt),
                         "expired": False, "expires_at": "2099-01-01T00:00:00Z", "size_in_bytes": 12345,
                         "digest": "sha256:" + "b" * 64,
                         "workflow_run": {"id": self.run_id, "repository_id": 42, "head_repository_id": 42,
                                          "head_branch": candidate.BRANCH, "head_sha": self.source}}
        self.run_path, self.artifacts_path = self.fixture.project / "build/run.json", self.fixture.project / "build/artifacts.json"
        self.api_files()

    def api_files(self, run=None, artifacts=None, count=None):
        self.run_path.write_bytes(bundle.json_bytes(run or self.run))
        artifacts = [self.artifact] if artifacts is None else artifacts
        self.artifacts_path.write_bytes(bundle.json_bytes({"total_count": len(artifacts) if count is None else count,
                                                          "artifacts": artifacts}))

    def prepare(self, **changes):
        args = {"review_directory": self.review, "output": self.output, "source": self.source,
                "run_id": self.run_id, "run_attempt": self.attempt, "policy": self.policy}
        args.update(changes)
        return candidate.prepare(**args)

    def check(self, **changes):
        args = {"directory": self.output, "expected_plan_sha256": self.plan_hash, "source": self.source,
                "run_id": self.run_id, "run_attempt": self.attempt, "policy": self.policy}
        args.update(changes)
        return candidate.check(**args)

    def metadata(self, **changes):
        args = {"run_json": self.run_path, "artifacts_json": self.artifacts_path,
                "source": self.source, "run_id": self.run_id, "run_attempt": self.attempt, "policy": self.policy}
        args.update(changes)
        return candidate.api_check(**args)

    def error(self, classification, action):
        with self.assertRaises(bundle.BundleError) as raised:
            action()
        self.assertEqual(classification, raised.exception.classification)

    def test_exact_bounded_self_contained_candidate_without_external_commands(self):
        with mock.patch.object(subprocess, "run", side_effect=AssertionError("No external command")):
            prepared = self.prepare()
            self.assertEqual(prepared, self.check())
        self.assertEqual("valid-unsigned-ci-candidate", prepared["status"])
        self.assertEqual(30, prepared["missingSignatureCount"])
        self.assertEqual(self.plan_hash, prepared["planSha256"])
        self.assertTrue(all(value is False for value in prepared["controls"].values()))
        self.assertEqual({"candidate.json", "review"}, {p.name for p in self.output.iterdir()})
        self.assertEqual(bundle.OUTPUT_NAMES, {p.name for p in (self.output / "review").iterdir()})
        for name in bundle.OUTPUT_NAMES:
            self.assertEqual((self.review / name).read_bytes(), (self.output / "review" / name).read_bytes())
        self.assertEqual(prepared["artifactName"], "ondevice-ai-unsigned-1234-2")

    def test_explicit_source_run_attempt_policy_and_plan_approval_are_required(self):
        self.prepare()
        for changes in ({"source": "c" * 40}, {"run_id": 999}, {"run_attempt": 3}):
            with self.subTest(changes=changes):
                self.error("invalid_candidate_manifest", lambda: self.check(**changes))
        self.error("candidate_plan_approval_mismatch", lambda: self.check(expected_plan_sha256="0" * 64))
        self.policy.write_bytes(self.policy.read_bytes() + b"\n")
        self.error("invalid_candidate_manifest", self.check)

    def test_invalid_scalar_inputs_fail_before_output_creation(self):
        for changes, classification in [({"source": "short"}, "full_source_sha_required"),
                                        ({"run_id": True}, "positive_integer_required"),
                                        ({"run_attempt": 0}, "positive_integer_required")]:
            with self.subTest(changes=changes):
                self.error(classification, lambda: self.prepare(**changes))
        self.assertFalse(self.output.exists())
        self.error("full_sha256_required", lambda: candidate.digest("A" * 64))

    def test_candidate_manifest_cannot_change_flags_add_fields_or_use_noncanonical_json(self):
        self.prepare()
        path = self.output / "candidate.json"
        original = path.read_bytes()
        value = json.loads(original)
        value["controls"]["uploadReady"] = True
        path.write_bytes(bundle.json_bytes(value))
        self.error("invalid_candidate_manifest", self.check)
        path.write_bytes(original + b"\n")
        self.error("invalid_candidate_manifest", self.check)
        path.write_bytes(b'{"schemaVersion":1,"schemaVersion":1}')
        self.error("duplicate_json_key", self.check)

    def test_candidate_inventory_symlinks_and_review_digest_changes_fail(self):
        self.prepare()
        unexpected = self.output / "extra.json"
        unexpected.write_bytes(b"{}")
        self.error("unexpected_workspace_entry", self.check)
        unexpected.unlink()
        path = self.output / "review" / bundle.PLAN_NAME
        original = path.read_bytes()
        path.unlink()
        path.symlink_to(self.review / bundle.PLAN_NAME)
        self.error("unsafe_workspace_entry", self.check)
        path.unlink()
        path.write_bytes(original + b"\n")
        self.error("noncanonical_review_evidence", self.check)

    def test_copy_detects_source_change_and_removes_only_owned_output(self):
        original_read = candidate.files.Directory.read_file
        changed = False
        def mutate(directory, name, maximum, sink=None, collect=False):
            nonlocal changed
            result = original_read(directory, name, maximum, sink=sink, collect=collect)
            if directory.path == self.review and sink is not None and not changed:
                changed = True
                path = self.review / bundle.PLAN_NAME
                path.write_bytes(path.read_bytes() + b"\n")
            return result
        with mock.patch.object(candidate.files.Directory, "read_file", mutate):
            with self.assertRaises(bundle.BundleError):
                self.prepare()
        self.assertFalse(self.output.exists())

    def test_prepare_refuses_clobber_and_unsafe_destinations(self):
        self.prepare()
        before = (self.output / "candidate.json").read_bytes()
        self.error("output_must_be_new", self.prepare)
        self.assertEqual(before, (self.output / "candidate.json").read_bytes())
        self.error("output_must_be_below_build", lambda: self.prepare(output=self.fixture.project / "outside"))

    def test_expected_successful_main_producer_and_artifact_snapshot(self):
        metadata = self.metadata()
        self.assertEqual(self.artifact["id"], metadata["artifactId"])
        self.assertEqual(self.artifact["digest"], metadata["artifactDigest"])
        self.assertFalse(metadata["transportArchiveDigestVerified"])
        self.assertTrue(all(value is False for value in metadata["controls"].values()))
        self.assertNotIn("head_repository", metadata)
        path = self.fixture.project / "build/metadata-before.json"
        candidate.write_new_json(path, metadata)
        self.assertEqual(metadata, self.metadata(previous_metadata=path))
        self.artifact["digest"] = "sha256:" + "c" * 64
        self.api_files()
        self.error("producer_metadata_changed", lambda: self.metadata(previous_metadata=path))

    def test_wrong_run_event_branch_workflow_conclusion_source_or_attempt_rejected(self):
        cases = [{"event": "pull_request"}, {"event": "push"}, {"head_branch": "feature"},
                 {"path": ".github/workflows/other.yml"}, {"status": "in_progress"},
                 {"conclusion": "failure"}, {"head_sha": "c" * 40}, {"run_attempt": 3}, {"id": True}]
        for changes in cases:
            with self.subTest(changes=changes):
                run = {**self.run, **changes}
                with self.assertRaises(bundle.BundleError):
                    candidate.validate_api(run, self.artifact, self.source, self.run_id, self.attempt)

    def test_fork_repository_ids_and_artifact_origin_are_rejected(self):
        run = copy.deepcopy(self.run)
        run["head_repository"]["full_name"] = "fork/ondevice-ai"
        self.error("producer_repository_mismatch", lambda: candidate.validate_api(run, self.artifact, self.source, self.run_id, self.attempt))
        run["head_repository"] = {"full_name": candidate.REPOSITORY, "id": 43}
        self.error("producer_repository_mismatch", lambda: candidate.validate_api(run, self.artifact, self.source, self.run_id, self.attempt))
        run["head_repository"] = {"full_name": candidate.REPOSITORY.replace("s", "\u017f", 1), "id": 42}
        self.error("producer_repository_mismatch", lambda: candidate.validate_api(run, self.artifact, self.source, self.run_id, self.attempt))
        for key, value in [("repository_id", 43), ("head_repository_id", 43), ("id", 1235), ("head_sha", "c" * 40), ("head_branch", "feature")]:
            with self.subTest(key=key):
                artifact = copy.deepcopy(self.artifact)
                artifact["workflow_run"][key] = value
                self.error("artifact_producer_mismatch", lambda: candidate.validate_api(self.run, artifact, self.source, self.run_id, self.attempt))

    def test_artifact_digest_size_name_and_expiry_are_strict(self):
        cases = [{"digest": None}, {"digest": "sha1:" + "a" * 40}, {"digest": "sha256:" + "A" * 64},
                 {"size_in_bytes": candidate.MAX_ARTIFACT_BYTES + 1}, {"size_in_bytes": True},
                 {"name": "ondevice-ai-unsigned-1234-1"}, {"expired": True}, {"expired": 0},
                 {"expires_at": "2000-01-01T00:00:00Z"}, {"expires_at": "invalid"}, {"id": 0}]
        for changes in cases:
            with self.subTest(changes=changes):
                with self.assertRaises(bundle.BundleError):
                    candidate.validate_api(self.run, {**self.artifact, **changes}, self.source, self.run_id, self.attempt)
        expires = datetime.datetime(2099, 1, 1, tzinfo=datetime.timezone.utc)
        self.error("artifact_expired", lambda: candidate.validate_api(self.run, self.artifact, self.source, self.run_id, self.attempt, now=expires))

    def test_api_list_is_complete_bounded_and_selects_one_expected_attempt(self):
        for artifacts, count, error in [([], 0, "one_expected_artifact_required"),
                                         ([self.artifact, self.artifact], 2, "one_expected_artifact_required"),
                                         ([self.artifact], 2, "complete_bounded_artifact_list_required"),
                                         ([self.artifact], 101, "complete_bounded_artifact_list_required")]:
            with self.subTest(count=count, size=len(artifacts)):
                self.api_files(artifacts=artifacts, count=count)
                self.error(error, self.metadata)

    def test_api_input_mutation_is_detected(self):
        original = candidate.validate_api
        def mutate(*args, **kwargs):
            result = original(*args, **kwargs)
            self.run_path.write_bytes(self.run_path.read_bytes().replace(b'"status": "completed"', b'"status": "cancelled"'))
            return result
        with mock.patch.object(candidate, "validate_api", side_effect=mutate):
            self.error("candidate_input_changed", self.metadata)

    def test_policy_must_match_selected_identity_and_regular_files(self):
        policy = json.loads(self.policy.read_bytes())
        for key, value in [("repository", "other/repo"), ("producerWorkflow", ".github/workflows/other.yml"),
                           ("allowedBranch", "feature"), ("group", "io.other"), ("version", "1.0")]:
            with self.subTest(key=key):
                self.policy.write_bytes(bundle.json_bytes({**policy, key: value}))
                self.error("unapproved_candidate_policy", self.metadata)
        self.policy.write_bytes(bundle.json_bytes(policy))
        linked = self.fixture.project / "linked-policy.json"
        linked.symlink_to(self.policy)
        self.error("symlink_path_rejected", lambda: self.metadata(policy=linked))

    def test_output_is_new_bounded_to_build_and_github_values_cannot_inject_lines(self):
        path = self.fixture.project / "build/api.json"
        candidate.write_new_json(path, self.metadata())
        with self.assertRaises(FileExistsError):
            candidate.write_new_json(path, {})
        self.error("output_must_be_below_build", lambda: candidate.write_new_json(self.fixture.project / "outside.json", {}))
        github = self.fixture.project / "github-output"
        github.write_bytes(b"")
        candidate.github_output(github, {"artifact-id": 9876})
        self.assertEqual(b"artifact-id=9876\n", github.read_bytes())
        self.error("unsafe_github_output_value", lambda: candidate.github_output(github, {"artifact-id": "123\nINJECTED=true"}))
        self.error("unsafe_github_output_key", lambda: candidate.github_output(github, {"artifact-id\nINJECTED": 123}))
        self.assertEqual(b"artifact-id=9876\n", github.read_bytes())

    def test_cli_metadata_output_and_failures_are_safe(self):
        output = self.fixture.project / "build/api-cli.json"
        text = io.StringIO()
        args = ["api-check", "--run-json", str(self.run_path), "--artifacts-json", str(self.artifacts_path),
                "--source-sha", self.source, "--run-id", str(self.run_id), "--run-attempt", str(self.attempt),
                "--policy", str(self.policy), "--output", str(output)]
        with contextlib.redirect_stdout(text):
            self.assertEqual(0, candidate.main(args))
        self.assertEqual(self.artifact["id"], json.loads(text.getvalue())["artifactId"])
        self.assertNotIn(str(self.fixture.project), text.getvalue())
        self.assertNotIn("head_repository", text.getvalue())
        text = io.StringIO()
        with contextlib.redirect_stdout(text):
            self.assertEqual(2, candidate.main(args))
        self.assertEqual("candidate_validation_failed", json.loads(text.getvalue())["classification"])


if __name__ == "__main__":
    unittest.main()
