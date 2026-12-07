"""Offline workflow evidence and orchestration checks with tiny authored assets."""

import copy
import hashlib
import json
import os
from pathlib import Path
import subprocess
import unittest
from unittest import mock

import larger_model_device as runner
import qwen_workflow_reports as reports
import test_larger_model_device as fixtures


def phase_reports(lock, embedding):
    common = {
        "lockSha256": runner.LOCK_SHA256, "modelId": "qwen2.5-1.5b-int8", "modelSha256": lock["assets"][0]["sha256"],
        "verifiedAssetSha256": {runner.ASSET_ROLES[a["path"]]: a["sha256"] for a in lock["assets"]},
        "runtimeVersion": "0.20.0", "backend": "CPU", "contextWindowTokens": 2048,
        "requestedOutputTokens": 64, "estimatedResidentBytes": 4294967296, "resourceBudgetBytes": 4563402752,
        "cleanupReservedBytes": 0, "nativeGenerationCalls": 4, "nativeEmbeddingCalls": 0, "tokenCountCalls": 4,
    }
    embedding_common = {
        "embeddingCatalogSha256": embedding["catalogSha256"],
        "embeddingAssetSha256": {reports.EMBEDDING_NAMES[a["path"]]: a["sha256"] for a in embedding["assets"]},
        "embeddingRuntimeVersion": "1.24.3", "embeddingDimensions": 384,
    }
    phases = {
        "workflow-structured": {
            "mode": "validated_prompt", "typedValueValidated": True, "naturalMalformedOutputCount": 0,
            "naturalSyntaxRepairObserved": False, "naturalCorrectionAttempts": 0,
            "applicationValidationRejectionInjected": True, "boundedCorrectionGenerationCalls": 2,
            "boundedCorrectionExhaustedWithoutTypedSuccess": True, "sameAuthorizedProviderOnly": True,
            "cancelledAfterActualVisibleOutput": True, "unsupportedSchemaRejectedBeforeGeneration": True,
            "authoredMissingFieldFixtureRejected": True, "missingSemanticValuesInvented": False,
            "refusalAssessed": False, "cross06Complete": False,
        },
        "workflow-session": {
            "selections": [{"retainedTurns": min(index, 2), "omittedTurns": max(0, index - 2),
                            "inputTokens": 400 + index * 100, "countAttempts": 1 + max(0, index - 2)} for index in range(6)],
            "canonicalTurnsPreserved": 6, "contextEvictionObserved": True, "inputCountAccuracy": "ESTIMATED",
            "mandatoryOverflowRejectedBeforeGeneration": True, "actualSummaryPasses": 3, "summaryCoveredThrough": 6,
            "summarySha256": "a" * 64, "sourceHistorySha256": "b" * 64,
            "cancelledSummaryLeftSourceUnchanged": True, "staleSummaryRejectedAfterAppendAndClear": True,
            "freshSummaryRejectedAfterClear": True,
            "summaryResumedAfterStoreReopen": True, "summaryUsedBySubsequentRealGeneration": True,
            "persistenceScope": "sqlite_store_reopen_same_process", "automaticBackgroundCompressionAssessed": False,
            "summaryFactualAccuracyAssessed": False,
        },
        "workflow-index": {
            **embedding_common, "nativeGenerationCalls": 0, "nativeEmbeddingCalls": 12, "tokenCountCalls": 0,
            "unchangedSourceEmbeddedChunks": 0, "changedSourceEmbeddedChunks": 3,
            "untouchedSourceVectorsUnchanged": True, "cancelledIndexPreservedPreviousVersion": True,
            "indexCancellationBoundary": "after_real_embedding_before_commit", "deletedSourceAbsentAfterStoreReopen": True,
            "retainedDocumentCount": 2, "persistenceScope": "sqlite_store_reopen_same_process", "processKillDuringIndexAssessed": False,
        },
        "workflow-rag": {
            **embedding_common, "nativeGenerationCalls": 1, "nativeEmbeddingCalls": 16, "tokenCountCalls": 6,
            "retrievedPassages": 8, "suppliedPassages": 3, "droppedPassages": 5, "inputTokens": 1700, "countAttempts": 6,
            "inputCountAccuracy": "ESTIMATED", "countedPromptEqualsGeneratedPrompt": True, "sourceIdentitiesPreserved": True,
            "realLocalResponseCompleted": True, "mandatoryOverflowRejectedBeforeGeneration": True,
            "multiTurnRagAssessed": False, "answerFactualAccuracyAssessed": False,
        },
    }
    return {phase: {"schemaVersion": 1, "status": "passed", "metrics": {**common, **metrics}} for phase, metrics in phases.items()}


