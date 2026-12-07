#!/usr/bin/env python3
"""Run the fixed experimental Qwen CPU benchmark on an explicitly selected device.

The target is nondebuggable. Only the owned, debuggable instrumentation package
receives files through run-as; its signature-protected provider permits the target read access.
No downloads, ordinary/manual app changes, device settings, or production qualification.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile

import larger_model_device as larger
import sample_device as base
from prepare_demo_pack import PreparationError, _no_symlinks


HERE = Path(__file__).resolve().parent
HOST, TEST, RUNNER = base.HOST, base.TEST, base.RUNNER
MODEL_ID, LOCK_SHA256 = larger.MODEL_ID, larger.LOCK_SHA256
TEST_CLASS = "dev.ondevice.ai.sample.SampleQwenBenchmarkTest#sustainedRealQwenCpuMeetsProvisionalBudget"
PROVIDER = "dev.ondevice.ai.sample.BenchmarkAssetProvider"
AUTHORITY = TEST + ".benchmark-files"
READ_PERMISSION = TEST + ".permission.READ_BENCHMARK_ASSETS"
DEVICE_ROOT = "files/benchmark-assets"
MAX_RECEIPT_BYTES = 196608
THRESHOLDS = {"steadyDurationMillis": 300000, "minimumRequests": 20, "perRequestTimeoutMillis": 30000,
              "firstVisibleP95Millis": 5000, "completionP95Millis": 10000, "rssHighWaterBytes": 3221225472,
              "thermalAbortStatus": 3, "overallDeadlineMillis": 420000}
REQUEST_COLUMNS = ["firstVisibleMillis", "completionMillis", "outputCharacters"]
SAMPLE_COLUMNS = ["elapsedMillis", "thermalStatus", "processPssKb", "nativeHeapAllocatedBytes",
                  "batteryTemperatureTenthsC", "batteryStatus", "currentMicroamps", "energyNanowattHours"]
FIXED = {"modelId": MODEL_ID, "runtimeVersion": "0.20.0", "backend": "CPU", "verifiedAssetCount": 4,
         "contextWindowTokens": 2048, "requestedOutputTokens": 64, "resourceBudgetBytes": 4294967296,
         "targetDebuggable": False, "transportDebuggable": True, "thresholds": THRESHOLDS,
         "warmupRequests": 1, "warmupExcluded": True, "nativeUsageKnown": False,
         "pssScope": "sampled_process_snapshots_not_true_peak", "rssScope": "process_lifetime_VmHWM_not_model_attributed",
         "energyScope": "device_observations_not_model_attributed", "batteryEnergyQualified": False,
         "uiFrameTimingAssessed": False, "ragAssessed": False, "deviceMatrixAssessed": False,
         "productionPerformanceQualified": False, "cleanupReservedBytes": 0, "lateNativeCallbacks": 0,
         "nativeFailureCallbacks": 0, "requestColumns": REQUEST_COLUMNS, "sampleColumns": SAMPLE_COLUMNS}
FIXED.update(setupStage="complete", assetPermissionReady=True)
OBSERVED = {"measuredDurationMillis", "measuredRequestCount", "requests", "samples", "firstVisibleP95Millis",
            "completionP95Millis", "rssHighWaterBytes", "maximumThermalStatus", "nativeStreamCalls", "durationMillis",
            "memoryPreflight", "assetPermissionProbeCount"}
SETUP_STAGES = {"identity", "foreground", "asset_permission", "asset_lock", "asset_copy", "memory_preflight",
                "native_load", "warmup", "measured", "cleanup", "complete"}
FAILURE_CLASSES = {"CLASS_CAST", "SECURITY", "IO", "TIMEOUT", "ASSERTION", "BENCHMARK_FAILURE", "OTHER"}
FAILURES = {"WRONG_TARGET", "WRONG_BUILD", "LOCK_MISMATCH", "ASSET_TRANSFER", "ASSET_MISMATCH", "INSUFFICIENT_MEMORY",
            "THERMAL_UNAVAILABLE", "THERMAL_LIMIT", "LOAD_FAILED", "REQUEST_FAILED", "REQUEST_TIMEOUT", "NATIVE_PROTOCOL",
            "FIRST_VISIBLE_BUDGET", "COMPLETION_BUDGET", "RSS_UNAVAILABLE", "RSS_BUDGET", "WORKLOAD_INCOMPLETE",
            "RECORD_LIMIT", "RECEIPT_LIMIT", "CLEANUP_FAILED", "DEADLINE_EXCEEDED", "HARNESS_FAILURE"}
RunnerError = base.RunnerError


def _integer(value, minimum=0, maximum=2**63 - 1):
    return type(value) is int and minimum <= value <= maximum


def _same(actual, expected):
    if type(actual) is not type(expected):
        return False
    if isinstance(expected, dict):
        return actual.keys() == expected.keys() and all(_same(actual[key], item) for key, item in expected.items())
    if isinstance(expected, list):
        return len(actual) == len(expected) and all(_same(left, right) for left, right in zip(actual, expected))
    return actual == expected


def _provenance(lock):
    return {"lockSha256": LOCK_SHA256,
            "verifiedAssetSha256": {larger.ASSET_ROLES[item["path"]]: item["sha256"] for item in lock["assets"]}}


def _validate_phase(report, lock):
    if (not isinstance(report, dict) or not {"schemaVersion", "status", "metrics"} <= report.keys()
            or report.keys() - {"schemaVersion", "status", "metrics", "failureReason"}
            or not _same(report["schemaVersion"], 1) or report["status"] not in {"passed", "failed"}
            or not isinstance(report["metrics"], dict) or base._private_identifiers(report)):
        raise RunnerError("Unsupported benchmark receipt")
    metrics, provenance = report["metrics"], _provenance(lock)
    failed = report["status"] == "failed"
    allowed = set(FIXED) | OBSERVED | set(provenance) | ({"recordedSampleCount", "failureClass"} if failed else set())
    if metrics.keys() - allowed:
        raise RunnerError("Benchmark receipt contains unsupported fields")
    if failed and report.get("failureReason") not in FAILURES or not failed and "failureReason" in report:
        raise RunnerError("Unsupported benchmark failure classification")
    if "failureClass" in metrics and (type(metrics["failureClass"]) is not str or metrics["failureClass"] not in FAILURE_CLASSES):
        raise RunnerError("Unsupported benchmark diagnostic classification")
    for key, value in {**FIXED, **provenance}.items():
        if key not in metrics:
            if not failed:
                raise RunnerError("Benchmark receipt is missing required proof")
        elif failed and key in {"warmupRequests", "cleanupReservedBytes", "lateNativeCallbacks", "nativeFailureCallbacks"}:
            if not _integer(metrics[key], maximum=2**40):
                raise RunnerError("Invalid benchmark failure observation")
        elif failed and key == "setupStage":
            if type(metrics[key]) is not str or metrics[key] not in SETUP_STAGES:
                raise RunnerError("Unsupported benchmark setup stage")
        elif failed and key == "assetPermissionReady":
            if type(metrics[key]) is not bool:
                raise RunnerError("Invalid benchmark permission observation")
        elif not _same(metrics[key], value):
            raise RunnerError("Benchmark identity, workload, scope or qualification differs")
    for key in ("measuredDurationMillis", "durationMillis", "firstVisibleP95Millis", "completionP95Millis"):
        if key in metrics and not _integer(metrics[key], maximum=600000):
            raise RunnerError("Invalid benchmark duration")
    for key, maximum in (("measuredRequestCount", 4096), ("recordedSampleCount", 421), ("nativeStreamCalls", 4098), ("assetPermissionProbeCount", 200)):
        if key in metrics and not _integer(metrics[key], maximum=maximum):
            raise RunnerError("Invalid benchmark observation count")
    if (failed and report["failureReason"] == "RECEIPT_LIMIT"
            and metrics.keys() == {"measuredRequestCount", "recordedSampleCount"}):
        # The device deliberately omits oversized raw arrays in this one bounded failure shape.
        # Counts are observations only; this receipt can never qualify a passing benchmark.
        return
    if "rssHighWaterBytes" in metrics and not _integer(metrics["rssHighWaterBytes"], 1):
        raise RunnerError("Invalid process RSS high-water observation")
    if "maximumThermalStatus" in metrics and not _integer(metrics["maximumThermalStatus"], -1, 6):
        raise RunnerError("Invalid benchmark thermal observation")
    requests = metrics.get("requests", [])
    if not isinstance(requests, list) or len(requests) > 4096:
        raise RunnerError("Invalid benchmark request inventory")
    for row in requests:
        if (not isinstance(row, list) or len(row) != 3 or not _integer(row[0], maximum=30000)
                or not _integer(row[1], row[0], 30000) or not _integer(row[2], 1, 16384)):
            raise RunnerError("Invalid benchmark request observation")
    if "measuredRequestCount" in metrics and metrics["measuredRequestCount"] != len(requests):
        raise RunnerError("Benchmark request count differs from raw observations")
    samples = metrics.get("samples", [])
    if not isinstance(samples, list) or len(samples) > 421:
        raise RunnerError("Invalid benchmark sample inventory")
    previous = -1
    for row in samples:
        if (not isinstance(row, list) or len(row) != 8 or not _integer(row[0], previous + 1, 600000)
                or not _integer(row[1], maximum=6) or not _integer(row[2], 1, 2**40)
                or not _integer(row[3], maximum=2**50)
                or row[4] is not None and not _integer(row[4], -500, 1500)
                or row[5] is not None and not _integer(row[5], 1, 5)
                or row[6] is not None and not _integer(row[6], -(2**31), 2**31 - 1)
                or row[7] is not None and not _integer(row[7])):
            raise RunnerError("Invalid benchmark device/process sample")
        previous = row[0]
    memory = metrics.get("memoryPreflight")
    if memory is not None and (
            not isinstance(memory, dict) or memory.keys() != {"availableBytes", "totalBytes", "lowMemory", "minimumAvailableBytes"}
            or not _integer(memory["availableBytes"]) or not _integer(memory["totalBytes"], 1)
            or memory["availableBytes"] > memory["totalBytes"] or type(memory["lowMemory"]) is not bool
            or not _same(memory["minimumAvailableBytes"], 3221225472)):
        raise RunnerError("Invalid benchmark memory prerequisite")
    if failed:
        return
    if metrics.keys() != set(FIXED) | OBSERVED | set(provenance):
        raise RunnerError("Benchmark receipt is incomplete")
    if (len(requests) < 20 or metrics["measuredDurationMillis"] < 300000 or metrics["durationMillis"] > 420000
            or metrics["durationMillis"] < metrics["measuredDurationMillis"]
            or sum(row[1] for row in requests) > metrics["measuredDurationMillis"]
            or metrics["nativeStreamCalls"] != len(requests) + 1
            or metrics["assetPermissionProbeCount"] < 1
            or memory is None or memory["lowMemory"] or memory["availableBytes"] < 3221225472):
        raise RunnerError("Benchmark workload, warmup, deadline or memory prerequisite was not met")
    if (not samples or samples[0][0] > 2000 or samples[-1][0] < metrics["measuredDurationMillis"] - 2000
            or any(right[0] - left[0] > 2500 for left, right in zip(samples, samples[1:]))
            or samples[-1][0] > metrics["measuredDurationMillis"]):
        raise RunnerError("Benchmark sampling does not cover the measured workload")
    first = sorted(row[0] for row in requests)[(len(requests) * 95 + 99) // 100 - 1]
    complete = sorted(row[1] for row in requests)[(len(requests) * 95 + 99) // 100 - 1]
    if (metrics["firstVisibleP95Millis"] != first or metrics["completionP95Millis"] != complete
            or first > 5000 or complete > 10000 or metrics["rssHighWaterBytes"] > 3221225472
            or metrics["maximumThermalStatus"] != max(row[1] for row in samples)
            or metrics["maximumThermalStatus"] >= 3):
        raise RunnerError("Benchmark provisional latency, RSS or thermal budget was not met")


def _receipt(raw, serial, lock):
    if not isinstance(raw, str) or len(raw.encode("utf-8")) > MAX_RECEIPT_BYTES + 131072:
        raise RunnerError("Benchmark instrumentation output exceeds its bound")
    frames = re.findall(r"(?m)^INSTRUMENTATION_STATUS:\s*qwenBenchmarkJson=(.*)\r?$", raw)
    if len(frames) != 1 or len(frames[0].encode("utf-8")) > MAX_RECEIPT_BYTES or serial in frames[0]:
        raise RunnerError("Benchmark requires one private, bounded receipt")
    try:
        phase = larger._json(frames[0])
        _validate_phase(phase, lock)
        return phase
    except (ValueError, TypeError, KeyError, UnicodeError, RecursionError) as failure:
        if isinstance(failure, RunnerError):
            raise
        raise RunnerError("Benchmark receipt is missing or invalid") from None


def _elements(raw, tag):
    result, current = [], None
    for line in raw.splitlines():
        element = re.match(r"\s*E: ([A-Za-z0-9_.-]+)(?:\s|$)", line)
        if element:
            current = {} if element.group(1) == tag else None
            if current is not None:
                result.append(current)
        elif current is not None:
            field = re.match(r"\s*A: (?:android:)?([A-Za-z0-9_]+)(?:\([^)]*\))?=(.*)", line)
            if field:
                value = field.group(2)
                quoted = re.match(r'"([^"\r\n]*)"', value)
                boolean = re.search(r"\(type 0x12\)(0x[0-9a-fA-F]+)", value)
                current[field.group(1)] = quoted.group(1) if quoted else bool(int(boolean.group(1), 16)) if boolean else value
    return result


def _verified_debug_certificate(raw):
    """Accept the two explicit apksigner certificate layouts, never guess a signer."""
    if not isinstance(raw, str) or len(raw.encode("utf-8")) > 32768:
        raise RunnerError("Unsupported benchmark APK signature report")
    counts = re.findall(r"(?m)^Number of signers:\s*([0-9]+)\s*$", raw)
    schemes = dict(re.findall(
        r"(?im)^Verified using (v1|v2|v3|v3\.1|v4) scheme(?: \([^\r\n]*\))?:\s*(true|false)\s*$", raw))
    schemes = {name.lower(): value.lower() == "true" for name, value in schemes.items()}
    if not counts or any(int(value) != 1 for value in counts) or not any(schemes.values()):
        raise RunnerError("Benchmark APK requires one signer and a verified signature scheme")
    records = {}
    for prefix, field, value in re.findall(r"(?im)^(.*?)certificate (DN|SHA-256 digest):\s*([^\r\n]*)$", raw):
        prefix, field, value = prefix.strip(), field.lower(), value.strip()
        legacy = re.fullmatch(r"Signer #([1-9][0-9]*)", prefix, re.IGNORECASE)
        modern = re.fullmatch(r"(V1|V2|V3|V3\.1|V4) Signer:", prefix, re.IGNORECASE)
        if legacy is not None:
            if legacy.group(1) != "1":
                raise RunnerError("Benchmark APK must have exactly one actual signer")
            key = "signer-1"
        elif modern is not None and schemes.get(modern.group(1).lower()) is True:
            key = modern.group(1).lower()
        else:
            raise RunnerError("Unsupported benchmark APK signer format")
        record = records.setdefault(key, {})
        if field in record:
            raise RunnerError("Duplicate benchmark APK certificate field")
        record[field] = value
    if not records:
        raise RunnerError("Benchmark APK certificate is missing")
    digests = set()
    for record in records.values():
        if (record.keys() != {"dn", "sha-256 digest"}
                or not re.search(r"(?:^|,)\s*CN=Android Debug\s*(?:,|$)", record["dn"])
                or re.fullmatch(r"[0-9a-fA-F]{64}", record["sha-256 digest"]) is None):
            raise RunnerError("Benchmark APK requires a complete debug signing certificate")
        digests.add(record["sha-256 digest"].lower())
    if len(digests) != 1:
        raise RunnerError("Benchmark signature schemes identify different signing certificates")
    return next(iter(digests))


def _inspect_apk(invoke, aapt, apksigner, apk, package, catalog_sha):
    proof = larger._inspect_apk(invoke, aapt, apk, package, catalog_sha=catalog_sha)
    badging = base._call(invoke, [str(aapt), "dump", "badging", str(apk)], "Could not inspect benchmark debuggability")
    debuggable = re.search(r"(?m)^application-debuggable\s*$", badging.stdout) is not None
    if debuggable != (package == TEST):
        raise RunnerError("Benchmark target must be nondebuggable and transport must be debuggable")
    verified = base._call(invoke, [str(apksigner), "verify", "--verbose", "--print-certs", str(apk)],
                          "Could not cryptographically verify a benchmark APK")
    certificate_sha = _verified_debug_certificate(verified.stdout)
    if package == TEST:
        manifest = base._call(invoke, [str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"],
                              "Could not inspect benchmark transport manifest")
        providers = [item for item in _elements(manifest.stdout, "provider") if item.get("name") == PROVIDER]
        permissions = [item for item in _elements(manifest.stdout, "permission") if item.get("name") == READ_PERMISSION]
        if (len(providers) != 1 or providers[0].get("authorities") != AUTHORITY
                or providers[0].get("exported") is not True or providers[0].get("grantUriPermissions") is not False
                or providers[0].get("process") != ":benchmark_assets"
                or providers[0].get("readPermission") != READ_PERMISSION or providers[0].get("writePermission") != READ_PERMISSION
                or len(permissions) != 1 or permissions[0].get("protectionLevel") not in {"signature", "0x00000002", "(type 0x11)0x2", "(type 0x10)0x2"}):
            raise RunnerError("Benchmark provider requires a dedicated process and a closed signature permission")
        if any(item.get("name") == "androidx.core.content.FileProvider" for item in _elements(manifest.stdout, "provider")):
            raise RunnerError("Benchmark transport must not retain the transient-grant provider")
        if any(item.get("name") == "dev.ondevice.ai.sample.BenchmarkAssetGrantActivity" for item in _elements(manifest.stdout, "activity")):
            raise RunnerError("Benchmark transport must not retain the transient-grant bootstrap")
    else:
        manifest = base._call(invoke, [str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"],
                              "Could not inspect benchmark target permissions")
        if not any(item.get("name") == READ_PERMISSION for item in _elements(manifest.stdout, "uses-permission")):
            raise RunnerError("Benchmark target must request the closed asset read permission")
    return {**proof, "debuggable": debuggable, "signatureVerified": True, "signerCertificateSha256": certificate_sha}


def _stage_lock(here, raw):
    target = here / "app/build/benchmarkTestAssets/larger-model.lock.json"
    temporary = None
    try:
        _no_symlinks(target)
        target.parent.mkdir(parents=True, exist_ok=True)
        if any(item.name != target.name for item in target.parent.iterdir()):
            raise RunnerError("Benchmark test asset staging must contain only lock metadata")
        with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".benchmark-lock-", delete=False) as output:
            temporary = Path(output.name)
            output.write(raw)
        if base._digest(temporary) != LOCK_SHA256:
            raise RunnerError("The staged benchmark lock changed")
        temporary.replace(target)
    except (OSError, PreparationError):
        raise RunnerError("Could not stage the benchmark lock") from None
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _transfer(invoke, adb, serial, directory, asset):
    name = asset["path"]
    if name not in larger.ASSET_ROLES:
        raise RunnerError("Unsupported benchmark transfer asset")
    staging, final = DEVICE_ROOT + "/." + name + ".staging", DEVICE_ROOT + "/" + name
    try:
        with larger._transfer_source(directory / name, asset["sizeBytes"]) as source:
            base._adb(invoke, adb, serial, ["shell", "-T", "run-as", TEST, "dd", "of=" + staging, "bs=1048576"],
                      "Could not transfer a benchmark asset to the owned test package", timeout=900, stdin=source)
        measured = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", TEST, "wc", "-c", staging],
                             "Could not measure the benchmark transfer")
        match = re.fullmatch(r"\s*([0-9]+)\s+" + re.escape(staging) + r"\s*", measured.stdout)
        if match is None or int(match.group(1)) != asset["sizeBytes"]:
            raise RunnerError("Transferred benchmark asset size differs")
        measured = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", TEST, "sha256sum", staging],
                             "Could not verify the benchmark transfer", timeout=180)
        match = re.fullmatch(r"([0-9a-f]{64})\s+" + re.escape(staging) + r"\s*", measured.stdout)
        if match is None or match.group(1) != asset["sha256"]:
            raise RunnerError("Transferred benchmark asset checksum differs")
        base._adb(invoke, adb, serial, ["shell", "run-as", TEST, "mv", staging, final], "Could not publish the benchmark asset")
        return {"sha256": asset["sha256"], "sizeBytes": asset["sizeBytes"], "transport": "test-apk-adb-shell-no-pty"}
    finally:
        base._adb(invoke, adb, serial, ["shell", "run-as", TEST, "rm", "-f", staging], "Could not clean benchmark transfer staging")


def _launch(invoke, adb, serial, component):
    result = base._adb(invoke, adb, serial, ["shell", "am", "start", "-W", "-n", component],
                       "Could not launch an owned benchmark window", timeout=60)
    if re.search(r"(?m)^Status:\s*ok\s*$", result.stdout) is None:
        raise RunnerError("Could not confirm an owned benchmark window")


def run(serial, model_dir, output=None, skip_build=False, here=HERE, adb=None, aapt=None, apksigner=None,
        invoke=subprocess.run, build_runner=None):
    if not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:\[\]-]{0,255}", serial):
        raise RunnerError("An explicit valid device selector is required")
    here = Path(here).resolve()
    root = here.parents[1]
    destination = Path(output or here / "build/benchmark-results" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")).resolve()
    try:
        destination.mkdir(parents=True, exist_ok=False)
    except OSError:
        raise RunnerError("A new benchmark result directory is required") from None
    report = {"schemaVersion": 1, "status": "failed", "suite": "qwen-benchmark", "abi": "arm64-v8a",
              "recordedAt": datetime.now(timezone.utc).isoformat(), "phases": {}}
    attempted, owned, removed, cleanup_errors = [], [], [], []
    failure, raw, lock, proofs = None, None, None, {}
    try:
        lock, raw_lock = larger._load_lock(here)
        directory = larger._verify_models(model_dir, lock)
        report["modelId"], report["lockSha256"] = MODEL_ID, LOCK_SHA256
        adb = adb or base._find_adb()
        state = base._adb(invoke, adb, serial, ["get-state"], "The selected benchmark device is unavailable")
        if state.stdout.strip() != "device":
            raise RunnerError("The selected benchmark device is unavailable or unauthorized")
        abis = base._adb(invoke, adb, serial, ["shell", "getprop", "ro.product.cpu.abilist"], "Could not inspect benchmark device ABI")
        if "arm64-v8a" not in abis.stdout.strip().split(","):
            raise RunnerError("The benchmark requires an ARM64 device")
        base._require_test_device_ready(invoke, adb, serial)
        for package in (HOST, TEST):
            if base._present(invoke, adb, serial, package):
                raise RunnerError("An isolated test package already exists; no packages were changed")
        _stage_lock(here, raw_lock)
        if not skip_build:
            command = [str(root / "gradlew"), "-p", str(root), ":sample-android:assembleAutomationBenchmark",
                       ":sample-android:assembleAutomationBenchmarkAndroidTest", "-PsampleBenchmarkTests=true",
                       "-PsampleModelTests=false", "-PsampleLargerModelTests=false", "-PsampleAbi=arm64-v8a",
                       "--console=plain", "--no-daemon", "--no-parallel", "--max-workers=2"]
            if (build_runner or base._build)(command, timeout_seconds=1200):
                raise RunnerError("Benchmark APK build failed or exceeded its deadline")
        apks = {HOST: base._apk_output(here / "app/build/outputs/apk/automation/benchmark", HOST, "automationBenchmark"),
                TEST: base._apk_output(here / "app/build/outputs/apk/androidTest/automation/benchmark", TEST, "automationBenchmarkAndroidTest")}
        aapt = aapt or base._find_aapt(adb)
        apksigner = apksigner or (Path(aapt).parent / "apksigner" if (Path(aapt).parent / "apksigner").is_file() else shutil.which("apksigner"))
        if not apksigner:
            raise RunnerError("Android SDK apksigner was not found; supply --apksigner")
        catalog_sha = base._digest(here / "app/src/main/assets/model-catalog.json")
        proofs = {package: _inspect_apk(invoke, aapt, apksigner, apk, package, catalog_sha) for package, apk in apks.items()}
        if proofs[HOST]["signerCertificateSha256"] != proofs[TEST]["signerCertificateSha256"]:
            raise RunnerError("Benchmark target and transport signatures differ")
        report["apks"] = proofs
        for package in (HOST, TEST):
            if base._present(invoke, adb, serial, package):
                raise RunnerError("A competing test package appeared before benchmark installation")
        for package in (TEST, HOST):
            apk = apks[package]
            if base._present(invoke, adb, serial, package):
                raise RunnerError("A competing test package appeared during benchmark installation")
            attempted.append(package)
            result = base._adb(invoke, adb, serial, ["install", "-t", str(apk)], "Could not install a benchmark APK", timeout=180, check=False)
            if "INSTALL_FAILED_ALREADY_EXISTS" in result.stdout + result.stderr:
                attempted.remove(package)
                raise RunnerError("A competing benchmark installation was left untouched")
            if result.returncode or re.search(r"(?m)^Success\s*$", result.stdout) is None:
                raise RunnerError("Could not confirm benchmark installation")
            owned.append(package)
        base._require_test_device_ready(invoke, adb, serial)
        _launch(invoke, adb, serial, HOST + "/dev.ondevice.ai.sample.MainActivity")
        base._adb(invoke, adb, serial, ["shell", "run-as", TEST, "mkdir", "-p", DEVICE_ROOT], "Could not prepare benchmark transport storage")
        report["transfers"] = {larger.ASSET_ROLES[item["path"]]: _transfer(invoke, adb, serial, directory, item) for item in lock["assets"]}
        base._require_test_device_ready(invoke, adb, serial)
        base._require_test_device_ready(invoke, adb, serial)
        result = base._adb(invoke, adb, serial, ["shell", "am", "instrument", "-w", "-r", "-e", "disableAnalytics", "true",
                           "-e", "class", TEST_CLASS, TEST + "/" + RUNNER], "Benchmark instrumentation failed or exceeded its deadline",
                           timeout=480, check=False)
        raw = result.stdout + result.stderr
        phase = _receipt(raw, serial, lock)
        report["phases"]["qwen-benchmark"] = phase
        if result.returncode or not base._instrumentation_passed(raw, 1) or phase["status"] != "passed":
            raise RunnerError("Benchmark requires one passing test and a passing validated receipt")
        report["passingTests"] = 1
    except BaseException as caught:
        failure = caught
    finally:
        if raw is not None and not report["phases"]:
            try:
                report["phases"]["qwen-benchmark"] = _receipt(raw, serial, lock)
            except BaseException:
                pass
        for package in attempted:
            if package not in owned:
                try:
                    if base._present(invoke, adb, serial, package):
                        # Matching bytes cannot prove which install transaction created this
                        # package. Only this runner's confirmed install Success establishes ownership.
                        cleanup_errors.append("unconfirmed-ownership:" + package)
                except BaseException:
                    cleanup_errors.append("install-state:" + package)
        if HOST in owned:
            try:
                base._adb(invoke, adb, serial, ["shell", "am", "force-stop", HOST], "Could not stop the owned benchmark target")
            except BaseException as caught:
                cleanup_errors.append("force-stop")
                failure = failure or caught
        for package in (TEST, HOST):
            if package not in owned:
                continue
            try:
                result = base._adb(invoke, adb, serial, ["uninstall", package], "Could not remove an owned benchmark package")
                if re.search(r"(?m)^Success\s*$", result.stdout) is None or base._present(invoke, adb, serial, package):
                    raise RunnerError("Could not confirm benchmark package removal")
                removed.append(package)
            except BaseException as caught:
                cleanup_errors.append(package)
                failure = failure or caught
        if cleanup_errors:
            failure = failure or RunnerError("Benchmark cleanup could not be confirmed")
        report["cleanup"] = {"removedPackages": removed, "errors": cleanup_errors}
        report["status"] = "passed" if failure is None else "failed"
        if failure is not None:
            report["failure"] = str(failure) if isinstance(failure, RunnerError) else "Benchmark execution was interrupted or could not complete"
        try:
            if report["phases"]:
                (destination / "benchmark.json").write_text(json.dumps(report["phases"]["qwen-benchmark"], indent=2, allow_nan=False) + "\n")
            (destination / "report.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n")
        except OSError:
            failure = failure or RunnerError("Could not save benchmark evidence")
    if failure is not None:
        if isinstance(failure, (KeyboardInterrupt, base._Interrupted)):
            raise failure
        error = failure if isinstance(failure, RunnerError) else RunnerError("Could not complete the benchmark")
        error.report_path = destination / "report.json"
        raise error from None
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--model-dir", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path, help="A new benchmark result directory")
    parser.add_argument("--skip-build", action="store_true")
    parser.add_argument("--adb", type=Path)
    parser.add_argument("--aapt", type=Path)
    parser.add_argument("--apksigner", type=Path)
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
        run(args.serial, args.model_dir, args.output, args.skip_build, adb=args.adb, aapt=args.aapt, apksigner=args.apksigner)
        print("Saved experimental benchmark evidence; production performance qualification remains open")
        return 0
    except RunnerError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (KeyboardInterrupt, base._Interrupted):
        print("Benchmark interrupted; owned package cleanup was attempted", file=sys.stderr)
        return 130
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


if __name__ == "__main__":
    sys.exit(main())
