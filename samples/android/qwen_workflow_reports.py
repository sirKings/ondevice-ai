"""Closed, content-free Qwen workflow evidence and pinned embedding inputs."""

import hashlib
import json
import os
from pathlib import Path
import re

import sample_device as base
from prepare_demo_pack import PreparationError, SEARCH_PROFILE, _no_symlinks, _unique_object


CATALOG_SHA256 = "dd08b7db6b93769932411b884c6c17fa8adea1739360313918a02d7e99f64186"
EMBEDDING_ROOT = "files/qwen-workflow-embeddings"
EMBEDDING_NAMES = {"model.onnx": "graph", "vocab.txt": "vocabulary"}
TEST_CLASS = "dev.ondevice.ai.sample.SampleQwenWorkflowAcceptanceTest"
PHASES = ("workflow-structured", "workflow-session", "workflow-index", "workflow-rag")
COMMON = {"runtimeVersion": "0.20.0", "backend": "CPU", "contextWindowTokens": 2048,
          "requestedOutputTokens": 64, "estimatedResidentBytes": 4294967296,
          "resourceBudgetBytes": 4563402752, "cleanupReservedBytes": 0}
REQUIRED = {
    "workflow-structured": {"mode": "validated_prompt", "typedValueValidated": True,
                            "applicationValidationRejectionInjected": True, "boundedCorrectionGenerationCalls": 2,
                            "boundedCorrectionExhaustedWithoutTypedSuccess": True, "sameAuthorizedProviderOnly": True,
                            "cancelledAfterActualVisibleOutput": True, "unsupportedSchemaRejectedBeforeGeneration": True,
                            "authoredMissingFieldFixtureRejected": True, "missingSemanticValuesInvented": False,
                            "refusalAssessed": False, "cross06Complete": False},
    "workflow-session": {"canonicalTurnsPreserved": 6, "contextEvictionObserved": True, "inputCountAccuracy": "ESTIMATED",
                         "mandatoryOverflowRejectedBeforeGeneration": True, "summaryCoveredThrough": 6,
                         "cancelledSummaryLeftSourceUnchanged": True, "staleSummaryRejectedAfterAppendAndClear": True,
                         "freshSummaryRejectedAfterClear": True,
                         "summaryResumedAfterStoreReopen": True, "summaryUsedBySubsequentRealGeneration": True,
                         "persistenceScope": "sqlite_store_reopen_same_process", "automaticBackgroundCompressionAssessed": False,
                         "summaryFactualAccuracyAssessed": False},
    "workflow-index": {"unchangedSourceEmbeddedChunks": 0, "untouchedSourceVectorsUnchanged": True,
                       "cancelledIndexPreservedPreviousVersion": True, "indexCancellationBoundary": "after_real_embedding_before_commit",
                       "deletedSourceAbsentAfterStoreReopen": True, "retainedDocumentCount": 2,
                       "persistenceScope": "sqlite_store_reopen_same_process", "processKillDuringIndexAssessed": False},
    "workflow-rag": {"retrievedPassages": 8, "inputCountAccuracy": "ESTIMATED", "countedPromptEqualsGeneratedPrompt": True,
                     "sourceIdentitiesPreserved": True, "realLocalResponseCompleted": True,
                     "mandatoryOverflowRejectedBeforeGeneration": True, "multiTurnRagAssessed": False,
                     "answerFactualAccuracyAssessed": False},
}
OBSERVED = {
    "workflow-structured": {"naturalMalformedOutputCount", "naturalSyntaxRepairObserved", "naturalCorrectionAttempts"},
    "workflow-session": {"selections", "actualSummaryPasses", "summarySha256", "sourceHistorySha256"},
    "workflow-index": {"changedSourceEmbeddedChunks"},
    "workflow-rag": {"suppliedPassages", "droppedPassages", "inputTokens", "countAttempts"},
}
COUNTERS = {"nativeGenerationCalls", "nativeEmbeddingCalls", "tokenCountCalls"}
RunnerError = base.RunnerError