class WorkflowCommands(fixtures.FakeCommands):
    def __init__(self, case, embedding):
        super().__init__(case)
        self.reports = phase_reports(case.lock, embedding)
        self.missing_workflow = None
        self.invalid_workflow = None
        self.workflow_output = fixtures.passing_output(4)
        self.fail_embedding_transfer = False
        self.lock_after_embeddings = False
        self.preexisting.add("dev.ondevice.ai.sample.qwen")

    def __call__(self, command, **options):
        if command[0] == "adb":
            args = command[3:]
            if args == ["shell", "run-as", runner.HOST, "mkdir", "-p", reports.EMBEDDING_ROOT]:
                self.calls.append((command, options))
                self.case.assertEqual(["adb", "-s", "USB-AUTHORIZED"], command[:3])
                return subprocess.CompletedProcess(command, 0, "", "")
            if args[:3] == ["shell", "am", "instrument"]:
                self.calls.append((command, options))
                self.case.assertEqual(reports.TEST_CLASS, args[args.index("class") + 1])
                return subprocess.CompletedProcess(command, 0, self.workflow_output, "")
            if args[:6] == ["exec-out", "run-as", runner.HOST, "head", "-c", "65537"]:
                self.calls.append((command, options))
                phase = Path(args[-1]).stem
                self.case.assertIn(phase, reports.PHASES)
                if phase == self.missing_workflow:
                    return subprocess.CompletedProcess(command, 1, "", "missing")
                raw = self.invalid_workflow if phase == "workflow-structured" and self.invalid_workflow is not None else json.dumps(self.reports[phase])
                return subprocess.CompletedProcess(command, 0, raw, "")
            if args[:5] == ["shell", "-T", "run-as", runner.HOST, "dd"] and args[5].startswith("of=" + reports.EMBEDDING_ROOT):
                previous = self.transfer_exit
                self.transfer_exit = 1 if self.fail_embedding_transfer else 0
                try:
                    return super().__call__(command, **options)
                finally:
                    self.transfer_exit = previous
            result = super().__call__(command, **options)
            if (self.lock_after_embeddings and args[:4] == ["shell", "run-as", runner.HOST, "mv"]
                    and args[-1] == reports.EMBEDDING_ROOT + "/vocab.txt"):
                self.locked = True
            return result
        return super().__call__(command, **options)


