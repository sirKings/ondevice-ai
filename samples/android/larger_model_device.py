#!/usr/bin/env python3
"""Run one isolated ARM64 real-model acceptance using already verified local weights.

No downloads, demo-app operations, device-setting changes, or cloud calls. An
explicit authorized device selector and a new output directory are mandatory.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import signal
import stat
import subprocess
import sys
import tempfile
import zipfile

import sample_device as base
import qwen_workflow_reports as workflows
from prepare_demo_pack import PreparationError, _no_symlinks, _unique_object


HERE = Path(__file__).resolve().parent
MODEL_ID = "qwen2.5-1.5b-int8"
LOCK_RELATIVE = "validation/text-models/qwen2.5-1.5b-int8.lock.json"
LOCK_SHA256 = "cf599114d924655a4692272b5870fdf3706cb94a48697bcdac519bfd54f0c457"
LOCK_ASSET = "assets/larger-model.lock.json"
HOST = base.HOST
TEST = base.TEST
RUNNER = base.RUNNER
TEST_CLASS = "dev.ondevice.ai.sample.SampleLargerModelAcceptanceTest"
DEVICE_ROOT = "files/larger-model-validation/" + MODEL_ID
REPORT_FILE = "files/sample-validation/larger-model.json"
ASSET_ROLES = {"model.litertlm": "model", "conversion-card.md": "conversionCard",
               "upstream-card.md": "upstreamCard", "LICENSE": "license"}
PROFILE = {"name": "LiteRT-LM", "version": "0.20.0", "backend": "CPU",
           "contextWindowTokens": 2048, "artifactContextWindowTokens": 4096,
           "maxOutputTokens": 64, "estimatedResidentBytes": 4294967296,
           "resourceBudgetBytes": 4294967296}
POSITIVE = {"verifiedAssetCount": 4, "runtimeVersion": "0.20.0", "backend": "CPU",
            "contextWindowTokens": 2048, "requestedOutputTokens": 64,
            "estimatedResidentBytes": 4294967296, "resourceBudgetBytes": 4294967296,
            "idempotentLoadReservationUnchanged": True, "completed": True,
            "nativeRequiredTypedObjectValidated": True, "structuredCorrections": 0,
            "structuredRepaired": False, "nativeStructuredCalls": 1,
            "activeVisibleCancellationAcknowledged": True, "nativeTerminalBeforeCollectorJoin": True,
            "realReuseCompleted": True, "reloadCompleted": True, "cleanupReservedBytes": 0,
            "nativeLoadCalls": 2, "lateNativeCallbacks": 0, "inputCountAccuracy": "ESTIMATED"}
OBSERVED = {"loadMillis", "inputTokenCount", "firstVisibleMillis", "generationMillis", "outputCharacters",
            "nativeCancelToAcknowledgementMillis", "durationMillis", "nativeUsageKnown", "nativeOutputTokens",
            "memorySnapshots", "memoryPreflight"}
FAILURES = {"TEST_HOST_REQUIRED", "FOREGROUND_REQUIRED", "LOCK_MISMATCH", "ASSET_MISMATCH",
            "INSUFFICIENT_MEMORY", "MODEL_LOAD_FAILED", "TOKEN_COUNT_INVALID", "GENERATION_FAILED",
            "STRUCTURED_VALIDATION_FAILED", "CANCELLATION_NOT_ACKNOWLEDGED", "CLEANUP_FAILED", "TIMEOUT",
            "UNEXPECTED_HARNESS_FAILURE"}
RunnerError = base.RunnerError


def _json(raw):
    return json.loads(raw, object_pairs_hook=_unique_object,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))


def _load_lock(here):
    try:
        path = here.parents[1] / LOCK_RELATIVE
        _no_symlinks(path)
        with path.open("rb") as source:
            raw = source.read(32769)
        if len(raw) > 32768 or hashlib.sha256(raw).hexdigest() != LOCK_SHA256:
            raise RunnerError("The larger-model lock does not match the fixed reviewed profile")
        lock = _json(raw)
        if (not isinstance(lock, dict) or lock.get("schemaVersion") != 1 or type(lock["schemaVersion"]) is not int
                or lock.get("id") != MODEL_ID or lock.get("runtime") != PROFILE
                or lock.get("license") != "Apache-2.0" or lock.get("format") != "litertlm"
                or lock.get("parameterCount") != 1540000000):
            raise RunnerError("Unsupported larger-model identity or runtime profile")
        assets = lock.get("assets")
        if (not isinstance(assets, list) or len(assets) != 4
                or any(not isinstance(asset, dict) for asset in assets)
                or {asset.get("path") for asset in assets} != set(ASSET_ROLES)):
            raise RunnerError("Unsupported larger-model asset inventory")
        for asset in assets:
            if (type(asset.get("sizeBytes")) is not int or not 0 < asset["sizeBytes"] <= 2_000_000_000
                    or not isinstance(asset.get("sha256"), str) or not re.fullmatch(r"[0-9a-f]{64}", asset["sha256"])):
                raise RunnerError("Invalid larger-model asset bounds")
        return lock, raw
    except (OSError, ValueError, UnicodeError, RecursionError, KeyError, TypeError) as failure:
        if isinstance(failure, RunnerError):
            raise
        raise RunnerError("Could not verify the fixed larger-model lock") from None


def _verify_models(model_dir, lock):
    try:
        directory = Path(os.path.abspath(model_dir))
        _no_symlinks(directory)
        if not directory.is_dir():
            raise RunnerError("A local verified larger-model directory is required")
        for asset in lock["assets"]:
            path = directory / asset["path"]
            _no_symlinks(path)
            if not path.is_file() or path.stat().st_size != asset["sizeBytes"]:
                raise RunnerError("Larger-model source size differs from the reviewed lock")
            with path.open("rb") as source:
                metadata = os.fstat(source.fileno())
                if not stat.S_ISREG(metadata.st_mode) or metadata.st_size != asset["sizeBytes"]:
                    raise RunnerError("Larger-model source size differs from the reviewed lock")
                digest, count = hashlib.sha256(), 0
                while True:
                    chunk = source.read(min(1048576, asset["sizeBytes"] - count + 1))
                    if not chunk:
                        break
                    count += len(chunk)
                    if count > asset["sizeBytes"]:
                        raise RunnerError("Larger-model source changed during verification")
                    digest.update(chunk)
                if count != asset["sizeBytes"] or digest.hexdigest() != asset["sha256"]:
                    raise RunnerError("Larger-model source checksum differs from the reviewed lock")
        return directory
    except (OSError, PreparationError):
        raise RunnerError("Could not verify the local larger-model files") from None


def _stage_lock(here, raw):
    target = here / "app/build/largerModelTestAssets/larger-model.lock.json"
    temporary = None
    try:
        _no_symlinks(target)
        target.parent.mkdir(parents=True, exist_ok=True)
        _no_symlinks(target)
        if any(path.name != target.name for path in target.parent.iterdir()):
            raise RunnerError("Larger-model APK asset staging contains unexpected files")
        with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".larger-lock-", delete=False) as output:
            temporary = Path(output.name)
            output.write(raw)
        if base._digest(temporary) != LOCK_SHA256:
            raise RunnerError("The staged larger-model lock changed")
        temporary.replace(target)
    except (OSError, PreparationError):
        raise RunnerError("Could not stage the verified larger-model lock") from None
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _inspect_apk(invoke, aapt, apk, package, catalog_sha=None):
    proof = base._inspect_apk(invoke, aapt, apk, package, "arm64-v8a", catalog_sha=catalog_sha)
    try:
        with zipfile.ZipFile(apk) as archive:
            entries = archive.infolist()
            if len(entries) > 32768 or len({item.filename for item in entries}) != len(entries):
                raise RunnerError("Unsupported larger-model APK archive inventory")
            for item in entries:
                name = item.filename.lower()
                debug_metadata = (item.filename == "DebugProbesKt.bin" and not item.is_dir()
                                  and 0 < item.file_size <= 65536)
                if (name.endswith((".zip", ".litertlm", ".onnx", ".tflite", ".gguf", ".safetensors", ".bin")) and not debug_metadata
                        or name.startswith("assets/") and item.file_size > 262144
                        or name.startswith("lib/") and name.split("/")[1] != "arm64-v8a"):
                    raise RunnerError("Larger-model APKs must not embed model weights or ZIP archives")
            if package == TEST:
                with archive.open(LOCK_ASSET) as source:
                    raw = source.read(32769)
                if len(raw) > 32768 or hashlib.sha256(raw).hexdigest() != LOCK_SHA256:
                    raise RunnerError("The test APK larger-model lock differs; rebuild without --skip-build")
            elif LOCK_ASSET in archive.namelist():
                raise RunnerError("The larger-model lock belongs only in the instrumentation APK")
        return proof
    except (OSError, KeyError, zipfile.BadZipFile):
        raise RunnerError("Could not verify the weight-free larger-model APK assets") from None


def _transfer_source(path, size):
    descriptor = None
    try:
        _no_symlinks(path)
        # A build may have taken minutes since verification. Open the leaf without
        # following a replacement symlink or blocking on a replacement FIFO.
        descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        metadata = os.fstat(descriptor)
        if not stat.S_ISREG(metadata.st_mode) or metadata.st_size != size:
            raise RunnerError("Larger-model source changed before transfer")
        source = os.fdopen(descriptor, "rb")
        descriptor = None
        return source
    except (OSError, PreparationError):
        raise RunnerError("Could not safely open the verified larger-model source") from None
    finally:
        if descriptor is not None:
            os.close(descriptor)


def _transfer(invoke, adb, serial, directory, asset, device_root=DEVICE_ROOT):
    name = asset["path"]
    allowed = {DEVICE_ROOT: ASSET_ROLES, workflows.EMBEDDING_ROOT: workflows.EMBEDDING_NAMES}
    if device_root not in allowed or name not in allowed[device_root]:
        raise RunnerError("Unsupported larger-model transfer destination or asset")
    staging = device_root + "/." + name + ".staging"
    final = device_root + "/" + name
    try:
        # shell -T closes its binary stdin and waits for dd's remote exit status.
        # subprocess receives an actual file descriptor, never a Python bytes copy.
        with _transfer_source(directory / name, asset["sizeBytes"]) as source:
            base._adb(invoke, adb, serial, ["shell", "-T", "run-as", HOST, "dd", "of=" + staging, "bs=1048576"],
                      "Could not stream a larger-model asset", timeout=900, stdin=source)
        result = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", HOST, "wc", "-c", staging],
                           "Could not measure the larger-model transfer")
        measured = re.fullmatch(r"\s*([0-9]+)\s+" + re.escape(staging) + r"\s*", result.stdout)
        if measured is None or int(measured.group(1)) != asset["sizeBytes"]:
            raise RunnerError("Transferred larger-model asset size differs")
        result = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", HOST, "sha256sum", staging],
                           "Could not verify the larger-model transfer", timeout=180)
        digest = re.fullmatch(r"([0-9a-f]{64})\s+" + re.escape(staging) + r"\s*", result.stdout)
        if digest is None or digest.group(1) != asset["sha256"]:
            raise RunnerError("Transferred larger-model asset checksum differs")
        base._adb(invoke, adb, serial, ["shell", "run-as", HOST, "mv", staging, final],
                  "Could not publish a verified larger-model asset")
        return {"sizeBytes": asset["sizeBytes"], "sha256": asset["sha256"], "transport": "adb-shell-no-pty"}
    finally:
        base._adb(invoke, adb, serial, ["shell", "run-as", HOST, "rm", "-f", staging],
                  "Could not remove larger-model transfer staging")


def _integer(value, minimum=0, maximum=2**63 - 1):
    return type(value) is int and minimum <= value <= maximum


def _validate_phase(report, lock):
    if (not isinstance(report, dict) or not {"schemaVersion", "status", "metrics"} <= set(report)
            or set(report) - {"schemaVersion", "status", "metrics", "failureReason"}
            or type(report["schemaVersion"]) is not int or report["schemaVersion"] != 1
            or report["status"] not in {"passed", "failed"} or not isinstance(report["metrics"], dict)
            or base._private_identifiers(report)):
        raise RunnerError("Unsupported larger-model phase report")
    metrics = report["metrics"]
    provenance = {"lockSha256": LOCK_SHA256, "modelId": MODEL_ID,
                  "modelSha256": next(asset["sha256"] for asset in lock["assets"] if asset["path"] == "model.litertlm"),
                  "verifiedAssetSha256": {ASSET_ROLES[asset["path"]]: asset["sha256"] for asset in lock["assets"]}}
    if set(metrics) - (set(POSITIVE) | OBSERVED | set(provenance)):
        raise RunnerError("Larger-model report contains unsupported fields")
    preflight = metrics.get("memoryPreflight")
    if preflight is not None and (
            not isinstance(preflight, dict)
            or set(preflight) != {"availableBytes", "totalBytes", "minimumAvailableBytes", "lowMemory"}
            or not _integer(preflight["availableBytes"])
            or not _integer(preflight["totalBytes"], 1)
            or preflight["minimumAvailableBytes"] != 3221225472
            or type(preflight["minimumAvailableBytes"]) is not int
            or type(preflight["lowMemory"]) is not bool
            or preflight["availableBytes"] > preflight["totalBytes"]):
        raise RunnerError("Invalid larger-model memory preflight")
    snapshots = metrics.get("memorySnapshots")
    if snapshots is not None:
        if not isinstance(snapshots, dict) or set(snapshots) - {"beforeLoad", "afterLoad", "afterGeneration", "afterUnload"}:
            raise RunnerError("Invalid larger-model memory snapshot inventory")
        for snapshot in snapshots.values():
            if (not isinstance(snapshot, dict) or set(snapshot) != {"processPssKb", "nativeHeapAllocatedBytes", "scope"}
                    or not _integer(snapshot["processPssKb"], 1) or not _integer(snapshot["nativeHeapAllocatedBytes"])
                    or snapshot["scope"] != "process_snapshot_not_peak"):
                raise RunnerError("Invalid larger-model process memory snapshot")
    if report["status"] == "failed":
        if report.get("failureReason") not in FAILURES:
            raise RunnerError("Unsupported larger-model failure classification")
        # Failed receipts can be incomplete, but never admit arbitrary private strings/objects.
        for key, value in metrics.items():
            if key in provenance and value != provenance[key]:
                raise RunnerError("Failed larger-model provenance differs")
            if key not in provenance and key not in {"memorySnapshots", "memoryPreflight"} and not isinstance(value, (int, float, bool)):
                if key not in {"runtimeVersion", "backend", "inputCountAccuracy"} or value not in {"0.20.0", "CPU", "ESTIMATED"}:
                    raise RunnerError("Unsupported larger-model failure metric")
            if isinstance(value, float) and not math.isfinite(value):
                raise RunnerError("Unsupported larger-model failure metric")
        return
    if "failureReason" in report:
        raise RunnerError("A passing larger-model report cannot carry a failure")
    for key, value in {**POSITIVE, **provenance}.items():
        if type(metrics.get(key)) is not type(value) or metrics[key] != value:
            raise RunnerError("Larger-model phase lacks required provenance, completion, cancellation or cleanup evidence")
    for key in ("loadMillis", "firstVisibleMillis", "generationMillis", "durationMillis"):
        if not _integer(metrics.get(key), maximum=900000):
            raise RunnerError("Invalid larger-model timing observation")
    if (not _integer(metrics.get("inputTokenCount"), 1, 2048)
            or not _integer(metrics.get("outputCharacters"), 1, 16384)
            or metrics["firstVisibleMillis"] > metrics["generationMillis"]):
        raise RunnerError("Invalid larger-model token or output observation")
    cancellation = metrics.get("nativeCancelToAcknowledgementMillis")
    if type(cancellation) not in (int, float) or not math.isfinite(cancellation) or not 0 <= cancellation <= 900000:
        raise RunnerError("Invalid larger-model cancellation observation")
    usage = metrics.get("nativeUsageKnown")
    if type(usage) is not bool or (usage and not _integer(metrics.get("nativeOutputTokens"), 1, 64)) or (not usage and "nativeOutputTokens" in metrics):
        raise RunnerError("Larger-model native usage must reflect actual availability")
    if (preflight is None or preflight["availableBytes"] < preflight["minimumAvailableBytes"]
            or preflight["lowMemory"] is not False):
        raise RunnerError("Invalid larger-model memory preflight")
    if not isinstance(snapshots, dict) or set(snapshots) != {"beforeLoad", "afterLoad", "afterGeneration", "afterUnload"}:
        raise RunnerError("Missing larger-model memory snapshots")


def _collect(invoke, adb, serial, lock, destination):
    result = base._adb(invoke, adb, serial, ["exec-out", "run-as", HOST, "head", "-c", "65537", REPORT_FILE],
                       "Could not collect the larger-model phase report")
    raw = result.stdout
    if len(raw.encode("utf-8")) > 65536 or serial in raw:
        raise RunnerError("Larger-model phase report exceeds its private bounded contract")
    try:
        report = _json(raw)
        _validate_phase(report, lock)
    except (ValueError, UnicodeError, RecursionError, TypeError):
        raise RunnerError("Larger-model phase report is missing or invalid") from None
    (destination / "larger-model.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    return report


def run(serial, model_dir, skip_build=False, output=None, here=HERE, adb=None, aapt=None,
        invoke=subprocess.run, build_runner=None, suite="larger-model", embedding_dir=None):
    if not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:\[\]-]{0,255}", serial):
        raise RunnerError("An explicit valid device selector is required")
    if (not isinstance(suite, str) or suite not in {"larger-model", "workflows"}
            or (suite == "workflows") != (embedding_dir is not None)):
        raise RunnerError("The workflows suite requires --embedding-dir; the larger-model suite does not accept it")
    here = Path(here).resolve()
    root = here.parents[1]
    destination = Path(output or here / "build/larger-model-results" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")).resolve()
    try:
        destination.mkdir(parents=True, exist_ok=False)
    except OSError:
        raise RunnerError("A new writable result directory is required") from None
    report = {"schemaVersion": 1, "status": "failed", "suite": suite, "abi": "arm64-v8a",
              "recordedAt": datetime.now(timezone.utc).isoformat(), "phases": {}}
    attempted, installed, removed, cleanup_errors = [], [], [], []
    failure, lock, started = None, None, False
    try:
        lock, raw_lock = _load_lock(here)
        directory = _verify_models(model_dir, lock)
        embedding_profile = None
        if suite == "workflows":
            embedding_profile = workflows.load_embedding_profile(here)
            embedding_dir = workflows.verify_embedding_directory(embedding_dir, embedding_profile, _transfer_source)
            report["embeddingCatalogSha256"] = embedding_profile["catalogSha256"]
        report["modelId"], report["lockSha256"] = MODEL_ID, LOCK_SHA256
        adb = adb or base._find_adb()
        state = base._adb(invoke, adb, serial, ["get-state"], "The selected device is unavailable or unauthorized")
        if state.stdout.strip() != "device":
            raise RunnerError("The selected device is unavailable or unauthorized")
        abi = base._adb(invoke, adb, serial, ["shell", "getprop", "ro.product.cpu.abilist"], "Could not inspect the selected device ABI")
        if "arm64-v8a" not in abi.stdout.strip().split(","):
            raise RunnerError("Larger-model acceptance requires an ARM64 device")
        base._require_test_device_ready(invoke, adb, serial)
        for package in (HOST, TEST):
            if base._present(invoke, adb, serial, package):
                raise RunnerError("An isolated test package already exists; no packages were changed")
        _stage_lock(here, raw_lock)
        if not skip_build:
            command = [str(root / "gradlew"), "-p", str(root), ":sample-android:assembleAutomationDebug",
                       ":sample-android:assembleAutomationDebugAndroidTest", "-PsampleLargerModelTests=true",
                       "-PsampleModelTests=false", "-PsampleAbi=arm64-v8a", "--console=plain", "--no-daemon",
                       "--no-parallel", "--max-workers=2"]
            if (build_runner or base._build)(command, timeout_seconds=1200):
                raise RunnerError("Larger-model APK build failed or exceeded its deadline")
        apks = {
            HOST: base._apk_output(here / "app/build/outputs/apk/automation/debug", HOST, "automationDebug"),
            TEST: base._apk_output(here / "app/build/outputs/apk/androidTest/automation/debug", TEST, "automationDebugAndroidTest"),
        }
        aapt = aapt or base._find_aapt(adb)
        report["apks"] = {
            package: _inspect_apk(invoke, aapt, apk, package,
                                  embedding_profile["catalogSha256"] if embedding_profile is not None and package == HOST else None)
            for package, apk in apks.items()
        }
        for package in (HOST, TEST):
            if base._present(invoke, adb, serial, package):
                raise RunnerError("An isolated test package appeared before installation; it was left untouched")
        for package, apk in apks.items():
            if base._present(invoke, adb, serial, package):
                raise RunnerError("An isolated test package appeared during installation; it was left untouched")
            attempted.append(package)
            result = base._adb(invoke, adb, serial, ["install", "-t", str(apk)], "Could not install a larger-model test APK", timeout=180, check=False)
            if "INSTALL_FAILED_ALREADY_EXISTS" in result.stdout + result.stderr:
                attempted.remove(package)
                raise RunnerError("A competing test installation appeared; it was left untouched")
            if result.returncode or re.search(r"(?m)^Success\s*$", result.stdout) is None:
                raise RunnerError("Could not confirm larger-model test APK installation")
            installed.append(package)
        # A long build can outlive the unlocked interval. Check before prelaunch or file transfer.
        base._require_test_device_ready(invoke, adb, serial)
        launched = base._adb(invoke, adb, serial, ["shell", "am", "start", "-W", "-n", HOST + "/dev.ondevice.ai.sample.MainActivity"],
                             "Could not launch the owned larger-model transfer window", timeout=60)
        if re.search(r"(?m)^Status:\s*ok\s*$", launched.stdout) is None:
            raise RunnerError("Could not confirm the owned larger-model transfer window")
        base._adb(invoke, adb, serial, ["shell", "run-as", HOST, "mkdir", "-p", DEVICE_ROOT], "Could not prepare private larger-model storage")
        report["transfers"] = {}
        for asset in lock["assets"]:
            report["transfers"][ASSET_ROLES[asset["path"]]] = _transfer(invoke, adb, serial, directory, asset)
        if suite == "workflows":
            base._adb(invoke, adb, serial, ["shell", "run-as", HOST, "mkdir", "-p", workflows.EMBEDDING_ROOT],
                      "Could not prepare private workflow embedding storage")
            report["embeddingTransfers"] = {}
            for asset in embedding_profile["assets"]:
                report["embeddingTransfers"][workflows.EMBEDDING_NAMES[asset["path"]]] = _transfer(
                    invoke, adb, serial, embedding_dir, asset, workflows.EMBEDDING_ROOT)
        base._require_test_device_ready(invoke, adb, serial)
        started = True
        selector, count = (workflows.TEST_CLASS, 4) if suite == "workflows" else (TEST_CLASS, 1)
        result = base._adb(invoke, adb, serial,
                           ["shell", "am", "instrument", "-w", "-r", "-e", "disableAnalytics", "true", "-e", "class", selector, TEST + "/" + RUNNER],
                           "Larger-model instrumentation failed or exceeded its deadline", timeout=1200, check=False)
        raw = result.stdout + result.stderr
        if len(raw.encode("utf-8")) > 1048576 or result.returncode or not base._instrumentation_passed(raw, count):
            raise RunnerError("Qwen workflow instrumentation did not report exactly four passing tests" if suite == "workflows"
                              else "Larger-model instrumentation did not report exactly one passing test")
        report["passingTests"] = count
    except BaseException as caught:
        failure = caught
    finally:
        for package in attempted:
            if package not in installed:
                try:
                    if base._present(invoke, adb, serial, package):
                        cleanup_errors.append("unconfirmed-ownership:" + package)
                except BaseException as caught:
                    cleanup_errors.append("install-state:" + package)
                    failure = failure or caught
        if started:
            try:
                if suite == "workflows":
                    report["phases"], report["reportErrors"] = workflows.collect(
                        invoke, adb, serial, lock, LOCK_SHA256, embedding_profile, destination)
                    if report["reportErrors"]:
                        failure = failure or RunnerError("Qwen workflow reports are missing, invalid or failed")
                else:
                    phase = _collect(invoke, adb, serial, lock, destination)
                    report["phases"]["larger-model"] = phase
                    if phase["status"] != "passed":
                        failure = failure or RunnerError("Larger-model phase did not pass")
            except BaseException as caught:
                failure = failure or caught
        if HOST in installed:
            try:
                base._adb(invoke, adb, serial, ["shell", "am", "force-stop", HOST], "Could not stop the owned larger-model host")
            except BaseException as caught:
                cleanup_errors.append("force-stop")
                failure = failure or caught
        for package in reversed(installed):
            try:
                result = base._adb(invoke, adb, serial, ["uninstall", package], "Could not remove an owned larger-model test package")
                if re.search(r"(?m)^Success\s*$", result.stdout) is None:
                    raise RunnerError("Could not confirm larger-model test package removal")
                removed.append(package)
            except BaseException as caught:
                cleanup_errors.append(package)
                failure = failure or caught
        report["cleanup"] = {"removedPackages": removed, "errors": cleanup_errors}
        report["status"] = "passed" if failure is None else "failed"
        if failure is not None:
            report["failure"] = base._install_failure_message(failure, "Larger-model acceptance was interrupted or could not complete", cleanup_errors)
        try:
            (destination / "report.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
        except OSError:
            failure = failure or RunnerError("Could not save larger-model execution evidence")
    if failure is not None:
        if isinstance(failure, (KeyboardInterrupt, base._Interrupted)):
            raise failure
        error = failure if isinstance(failure, RunnerError) else RunnerError("Could not complete larger-model acceptance")
        if any(item.startswith(("unconfirmed-ownership:", "install-state:")) for item in cleanup_errors):
            error = RunnerError(report["failure"])
        error.report_path = destination / "report.json"
        raise error from None
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Explicit authorized adb selector; never saved in reports")
    parser.add_argument("--model-dir", required=True, type=Path, help="Previously downloaded, pinned model directory")
    parser.add_argument("--suite", choices=("larger-model", "workflows"), default="larger-model")
    parser.add_argument("--embedding-dir", type=Path, help="Pinned model.onnx/vocab.txt directory; required only for workflows")
    parser.add_argument("--skip-build", action="store_true", help="Verify and reuse existing larger-model APKs")
    parser.add_argument("--output", type=Path, help="A new result directory")
    parser.add_argument("--adb", type=Path)
    parser.add_argument("--aapt", type=Path)
    args = parser.parse_args(argv)
    previous, interrupted = {}, False

    def stop(number, _frame):
        nonlocal interrupted
        if not interrupted:
            interrupted = True
            raise base._Interrupted(number)

    try:
        for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            previous[number] = signal.signal(number, stop)
        result = run(args.serial, args.model_dir, args.skip_build, args.output, adb=args.adb, aapt=args.aapt,
                     suite=args.suite, embedding_dir=args.embedding_dir)
        print("Isolated larger-model acceptance passed")
        return 0 if result["status"] == "passed" else 1
    except RunnerError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (KeyboardInterrupt, base._Interrupted):
        print("Larger-model acceptance interrupted; owned-package cleanup was attempted", file=sys.stderr)
        return 130
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


if __name__ == "__main__":
    raise SystemExit(main())