def load_embedding_profile(here):
    path = Path(here) / "app/src/main/assets/model-catalog.json"
    try:
        _no_symlinks(path)
        with path.open("rb") as source:
            raw = source.read(16385)
        if len(raw) > 16384 or hashlib.sha256(raw).hexdigest() != CATALOG_SHA256:
            raise RunnerError("Workflow embedding catalog differs from the fixed baseline")
        catalog = json.loads(raw, object_pairs_hook=_unique_object)
        if (type(catalog.get("formatVersion")) is not int or catalog["formatVersion"] != 1
                or catalog.get("search") != SEARCH_PROFILE):
            raise RunnerError("Unsupported workflow embedding runtime profile")
        assets = []
        for name in EMBEDDING_NAMES:
            source = [item for item in catalog["assets"] if item.get("entry") == "search/" + name]
            if len(source) != 1:
                raise RunnerError("Workflow embedding inventory differs")
            asset = source[0]
            if (type(asset.get("sizeBytes")) is not int or not 0 < asset["sizeBytes"] <= 100000000
                    or not isinstance(asset.get("sha256"), str) or not re.fullmatch(r"[0-9a-f]{64}", asset["sha256"])):
                raise RunnerError("Invalid workflow embedding asset bounds")
            assets.append({"path": name, "sizeBytes": asset["sizeBytes"], "sha256": asset["sha256"]})
        return {"catalogSha256": CATALOG_SHA256, "assets": assets}
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError) as failure:
        if isinstance(failure, RunnerError):
            raise
        raise RunnerError("Could not verify the workflow embedding catalog") from None


def verify_embedding_directory(directory, profile, open_source):
    directory = Path(os.path.abspath(directory))
    try:
        _no_symlinks(directory)
        if not directory.is_dir():
            raise RunnerError("A local pinned workflow embedding directory is required")
        for asset in profile["assets"]:
            digest, count = hashlib.sha256(), 0
            with open_source(directory / asset["path"], asset["sizeBytes"]) as source:
                while True:
                    chunk = source.read(min(1048576, asset["sizeBytes"] - count + 1))
                    if not chunk:
                        break
                    count += len(chunk)
                    if count > asset["sizeBytes"]:
                        raise RunnerError("Workflow embedding source exceeds its pinned size")
                    digest.update(chunk)
            if count != asset["sizeBytes"] or digest.hexdigest() != asset["sha256"]:
                raise RunnerError("Workflow embedding source checksum differs")
        return directory
    except (OSError, PreparationError):
        raise RunnerError("Could not verify local workflow embedding inputs") from None


def _integer(value, minimum=0, maximum=10000):
    return type(value) is int and minimum <= value <= maximum


def _selections(value, complete):
    if not isinstance(value, list) or len(value) > 6 or complete and len(value) != 6:
        raise RunnerError("Invalid workflow context selection inventory")
    for index, selection in enumerate(value):
        if (not isinstance(selection, dict) or set(selection) != {"retainedTurns", "omittedTurns", "inputTokens", "countAttempts"}
                or not _integer(selection["retainedTurns"], 0, index) or not _integer(selection["omittedTurns"], 0, index)
                or selection["retainedTurns"] + selection["omittedTurns"] != index
                or index > 0 and selection["retainedTurns"] == 0
                or not _integer(selection["inputTokens"], 1, 1920) or not _integer(selection["countAttempts"], 1, 64)):
            raise RunnerError("Invalid workflow context selection observation")
    if complete and not any(selection["omittedTurns"] > 0 for selection in value):
        raise RunnerError("Workflow context eviction was not observed")