class QwenWorkflowReportsTests(unittest.TestCase):
    def setUp(self):
        # Reuse the tiny immutable-model/APK fixture, without running or inheriting its test methods.
        self.fixture = fixtures.LargerModelDeviceTests("test_success_streams_binary_descriptors_publishes_only_verified_files_and_cleans_owned_packages")
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        fixture = self.fixture
        self.embedding_dir = fixture.root / "embeddings"
        self.embedding_dir.mkdir()
        self.embedding_payloads = {"model.onnx": b"authored tiny embedding graph", "vocab.txt": b"tiny vocabulary"}
        catalog = json.loads((runner.HERE / "app/src/main/assets/model-catalog.json").read_bytes())
        for name, payload in self.embedding_payloads.items():
            asset = next(a for a in catalog["assets"] if a["entry"] == "search/" + name)
            asset.update(sizeBytes=len(payload), sha256=hashlib.sha256(payload).hexdigest())
            (self.embedding_dir / name).write_bytes(payload)
        self.raw_catalog = json.dumps(catalog).encode()
        self.catalog_path = fixture.here / "app/src/main/assets/model-catalog.json"
        self.catalog_path.parent.mkdir(parents=True)
        self.catalog_path.write_bytes(self.raw_catalog)
        patch = mock.patch.object(reports, "CATALOG_SHA256", hashlib.sha256(self.raw_catalog).hexdigest())
        patch.start()
        self.addCleanup(patch.stop)
        self.embedding_profile = reports.load_embedding_profile(fixture.here)
        fixture.write_apk(runner.HOST, extra={"assets/model-catalog.json": self.raw_catalog})
        fixture.commands = WorkflowCommands(fixture, self.embedding_profile)
        self.phases = phase_reports(fixture.lock, self.embedding_profile)

    def validate(self, phase, report):
        reports.validate(phase, report, self.fixture.lock, runner.LOCK_SHA256, self.embedding_profile)

    def run_workflows(self, **overrides):
        return self.fixture.run_device(suite="workflows", embedding_dir=self.embedding_dir, **overrides)

    def test_all_four_positive_reports_accept_natural_no_repair_observation_without_completing_cross06(self):
        for phase, report in self.phases.items():
            self.validate(phase, report)
        structured = self.phases["workflow-structured"]["metrics"]
        self.assertFalse(structured["naturalSyntaxRepairObserved"])
        self.assertEqual(0, structured["naturalCorrectionAttempts"])
        self.assertFalse(structured["cross06Complete"])
        self.assertTrue(structured["applicationValidationRejectionInjected"])

    def test_runner_transfers_six_pinned_files_runs_exact_four_and_collects_all_reports(self):
        result = self.run_workflows()
        self.assertEqual("workflows", result["suite"])
        self.assertEqual(4, result["passingTests"])
        self.assertEqual(set(reports.PHASES), set(result["phases"]))
        self.assertEqual([], result["reportErrors"])
        self.assertEqual(6, len(self.fixture.commands.published))
        for name, payload in self.embedding_payloads.items():
            self.assertEqual(payload, self.fixture.commands.published[reports.EMBEDDING_ROOT + "/" + name])
        self.assertTrue(all(source.closed for source in self.fixture.commands.descriptors))
        self.assertEqual([runner.TEST, runner.HOST], result["cleanup"]["removedPackages"])
        self.fixture.assert_no_personal_app_calls()
        for args in self.fixture.adb_calls():
            self.assertNotIn("dev.ondevice.ai.sample.qwen", args)
        self.assertEqual({"larger-model.lock.json"}, {path.name for path in (self.fixture.here / "app/build/largerModelTestAssets").iterdir()})

    def test_suite_choices_and_embedding_arguments_are_closed_before_device_calls(self):
        for options in ({"suite": "unknown"}, {"suite": {}}, {"suite": "workflows"},
                        {"suite": "larger-model", "embedding_dir": self.embedding_dir}):
            with self.subTest(options=options):
                with self.assertRaises(runner.RunnerError):
                    self.fixture.run_device(**options)
        self.assertFalse(self.fixture.commands.calls)

    def test_embedding_mismatch_or_catalog_drift_fails_before_any_device_call(self):
        graph = self.embedding_dir / "model.onnx"
        graph.write_bytes(b"wrong")
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        self.assertFalse(self.fixture.commands.calls)
        graph.write_bytes(self.embedding_payloads["model.onnx"])
        self.catalog_path.write_bytes(self.raw_catalog + b" ")
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        self.assertFalse(self.fixture.commands.calls)

    def test_same_digest_catalog_with_wrong_runtime_profile_is_rejected(self):
        changed = json.loads(self.raw_catalog)
        changed["search"]["dimensions"] = 768
        raw = json.dumps(changed).encode()
        self.catalog_path.write_bytes(raw)
        with mock.patch.object(reports, "CATALOG_SHA256", hashlib.sha256(raw).hexdigest()):
            with self.assertRaises(runner.RunnerError):
                self.run_workflows()
        self.assertFalse(self.fixture.commands.calls)

    def test_host_apk_catalog_is_pinned_before_any_installation(self):
        self.fixture.write_apk(runner.HOST, extra={"assets/model-catalog.json": self.raw_catalog + b" "})
        with self.assertRaises(runner.RunnerError):
            self.run_workflows(skip_build=True)
        self.assertFalse(any(args[0] == "install" for args in self.fixture.adb_calls()))

    def test_failed_embedding_dd_never_publishes_embedding_and_cleans_owned_packages(self):
        self.fixture.commands.fail_embedding_transfer = True
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        self.assertEqual(4, len(self.fixture.commands.published))
        self.assertFalse(any(path.startswith(reports.EMBEDDING_ROOT) for path in self.fixture.commands.published))
        self.assertFalse(self.fixture.commands.installed)
        self.assertFalse(self.fixture.commands.staged)
        self.fixture.assert_no_instrumentation()

    def test_post_build_embedding_symlink_or_fifo_swap_is_rejected_before_embedding_dd(self):
        source = self.embedding_dir / "model.onnx"
        for kind in ("symlink", "fifo"):
            self.fixture.commands = WorkflowCommands(self.fixture, self.embedding_profile)
            source.unlink()
            source.write_bytes(self.embedding_payloads["model.onnx"])

            def replace():
                source.unlink()
                source.symlink_to(self.embedding_dir / "vocab.txt") if kind == "symlink" else os.mkfifo(source)

            self.fixture.during_build = replace
            with self.assertRaises(runner.RunnerError):
                self.run_workflows()
            self.assertEqual(4, len(self.fixture.commands.descriptors))
            self.assertFalse(self.fixture.commands.installed)
            self.fixture.assert_no_instrumentation()

    def test_lock_after_embedding_transfer_prevents_instrumentation(self):
        self.fixture.commands.lock_after_embeddings = True
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        self.assertEqual(6, len(self.fixture.commands.published))
        self.fixture.assert_no_instrumentation()
        self.assertFalse(self.fixture.commands.installed)

    def test_missing_or_invalid_report_cannot_be_replaced_by_four_junit_passes(self):
        self.fixture.commands.missing_workflow = "workflow-index"
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        result = self.fixture.report()
        self.assertEqual(["workflow-index"], result["reportErrors"])
        self.assertEqual(3, len(result["phases"]))
        self.assertFalse(self.fixture.commands.installed)

    def test_four_passing_reports_cannot_replace_exact_junit_count(self):
        self.fixture.commands.workflow_output = fixtures.passing_output(1)
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        self.assertEqual("failed", self.fixture.report()["status"])
        self.assertEqual(4, len(self.fixture.report()["phases"]))

    def test_structured_injected_correction_and_unassessed_refusal_are_explicit_and_not_cross06_pass(self):
        for key, value in (("applicationValidationRejectionInjected", False), ("cross06Complete", True),
                           ("refusalAssessed", True), ("boundedCorrectionGenerationCalls", 3),
                           ("missingSemanticValuesInvented", True), ("naturalCorrectionAttempts", 2),
                           ("naturalMalformedOutputCount", 3), ("naturalSyntaxRepairObserved", "true")):
            phase = copy.deepcopy(self.phases["workflow-structured"])
            phase["metrics"][key] = value
            with self.subTest(key=key), self.assertRaises(runner.RunnerError):
                self.validate("workflow-structured", phase)

    def test_every_phase_requires_zero_cleanup_and_actual_provider_counters(self):
        for name, original in self.phases.items():
            for key, value in (("cleanupReservedBytes", 1), ("nativeEmbeddingCalls", 0 if name in {"workflow-index", "workflow-rag"} else 1),
                               ("nativeGenerationCalls", 1 if name == "workflow-index" else 0)):
                phase = copy.deepcopy(original)
                phase["metrics"][key] = value
                with self.subTest(phase=name, key=key), self.assertRaises(runner.RunnerError):
                    self.validate(name, phase)

    def test_session_selection_budget_summary_provenance_and_scope_are_required(self):
        edits = [lambda m: m["selections"].pop(), lambda m: m["selections"][2].update(inputTokens=1921),
                 lambda m: m.update(actualSummaryPasses=0), lambda m: m.update(actualSummaryPasses=7),
                 lambda m: m.update(summarySha256="raw private content"),
                 lambda m: m.update(summaryCoveredThrough=5), lambda m: m.update(summaryResumedAfterStoreReopen=False),
                 lambda m: m.update(automaticBackgroundCompressionAssessed=True),
                 lambda m: m.update(persistenceScope="device_reboot")]
        for edit in edits:
            phase = copy.deepcopy(self.phases["workflow-session"])
            edit(phase["metrics"])
            with self.assertRaises(runner.RunnerError):
                self.validate("workflow-session", phase)
        phase = copy.deepcopy(self.phases["workflow-session"])
        for index, selection in enumerate(phase["metrics"]["selections"]):
            selection.update(retainedTurns=index, omittedTurns=0)
        with self.assertRaises(runner.RunnerError):
            self.validate("workflow-session", phase)

    def test_incremental_index_requires_new_vectors_and_precise_cancellation_scope(self):
        for key, value in (("changedSourceEmbeddedChunks", 0), ("unchangedSourceEmbeddedChunks", 1),
                           ("untouchedSourceVectorsUnchanged", False), ("deletedSourceAbsentAfterStoreReopen", False),
                           ("indexCancellationBoundary", "during_device_reboot"), ("processKillDuringIndexAssessed", True)):
            phase = copy.deepcopy(self.phases["workflow-index"])
            phase["metrics"][key] = value
            with self.subTest(key=key), self.assertRaises(runner.RunnerError):
                self.validate("workflow-index", phase)

    def test_fresh_summary_clear_proof_is_required_and_cannot_be_false_or_missing(self):
        for value in (False, "true", None):
            phase = copy.deepcopy(self.phases["workflow-session"])
            if value is None:
                del phase["metrics"]["freshSummaryRejectedAfterClear"]
            else:
                phase["metrics"]["freshSummaryRejectedAfterClear"] = value
            with self.subTest(value=value), self.assertRaises(runner.RunnerError):
                self.validate("workflow-session", phase)
        del self.fixture.commands.reports["workflow-session"]["metrics"]["freshSummaryRejectedAfterClear"]
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        self.assertEqual("failed", self.fixture.report()["status"])
        self.assertEqual(["workflow-session"], self.fixture.report()["reportErrors"])

    def test_rag_must_drop_passages_count_exact_prompt_and_fit_token_reserve(self):
        for key, value in (("suppliedPassages", 8), ("droppedPassages", 0), ("countAttempts", 1),
                           ("inputTokens", 1921), ("inputCountAccuracy", "EXACT"),
                           ("countedPromptEqualsGeneratedPrompt", False), ("sourceIdentitiesPreserved", False),
                           ("multiTurnRagAssessed", True)):
            phase = copy.deepcopy(self.phases["workflow-rag"])
            phase["metrics"][key] = value
            with self.subTest(key=key), self.assertRaises(runner.RunnerError):
                self.validate("workflow-rag", phase)

    def test_embedding_and_text_provenance_cannot_be_substituted(self):
        for phase_name, key, value in (("workflow-index", "embeddingCatalogSha256", "0" * 64),
                                        ("workflow-rag", "embeddingRuntimeVersion", "other"),
                                        ("workflow-index", "embeddingDimensions", 768),
                                        ("workflow-session", "lockSha256", "0" * 64),
                                        ("workflow-structured", "verifiedAssetSha256", {})):
            phase = copy.deepcopy(self.phases[phase_name])
            phase["metrics"][key] = value
            with self.assertRaises(runner.RunnerError):
                self.validate(phase_name, phase)

    def test_unknown_fields_raw_content_and_failure_on_passing_report_are_rejected(self):
        for key, value in (("prompt", "private"), ("sourcePath", "/private/model"), ("serial", "device")):
            phase = copy.deepcopy(self.phases["workflow-structured"])
            phase["metrics"][key] = value
            with self.assertRaises(runner.RunnerError):
                self.validate("workflow-structured", phase)
        phase = copy.deepcopy(self.phases["workflow-structured"])
        phase["failureClass"] = "AssertionError"
        with self.assertRaises(runner.RunnerError):
            self.validate("workflow-structured", phase)

    def test_failed_partial_report_is_retained_without_a_passing_run(self):
        phase = {"schemaVersion": 1, "status": "failed", "metrics": {}, "failureClass": "AssertionError"}
        self.validate("workflow-structured", phase)
        self.fixture.commands.reports["workflow-structured"] = phase
        with self.assertRaises(runner.RunnerError):
            self.run_workflows()
        result = self.fixture.report()
        self.assertEqual("failed", result["status"])
        self.assertEqual(phase, result["phases"]["workflow-structured"])

    def test_duplicate_nonfinite_and_oversized_json_are_not_saved_as_evidence(self):
        for raw in ('{"schemaVersion":1,"schemaVersion":1,"status":"passed","metrics":{}}',
                    '{"schemaVersion":1,"status":"passed","metrics":{"naturalCorrectionAttempts":NaN}}',
                    " " * 65537):
            self.fixture.commands = WorkflowCommands(self.fixture, self.embedding_profile)
            self.fixture.commands.invalid_workflow = raw
            with self.assertRaises(runner.RunnerError):
                self.run_workflows()
            self.assertIn("workflow-structured", self.fixture.report()["reportErrors"])
            self.assertFalse((self.fixture.last_output / "workflow-structured.json").exists())

    def test_transfer_destinations_and_basenames_are_closed(self):
        asset = self.embedding_profile["assets"][0]
        for root in ("files/other", "../escape", runner.DEVICE_ROOT):
            with self.assertRaises(runner.RunnerError):
                runner._transfer(self.fixture.commands, "adb", "USB-AUTHORIZED", self.embedding_dir, asset, root)
        self.assertFalse(self.fixture.commands.calls)


if __name__ == "__main__":
    unittest.main()