def validate(phase, report, lock, lock_sha, embedding_profile):
    if phase not in PHASES:
        raise RunnerError("Unsupported Qwen workflow phase")
    if (not isinstance(report, dict) or not {"schemaVersion", "status", "metrics"} <= set(report)
            or set(report) - {"schemaVersion", "status", "metrics", "failureClass"}
            or type(report["schemaVersion"]) is not int or report["schemaVersion"] != 1
            or report["status"] not in {"passed", "failed"} or not isinstance(report["metrics"], dict)
            or base._private_identifiers(report)):
        raise RunnerError("Unsupported Qwen workflow report")
    metrics, complete = report["metrics"], report["status"] == "passed"
    provenance = {
        "lockSha256": lock_sha, "modelId": "qwen2.5-1.5b-int8",
        "modelSha256": next(asset["sha256"] for asset in lock["assets"] if asset["path"] == "model.litertlm"),
        "verifiedAssetSha256": {role: next(asset["sha256"] for asset in lock["assets"] if asset["path"] == name)
                                for name, role in {"model.litertlm": "model", "conversion-card.md": "conversionCard",
                                                   "upstream-card.md": "upstreamCard", "LICENSE": "license"}.items()},
    }
    if phase in {"workflow-index", "workflow-rag"}:
        provenance.update(embeddingCatalogSha256=embedding_profile["catalogSha256"],
                          embeddingAssetSha256={EMBEDDING_NAMES[a["path"]]: a["sha256"] for a in embedding_profile["assets"]},
                          embeddingRuntimeVersion="1.24.3", embeddingDimensions=384)
    expected = {**COMMON, **REQUIRED[phase], **provenance}
    allowed = set(expected) | OBSERVED[phase] | COUNTERS
    if set(metrics) - allowed:
        raise RunnerError("Qwen workflow report contains unsupported fields")
    if complete and ("failureClass" in report or set(metrics) != allowed):
        raise RunnerError("A passing Qwen workflow requires every completion metric and no failure")
    if not complete and (not isinstance(report.get("failureClass"), str)
                         or not re.fullmatch(r"[A-Za-z][A-Za-z0-9_$]{0,100}", report["failureClass"])):
        raise RunnerError("Invalid Qwen workflow failure classification")
    for key, value in metrics.items():
        if key in expected:
            if type(value) is not type(expected[key]) or value != expected[key]:
                raise RunnerError("Qwen workflow provenance, qualification or completion metric differs")
        elif key in {"summarySha256", "sourceHistorySha256"}:
            if not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value):
                raise RunnerError("Invalid Qwen workflow content digest")
        elif key == "selections":
            _selections(value, complete)
        elif key == "naturalSyntaxRepairObserved":
            if type(value) is not bool:
                raise RunnerError("Natural syntax repair must be an explicit observation")
        elif not _integer(value):
            raise RunnerError("Qwen workflow observations must be bounded integers")
    if not complete:
        return
    index = phase == "workflow-index"
    embedding = phase in {"workflow-index", "workflow-rag"}
    if (not _integer(metrics["nativeGenerationCalls"], 0 if index else 1)
            or index and metrics["nativeGenerationCalls"] != 0
            or not _integer(metrics["nativeEmbeddingCalls"], 1 if embedding else 0)
            or not embedding and metrics["nativeEmbeddingCalls"] != 0
            or not _integer(metrics["tokenCountCalls"], 0 if index else 1)
            or index and metrics["tokenCountCalls"] != 0):
        raise RunnerError("Qwen workflows require actual native calls for their declared providers")
    if phase == "workflow-structured":
        if not _integer(metrics["naturalCorrectionAttempts"], 0, 1) or not _integer(metrics["naturalMalformedOutputCount"], 0, 2):
            raise RunnerError("Natural structured-output observations exceed the bounded request")
    elif phase == "workflow-session":
        if not _integer(metrics["actualSummaryPasses"], 1, 6):
            raise RunnerError("A real local summary pass must complete")
    elif phase == "workflow-index":
        if not _integer(metrics["changedSourceEmbeddedChunks"], 1, 256):
            raise RunnerError("An updated source must use actual new embeddings")
    elif (not _integer(metrics["suppliedPassages"], 1, 7)
          or metrics["droppedPassages"] != 8 - metrics["suppliedPassages"]
          or not _integer(metrics["inputTokens"], 1, 1920) or not _integer(metrics["countAttempts"], 2, 8)):
        raise RunnerError("Workflow RAG must fit the counted prompt by dropping actual passages")


def collect(invoke, adb, serial, lock, lock_sha, embedding_profile, destination):
    reports, errors = {}, []
    for phase in PHASES:
        try:
            result = base._adb(invoke, adb, serial,
                               ["exec-out", "run-as", base.HOST, "head", "-c", "65537", f"files/sample-validation/{phase}.json"],
                               "Could not collect a Qwen workflow report")
            if len(result.stdout.encode("utf-8")) > 65536 or serial in result.stdout:
                raise RunnerError("Qwen workflow report exceeds its bounded private contract")
            report = json.loads(result.stdout, object_pairs_hook=_unique_object,
                                parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))
            validate(phase, report, lock, lock_sha, embedding_profile)
            reports[phase] = report
            (Path(destination) / f"{phase}.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
            if report["status"] != "passed":
                errors.append(phase)
        except (RunnerError, OSError, ValueError, UnicodeError, TypeError, AttributeError, RecursionError):
            errors.append(phase)
    return reports, errors
