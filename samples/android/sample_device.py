#!/usr/bin/env python3
"""Install the example or run isolated Android acceptance; never downloads models.

An explicit --serial is mandatory for every adb command. `install` preserves demo
app data and leaves the example installed. `test` refuses existing test hosts,
never operates on the demo package, and removes only its own test packages.
Tests require an already unlocked device with the screen on; no lock-screen
credentials or device settings are changed by this runner.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import struct
import subprocess
import sys
import tempfile
import zipfile

from prepare_demo_pack import PreparationError, _no_symlinks, _unique_object, _verified, load_catalog


HERE = Path(__file__).resolve().parent
DEMO = "dev.ondevice.ai.sample"
HOST = DEMO + ".testhost"
TEST = HOST + ".test"
RUNNER = DEMO + ".SampleTestRunner"
BASIC_UI_CLASS = DEMO + ".BasicChatUiTest"
UI_CLASS = DEMO + ".SampleUiTest"
MODEL_CLASS = DEMO + ".SampleModelAcceptanceTest"
PHASES = ("local-text", "structured", "knowledge", "system")
INTEGRITY_CLASS = DEMO + ".SampleModelIntegrityAcceptanceTest"
CONCURRENCY_CLASS = DEMO + ".SampleConcurrencyAcceptanceTest"
RECOVERY_CLASS = DEMO + ".SampleProcessRecoveryAcceptanceTest"
SUITE_RUNS = {
    "integrity": (("integrity", INTEGRITY_CLASS, 1),),
    "concurrency": (("concurrency", CONCURRENCY_CLASS, 1),),
    "recovery": (("recovery-seed", RECOVERY_CLASS + "#seedRealConversationAndIndexBeforeProcessStop", 1),
                 ("recovery-resume", RECOVERY_CLASS + "#resumeRealConversationAndIndexInNewProcess", 1)),
}
SUITE_RUNS["reliability"] = SUITE_RUNS["integrity"] + SUITE_RUNS["concurrency"] + SUITE_RUNS["recovery"]
INTEGRITY_CASES = {"corrupt_directory", "truncated_archive", "extra_entry", "traversal_entry",
                   "asset_digest_mismatch", "cancelled_archive_copy", "archive_write_failure", "asset_write_failure"}
INBOX = "files/demo-models/inbox/demo-models.zip"
STAGING = "files/demo-models/inbox/.sample-device-staging.zip"
FORBIDDEN_FIELDS = {"serial", "serialnumber", "androidid", "devicename", "installedapps", "advertisingid"}


class RunnerError(ValueError):
    """A safe failure without arbitrary subprocess diagnostics or device IDs."""

    report_path = None


class _Interrupted(BaseException):
    def __init__(self, number):
        self.number = number


def _install_failure_message(failure, fallback, cleanup_errors):
    message = str(failure) if isinstance(failure, RunnerError) else fallback
    uncertain = sorted({error.split(":", 1)[1] for error in cleanup_errors
                        if error.startswith(("unconfirmed-ownership:", "install-state:"))})
    if uncertain:
        message += ". Installation ownership was not confirmed; any installation for " + ", ".join(uncertain) + " was left untouched"
    return message


def _call(invoke, command, operation, timeout=30, check=True, stdin=None):
    options = dict(capture_output=True, text=True, timeout=timeout, check=False)
    if stdin is not None:
        options["stdin"] = stdin
    try:
        result = invoke(command, **options)
    except (OSError, UnicodeError, subprocess.SubprocessError):
        raise RunnerError(operation) from None
    if check and result.returncode:
        raise RunnerError(operation)
    return result


def _adb(invoke, adb, serial, arguments, operation, timeout=30, check=True, stdin=None):
    return _call(invoke, [str(adb), "-s", serial, *arguments], operation, timeout, check, stdin)


def _require_test_device_ready(invoke, adb, serial):
    """Read lock/power state without waking, unlocking, or changing device settings."""
    policy = _adb(invoke, adb, serial, ["shell", "dumpsys", "window", "policy"],
                  "Could not check whether the device is unlocked")
    if re.search(r"(?im)^\s*(?:mShowingLockscreen|mKeyguardShowing|isStatusBarKeyguard|showing)=true\b", policy.stdout):
        raise RunnerError("Unlock the selected device and keep its screen on before running sample tests")
    power = _adb(invoke, adb, serial, ["shell", "dumpsys", "power"],
                 "Could not check whether the device is awake")
    wakefulness = re.search(r"(?im)^\s*mWakefulness=(\w+)\b", power.stdout)
    interactive = re.search(r"(?im)^\s*mInteractive=(true|false)\b", power.stdout)
    # Awake is the known interactive state. Dozing/Dreaming/Asleep and unknown
    # output must not reach UI instrumentation, even if the keyguard is hidden.
    if (wakefulness is None or wakefulness.group(1).lower() != "awake"
            or interactive is not None and interactive.group(1).lower() != "true"):
        raise RunnerError("The selected device is not confirmed awake and interactive; unlock it and keep its screen on before running sample tests")


def _find_adb():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    candidate = Path(sdk) / "platform-tools/adb" if sdk else None
    if candidate is not None and candidate.is_file():
        return candidate
    found = shutil.which("adb")
    if not found:
        raise RunnerError("Android SDK adb was not found; supply --adb")
    return Path(found)


def _find_aapt(adb):
    candidates = [item for item in (Path(adb).parent.parent / "build-tools").glob("*/aapt") if item.is_file()]
    if candidates:
        return max(candidates, key=lambda path: tuple(int(item) for item in re.findall(r"\d+", path.parent.name)))
    found = shutil.which("aapt")
    if not found:
        raise RunnerError("Android SDK aapt was not found; supply --aapt")
    return Path(found)


def _digest(path):
    with Path(path).open("rb") as source:
        return _stream_digest(source)


def _stream_digest(source):
    digest = hashlib.sha256()
    for chunk in iter(lambda: source.read(1024 * 1024), b""):
        digest.update(chunk)
    return digest.hexdigest()


def _verify_pack_directory(source, size, count):
    """Bound metadata before ZipFile allocates its central-directory member index."""
    if size < 22:
        raise RunnerError("Incomplete model pack directory")
    source.seek(size - 22)
    footer = source.read(22)
    if len(footer) != 22:
        raise RunnerError("Incomplete model pack directory")
    signature, disk, directory_disk, disk_count, total_count, directory_size, offset, comment_size = struct.unpack("<4s4H2LH", footer)
    if (signature != b"PK\x05\x06" or disk != 0 or directory_disk != 0
            or disk_count != count or total_count != count or comment_size != 0
            or not 0 < directory_size <= 65536 or offset + directory_size != size - 22):
        raise RunnerError("Unsupported model pack directory")
    source.seek(0)


def _verify_pack(path, catalog):
    """Verify every ZIP member against the application's closed, pinned catalog."""
    path = Path(os.path.abspath(path))
    try:
        _no_symlinks(path)
        if not path.is_file() or path.stat().st_size > sum(item["sizeBytes"] for item in catalog["assets"]) + 65536:
            raise RunnerError("Model pack must be a bounded regular ZIP file")
        expected = {item["entry"]: item for item in catalog["assets"]}
        with path.open("rb") as pack_source:
            size = os.fstat(pack_source.fileno()).st_size
            if size > sum(item["sizeBytes"] for item in catalog["assets"]) + 65536:
                raise RunnerError("Model pack must be a bounded regular ZIP file")
            _verify_pack_directory(pack_source, size, len(expected))
            with zipfile.ZipFile(pack_source) as archive:
                members = archive.infolist()
                if len(members) != len(expected) or {item.filename for item in members} != set(expected):
                    raise RunnerError("Model pack inventory differs from the application catalog")
                for item in members:
                    asset = expected[item.filename]
                    mode = stat.S_IFMT(item.external_attr >> 16)
                    if (item.is_dir() or mode not in (0, stat.S_IFREG) or item.flag_bits & 1
                            or item.compress_type != zipfile.ZIP_STORED or item.file_size != asset["sizeBytes"]):
                        raise RunnerError("Unsupported model pack member")
                    with archive.open(item) as source:
                        _verified(source, asset)
            pack_source.seek(0)
            sha256 = _stream_digest(pack_source)
        return {"sha256": sha256, "sizeBytes": size, "catalogSha256": None,
                "modelAssetsSha256": {item["entry"]: item["sha256"] for item in catalog["assets"]}}
    except (OSError, PreparationError, zipfile.BadZipFile, RuntimeError, NotImplementedError):
        raise RunnerError("Model pack could not be verified against the application catalog") from None


def _stage_pack(path, here, expected):
    target = here / "app/build/deviceTestAssets/demo-models-v1.zip"
    temporary = None
    try:
        _no_symlinks(target)
        target.parent.mkdir(parents=True, exist_ok=True)
        _no_symlinks(target)
        with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".verified-pack-", delete=False) as output:
            temporary = Path(output.name)
            with Path(path).open("rb") as source:
                shutil.copyfileobj(source, output, 1024 * 1024)
        if _digest(temporary) != expected["sha256"]:
            raise RunnerError("Model pack changed after verification")
        temporary.replace(target)
    except (OSError, PreparationError):
        raise RunnerError("Could not stage the verified model pack") from None
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _build(command, timeout_seconds):
    path = HERE.parents[1] / "apple/scripts/run_with_timeout.py"
    specification = importlib.util.spec_from_file_location("sample_build_timeout", path)
    module = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(module)
    return module.run(command, timeout_seconds=timeout_seconds)


def _instrumentation_passed(output, count):
    if re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|shortMsg=", output, re.IGNORECASE):
        return False
    statuses = [int(item) for item in re.findall(r"(?m)^INSTRUMENTATION_STATUS_CODE:\s*(-?\d+)\s*$", output)]
    totals = re.findall(r"(?m)^INSTRUMENTATION_STATUS: numtests=(\d+)\s*$", output)
    noun = "test" if count == 1 else "tests"
    return (statuses.count(0) == count and all(item >= 0 for item in statuses)
            and all(int(item) == count for item in totals)
            and re.search(rf"(?m)^OK \({count} {noun}\)\s*$", output) is not None
            and re.findall(r"(?m)^INSTRUMENTATION_CODE:\s*(-?\d+)\s*$", output) == ["-1"])


def _manifest_runner(output):
    """Read only attributes inside the manifest's instrumentation element."""
    blocks = []
    current = None
    indentation = None
    for line in output.splitlines():
        stripped = line.lstrip()
        level = len(line) - len(stripped)
        if stripped.startswith("E:"):
            if current is not None and level <= indentation:
                current = None
            if re.match(r"E: instrumentation(?:\s|$)", stripped):
                current = {}
                blocks.append(current)
                indentation = level
        elif current is not None:
            match = re.match(r'A: android:(name|targetPackage)(?:\([^)]*\))?="([^"]+)"', stripped)
            if match:
                current[match.group(1)] = match.group(2)
    return blocks


def _apk_output(directory, package, variant):
    """Resolve one APK from AGP metadata, ignoring stale APKs beside it."""
    metadata_path = directory / "output-metadata.json"
    try:
        _no_symlinks(metadata_path)
        with metadata_path.open("rb") as source:
            raw = source.read(65537)
        if len(raw) > 65536:
            raise RunnerError("Sample APK metadata exceeds its supported size")
        metadata = json.loads(raw, object_pairs_hook=_unique_object,
                              parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))
        if (not isinstance(metadata, dict) or type(metadata.get("version")) is not int or metadata["version"] != 3
                or metadata.get("applicationId") != package or metadata.get("variantName") != variant
                or metadata.get("artifactType") != {"type": "APK", "kind": "Directory"}
                or metadata.get("elementType") != "File"):
            raise RunnerError("Sample APK metadata identity, variant, or format differs")
        elements = metadata.get("elements")
        if not isinstance(elements, list) or len(elements) != 1 or not isinstance(elements[0], dict):
            raise RunnerError("Sample APK metadata must identify exactly one output")
        element = elements[0]
        name = element.get("outputFile")
        if (element.get("type") != "SINGLE" or element.get("filters") != [] or not isinstance(name, str)
                or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,199}\.apk", name)):
            raise RunnerError("Sample APK metadata must identify one plain APK basename")
        apk = directory / name
        _no_symlinks(apk)
        if not apk.is_file():
            raise RunnerError("The APK identified by sample metadata is missing")
        return apk
    except (OSError, ValueError, UnicodeError, RecursionError) as failure:
        if isinstance(failure, RunnerError):
            raise
        raise RunnerError("Could not read supported sample APK metadata") from None


def _inspect_apk(invoke, aapt, apk, package, abi, models_sha=None, catalog_sha=None):
    if not apk.is_file():
        raise RunnerError("A sample APK is missing")
    badging = _call(invoke, [str(aapt), "dump", "badging", str(apk)], "Could not inspect sample APK identity")
    identities = re.findall(r"(?m)^package: name='([^']+)'", badging.stdout)
    if identities != [package]:
        raise RunnerError("Sample APK package identity differs")
    permissions = _call(invoke, [str(aapt), "dump", "permissions", str(apk)], "Could not inspect sample APK permissions")
    internet = re.search(r"\bandroid\.permission\.INTERNET\b", permissions.stdout) is not None
    if package == DEMO and not internet:
        raise RunnerError("The Gemini demo APK must request INTERNET")
    if package != DEMO and internet:
        raise RunnerError("Isolated test APKs must not request INTERNET")
    if package != TEST:
        native = re.search(r"(?m)^native-code:\s*(.+)$", badging.stdout)
        if native is None or set(re.findall(r"'([^']+)'", native.group(1))) != {abi}:
            raise RunnerError("Sample APK native ABI differs; rebuild with the selected --abi")
        if catalog_sha is not None:
            try:
                with zipfile.ZipFile(apk) as archive, archive.open("assets/model-catalog.json") as source:
                    if _stream_digest(source) != catalog_sha:
                        raise RunnerError("Sample APK model catalog differs; rebuild without --skip-build")
            except (OSError, KeyError, zipfile.BadZipFile):
                raise RunnerError("Sample APK is missing the pinned model catalog") from None
    else:
        manifest = _call(invoke, [str(aapt), "dump", "xmltree", str(apk), "AndroidManifest.xml"],
                         "Could not inspect sample instrumentation manifest")
        if _manifest_runner(manifest.stdout) != [{"name": RUNNER, "targetPackage": HOST}]:
            raise RunnerError("Sample instrumentation must target only the isolated test host")
        if models_sha is not None:
            try:
                with zipfile.ZipFile(apk) as archive, archive.open("assets/demo-models-v1.zip") as source:
                    if _stream_digest(source) != models_sha:
                        raise RunnerError("Test APK contains a different model pack; rebuild without --skip-build")
            except (OSError, KeyError, zipfile.BadZipFile):
                raise RunnerError("Test APK does not contain the verified model pack; rebuild without --skip-build") from None
    return {"sha256": _digest(apk)}


def _private_identifiers(value):
    if isinstance(value, dict):
        return any(re.sub(r"[_-]", "", key).lower() in FORBIDDEN_FIELDS or _private_identifiers(item)
                   for key, item in value.items())
    if isinstance(value, list):
        return any(_private_identifiers(item) for item in value)
    return False


def _validate_phase(phase, report, expected):
    if phase not in {*PHASES, *(run[0] for run in SUITE_RUNS["reliability"])}:
        raise RunnerError("Unsupported sample phase")
    if (not isinstance(report, dict) or not {"schemaVersion", "status", "metrics"} <= set(report)
            or set(report) - {"schemaVersion", "status", "metrics", "failureClass"}
            or type(report["schemaVersion"]) is not int or report["schemaVersion"] != 1
            or not isinstance(report["metrics"], dict) or _private_identifiers(report)):
        raise RunnerError("Unsupported sample phase report")
    metrics = report["metrics"]
    allowed = {"passed", "failed", "observed_unavailable"} if phase == "system" else {"passed", "failed"}
    if report["status"] not in allowed:
        raise RunnerError("Unsupported sample phase status")
    if report["status"] == "failed":
        return
    if (metrics.get("catalogSha256") != expected["catalogSha256"]
            or metrics.get("modelAssetsSha256") != expected["modelAssetsSha256"]
            or type(metrics.get("cleanupReservedBytes")) is not int or metrics["cleanupReservedBytes"] != 0
            or "cleanupFailureClass" in metrics or "failureClass" in report):
        raise RunnerError("Sample phase provenance or cleanup differs")
    required = {
        "local-text": {"completeTurnPersisted": True, "secondStreamStarted": True,
                       "secondLoadReservationUnchanged": True, "reservedBytesAfterUnload": 0},
        "structured": {"typedObjectValidated": True, "requestedMode": "native_required"},
        "knowledge": {"firstMatchIsBicycle": True, "indexSurvivedActivityRecreation": True,
                      "reindexedAfterRecreation": False, "structuralCompletion": True},
        "integrity": {"caseCount": 8, "preservedAssetCount": 5, "allInstalledHashesUnchanged": True,
                      "allStagingRemoved": True, "realGenerationCount": 8, "cancellationObserved": True,
                      "injectedWriteFailureCount": 2, "actualDiskFullTested": False,
                      "successfulImportRetryCount": 2, "remainingStagingEntries": 0, "workspaceRemoved": True},
        "concurrency": {"bothModelsReady": True, "idempotentLoadReservationUnchanged": True,
                        "overloadRejectedWithoutNativeLoad": True, "rejectedProviderNativeLoadCalls": 0,
                        "reservationsUnchangedAfterRejectedLoad": True, "rejectedProviderUnloadPreservedOtherReservations": True,
                        "queuedOwnerCancelledBeforeNativeEntry": True, "queuedCancelledNativeCalls": 0,
                        "unrelatedQueuedEmbeddingCompleted": True, "unrelatedQueuedTextCompleted": True,
                        "activeTextCancelledAfterVisibleOutput": True, "nativeCancellationAcknowledged": True,
                        "activeTextTerminalCallbacks": 1, "unrelatedEmbeddingCompletedAfterActiveTextCancellation": True,
                        "subsequentTextRequestCompleted": True, "nativeMaximumConcurrentOperations": 1,
                        "safeSerializationObserved": True, "actualParallelNativeExecutionObserved": False,
                        "lateNativeCallbacks": 0},
        "recovery-seed": {"completeHistoryPersisted": True, "notesPersisted": True,
                          "indexPersisted": True, "partialTurnDiscarded": True,
                          "persistenceScope": "host_process_restart", "deviceRebootAssessed": False},
        "recovery-resume": {"newProcessObserved": True, "historyUnchanged": True, "notesUnchanged": True,
                            "indexUnchangedBeforeSearch": True, "noReindexPerformed": True,
                            "searchCompleted": True, "subsequentRealGenerationCompleted": True,
                            "modelsInitiallyUnloaded": True, "persistenceScope": "host_process_restart", "deviceRebootAssessed": False},
    }
    for key, value in required.get(phase, {}).items():
        if type(metrics.get(key)) is not type(value) or metrics[key] != value:
            raise RunnerError("Sample phase lacks required completion evidence")
    if phase in {run[0] for run in SUITE_RUNS["reliability"]}:
        common = {"catalogSha256", "modelAssetsSha256", "cleanupReservedBytes"}
        optional = {
            "integrity": {"cases", "minimumPrivateModelFileCountAfterRetry"},
            "concurrency": {"combinedReservedBytes", "residentBudgetBytes", "packImportRequired", "requestedOutputTokens",
                            "textRuntimeVersion", "embeddingRuntimeVersion", "generationNativeCalls", "embeddingNativeCalls",
                            "independentRequestOwnersAssessed", "uiLifecycleAssessed", "durationMillis", "concurrentQueuedOwnersObserved",
                            "queuedSurvivingTextCharacters", "nativeCancelToAcknowledgementMillis", "subsequentTextCharacters", "overloadFailureReason"},
        }
        proof = {"historySha256", "notesSha256", "notesFileSha256", "persistedMessageCount", "persistedNoteCount",
                 "sessionGenerationSha256", "sessionRevision", "sessionTurnCount", "sessionCanonicalSha256",
                 "indexGenerationSha256", "indexRevision", "indexDocumentCount", "indexChunkCount", "indexCanonicalSha256"}
        process = {"recoveryAttemptSha256", "seedProcessId", "seedProcessNonceSha256", "currentProcessId", "currentProcessNonceSha256"}
        allowed_metrics = common | set(required[phase]) | optional.get(phase, set())
        if phase.startswith("recovery-"):
            allowed_metrics |= proof | process | {"loadTextMillis", "loadSearchMillis", "generationMillis", "indexMillis",
                                                 "searchMillis", "partialPreviewCharacters", "resumedMessageCount"}
        if set(metrics) - allowed_metrics:
            raise RunnerError("Reliability report contains unsupported metric fields")
        for key, value in metrics.items():
            if key != "modelAssetsSha256" and key.endswith("Sha256") and (not isinstance(value, str) or not re.fullmatch(r"[0-9a-f]{64}", value)):
                raise RunnerError("Reliability report contains an invalid digest")
            if key not in {"cases", "modelAssetsSha256"} and not isinstance(value, (str, bool, int, float)):
                raise RunnerError("Reliability metrics must be bounded scalar observations")
        fixed_strings = {"textRuntimeVersion": "0.20.0", "embeddingRuntimeVersion": "1.24.3", "overloadFailureReason": "UNAVAILABLE"}
        if any(key in metrics and metrics[key] != value for key, value in fixed_strings.items()):
            raise RunnerError("Reliability runtime identity or overload classification differs")
    if phase == "integrity":
        remaining = metrics.get("minimumPrivateModelFileCountAfterRetry")
        if type(remaining) is not int or remaining < 5:
            raise RunnerError("Integrity retry lacks a measured verified model inventory")
        cases = metrics.get("cases")
        if (not isinstance(cases, list) or len(cases) != 8
                or any(not isinstance(case, dict) or not isinstance(case.get("caseId"), str) for case in cases)
                or {case.get("caseId") for case in cases} != INTEGRITY_CASES):
            raise RunnerError("Integrity cases are incomplete or duplicated")
        for case in cases:
            if (set(case) != {"caseId", "rejected", "installedHashesUnchanged", "stagingRemoved",
                              "realGenerationPassed", "cleanupReservedBytes"}
                    or any(case[key] is not True for key in ("rejected", "installedHashesUnchanged", "stagingRemoved", "realGenerationPassed"))
                    or type(case["cleanupReservedBytes"]) is not int or case["cleanupReservedBytes"] != 0):
                raise RunnerError("Integrity case lacks preservation, generation, or cleanup evidence")
    if phase == "concurrency":
        reserved, budget = metrics.get("combinedReservedBytes"), metrics.get("residentBudgetBytes")
        if type(reserved) is not int or type(budget) is not int or not 0 < reserved <= budget:
            raise RunnerError("Concurrent model reservations exceed the declared budget")
    if phase.startswith("recovery-"):
        for key in ("recoveryAttemptSha256", "seedProcessNonceSha256", "currentProcessNonceSha256"):
            if not isinstance(metrics.get(key), str) or not re.fullmatch(r"[0-9a-f]{64}", metrics[key]):
                raise RunnerError("Recovery report lacks a bounded process identity")
        for key in ("seedProcessId", "currentProcessId"):
            if type(metrics.get(key)) is not int or metrics[key] <= 0:
                raise RunnerError("Recovery report lacks an observed process identity")
        same_pid = metrics["seedProcessId"] == metrics["currentProcessId"]
        same_nonce = metrics["seedProcessNonceSha256"] == metrics["currentProcessNonceSha256"]
        if (phase == "recovery-seed" and not (same_pid and same_nonce)
                or phase == "recovery-resume" and (same_pid or same_nonce)):
            raise RunnerError("Recovery did not observe the required independent process")
        for key in proof:
            if key not in metrics:
                raise RunnerError("Recovery report lacks persisted-state proof")
        for key in ("persistedMessageCount", "persistedNoteCount", "sessionRevision", "sessionTurnCount",
                    "indexRevision", "indexDocumentCount", "indexChunkCount"):
            if type(metrics[key]) is not int or metrics[key] <= 0:
                raise RunnerError("Recovery persisted-state counts are invalid")
        if (metrics["persistedMessageCount"] != 2 or metrics["sessionTurnCount"] != 1
                or not 5 <= metrics["persistedNoteCount"] <= 32
                or metrics["indexDocumentCount"] != metrics["persistedNoteCount"]
                or not metrics["indexDocumentCount"] <= metrics["indexChunkCount"] <= 256):
            raise RunnerError("Recovery report has inconsistent persisted-state counts")
        visible = metrics.get("partialPreviewCharacters") if phase == "recovery-seed" else metrics.get("resumedMessageCount")
        if type(visible) is not int or visible <= 0 or phase == "recovery-resume" and visible != 4:
            raise RunnerError("Recovery lacks actual preview cancellation or completed continuation")
    if phase == "system":
        attempted = metrics.get("generationAttempted")
        if type(attempted) is not bool or metrics.get("downloadRequested") is not False:
            raise RunnerError("Invalid system-model observation")
        if report["status"] == "observed_unavailable":
            if attempted or metrics.get("generationPassed") is not False:
                raise RunnerError("Unavailable system models cannot claim generation")
        elif not attempted or metrics.get("completeTurnPersisted") is not True or metrics.get("readiness") != "ready":
            raise RunnerError("A ready system model must complete actual generation")


def _validate_recovery_pair(reports):
    seed = reports["recovery-seed"]["metrics"]
    resumed = reports["recovery-resume"]["metrics"]
    matched = ("recoveryAttemptSha256", "seedProcessId", "seedProcessNonceSha256", "historySha256", "notesSha256",
               "notesFileSha256", "persistedMessageCount", "persistedNoteCount", "sessionGenerationSha256",
               "sessionRevision", "sessionTurnCount", "sessionCanonicalSha256", "indexGenerationSha256",
               "indexRevision", "indexDocumentCount", "indexChunkCount", "indexCanonicalSha256")
    if any(seed[key] != resumed[key] for key in matched):
        raise RunnerError("Recovery reports do not belong to the same seeded execution")


def _collect(invoke, adb, serial, expected, destination, phases=PHASES):
    reports, errors = {}, []
    for phase in phases:
        try:
            result = _adb(invoke, adb, serial, ["exec-out", "run-as", HOST, "cat", f"files/sample-validation/{phase}.json"],
                          "Could not collect a sample phase report")
            if len(result.stdout.encode("utf-8")) > 65536 or serial in result.stdout:
                raise RunnerError("Unsupported sample phase report")
            report = json.loads(result.stdout, object_pairs_hook=_unique_object,
                                parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))
            _validate_phase(phase, report, expected)
            reports[phase] = report
            (destination / f"{phase}.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
            if report["status"] == "failed":
                errors.append(phase)
        except (RunnerError, ValueError, UnicodeError, RecursionError):
            errors.append(phase)
    return reports, errors


def _present(invoke, adb, serial, package):
    result = _adb(invoke, adb, serial, ["shell", "pm", "path", package], "Could not inspect sample package availability", check=False)
    if result.returncode == 0 and re.fullmatch(r"(?:package:[^\r\n]+\r?\n?)+", result.stdout):
        return True
    if result.returncode in (0, 1) and not result.stdout.strip() and not result.stderr.strip():
        return False
    raise RunnerError("Could not inspect sample package availability")


def _seed_pack(invoke, adb, serial, path, expected):
    _adb(invoke, adb, serial, ["shell", "run-as", DEMO, "mkdir", "-p", "files/demo-models/inbox"], "Could not create the demo model inbox")
    # Shell protocol closes stdin and awaits the remote exit status. exec-in
    # returns after copying host input, while the remote writer can still be
    # draining. Disable PTY allocation so binary bytes are preserved. dd reads
    # the file descriptor directly without copying model bytes into host memory.
    try:
        with Path(path).open("rb") as source:
            _adb(invoke, adb, serial, ["shell", "-T", "run-as", DEMO, "dd", "of=" + STAGING, "bs=1048576"],
                 "Could not stream the verified model pack into the demo inbox", timeout=180, stdin=source)
        result = _adb(invoke, adb, serial, ["shell", "-T", "run-as", DEMO, "wc", "-c", STAGING], "Could not measure the transferred model pack")
        measured = re.fullmatch(r"\s*([0-9]+)\s+" + re.escape(STAGING) + r"\s*", result.stdout)
        if measured is None or int(measured.group(1)) != expected["sizeBytes"]:
            raise RunnerError("Transferred model pack size differs")
        result = _adb(invoke, adb, serial, ["shell", "-T", "run-as", DEMO, "sha256sum", STAGING], "Could not verify the transferred model pack")
        checksum = re.fullmatch(r"([0-9a-f]{64})\s+" + re.escape(STAGING) + r"\s*", result.stdout)
        if checksum is None or checksum.group(1) != expected["sha256"]:
            raise RunnerError("Transferred model pack checksum differs")
        _adb(invoke, adb, serial, ["shell", "run-as", DEMO, "mv", STAGING, INBOX], "Could not publish the verified model pack in the inbox")
        return {"sizeBytes": int(measured.group(1)), "sha256": checksum.group(1), "transport": "adb-shell-no-pty"}
    finally:
        _adb(invoke, adb, serial, ["shell", "run-as", DEMO, "rm", "-f", STAGING], "Could not clean the model transfer staging file")


def run(action, serial, model_pack=None, with_models=False, abi="arm64-v8a", skip_build=False,
        output=None, here=HERE, adb=None, aapt=None, invoke=subprocess.run, build_runner=None, suite="standard"):
    """Return a passing report, or save failure evidence and raise RunnerError.

    Injected subprocess/build functions allow offline tests; defaults execute
    bounded local SDK tools. No action downloads model weights or invokes cloud
    inference. The installed demo has network permission; isolated tests do not.
    """
    if (action not in {"install", "test"} or abi not in {"arm64-v8a", "x86_64"}
            or not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:\[\]-]{0,255}", serial)):
        raise RunnerError("A supported action, ABI, and explicit valid device selector are required")
    if (with_models and (action != "test" or model_pack is None)) or (action == "test" and model_pack is not None and not with_models):
        raise RunnerError("Model tests require both --with-models and --model-pack")
    if (not isinstance(suite, str) or suite not in {"standard", *SUITE_RUNS}
            or suite != "standard" and (action != "test" or not with_models)):
        raise RunnerError("Reliability suites require test, --with-models, and --model-pack")
    phases = PHASES if suite == "standard" else tuple(run[0] for run in SUITE_RUNS[suite])
    here = Path(here).resolve()
    root = here.parents[1]
    destination = Path(output or here / "build/device-results" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")).resolve()
    try:
        destination.mkdir(parents=True, exist_ok=False)
    except OSError:
        raise RunnerError("A new writable result directory is required") from None
    report = {"schemaVersion": 1, "action": action, "status": "failed", "abi": abi,
              "withModels": with_models, "suite": suite, "recordedAt": datetime.now(timezone.utc).isoformat(), "phases": {}}
    installed, attempted = [], []
    started = False
    expected = None
    failure = None
    try:
        if model_pack is not None:
            catalog_path = here / "app/src/main/assets/model-catalog.json"
            expected = _verify_pack(model_pack, load_catalog(catalog_path))
            expected["catalogSha256"] = _digest(catalog_path)
            report["modelPack"] = expected
        adb = adb or _find_adb()
        state = _adb(invoke, adb, serial, ["get-state"], "The selected device is unavailable or unauthorized")
        if state.stdout.strip() != "device":
            raise RunnerError("The selected device is unavailable or unauthorized")
        device_abis = _adb(invoke, adb, serial, ["shell", "getprop", "ro.product.cpu.abilist"], "Could not check device ABI")
        if abi not in device_abis.stdout.strip().split(","):
            raise RunnerError("The selected ABI is unsupported by this device")
        if action == "test":
            _require_test_device_ready(invoke, adb, serial)
            for package in (HOST, TEST):
                if _present(invoke, adb, serial, package):
                    raise RunnerError("An isolated test package already exists; no packages were changed")
        if with_models:
            _stage_pack(model_pack, here, expected)
        if not skip_build:
            tasks = ([":sample-android:assembleDemoDebug"] if action == "install" else
                     [":sample-android:assembleAutomationDebug", ":sample-android:assembleAutomationDebugAndroidTest"])
            command = [str(root / "gradlew"), "-p", str(root), *tasks, "-PsampleAbi=" + abi,
                       "-PsampleModelTests=" + str(with_models).lower(), "--console=plain", "--no-daemon", "--no-parallel", "--max-workers=2"]
            if (build_runner or _build)(command, timeout_seconds=1200):
                raise RunnerError("Sample APK build failed or exceeded its deadline")
        outputs = ({DEMO: ("demo/debug", "demoDebug")} if action == "install" else {
            HOST: ("automation/debug", "automationDebug"),
            TEST: ("androidTest/automation/debug", "automationDebugAndroidTest"),
        })
        apks = {package: _apk_output(here / "app/build/outputs/apk" / directory, package, variant)
                for package, (directory, variant) in outputs.items()}
        aapt = aapt or _find_aapt(adb)
        report["apks"] = {package: _inspect_apk(invoke, aapt, apk, package, abi,
                                              expected["sha256"] if with_models and package == TEST else None,
                                              expected["catalogSha256"] if with_models and package == HOST else None)
                          for package, apk in apks.items()}
        # Validate every APK before making any installation changes.
        if action == "test":
            # A build may take minutes. Never replace a package installed by
            # somebody else after the first availability check.
            for package in (HOST, TEST):
                if _present(invoke, adb, serial, package):
                    raise RunnerError("An isolated test package appeared before installation; no packages were changed")
        for package, apk in apks.items():
            attempted.append(package)
            flags = ["-r", "-t"] if action == "install" else ["-t"]
            result = _adb(invoke, adb, serial, ["install", *flags, str(apk)], "Could not install a sample APK", timeout=180, check=False)
            if action == "test" and "INSTALL_FAILED_ALREADY_EXISTS" in result.stdout + result.stderr:
                # This package belongs to a competing install, including when
                # adb exits zero while Android reports an install failure.
                attempted.remove(package)
                raise RunnerError("An isolated test package was installed concurrently; it was left untouched")
            if result.returncode or re.search(r"(?m)^Success\s*$", result.stdout) is None:
                raise RunnerError("Could not confirm sample APK installation")
            installed.append(package)
        if action == "install":
            if model_pack is not None:
                report["modelPackTransfer"] = _seed_pack(invoke, adb, serial, model_pack, expected)
            report["installedPackage"] = DEMO
        else:
            # Building/installing can take minutes after the initial check. The
            # phone may lock or doze meanwhile; cleanup still owns these APKs.
            _require_test_device_ready(invoke, adb, serial)
            started = True
            if suite == "standard":
                count = 10 if with_models else 6
                classes = BASIC_UI_CLASS + "," + UI_CLASS + ("," + MODEL_CLASS if with_models else "")
                runs = (("standard", classes, count),)
            else:
                runs = SUITE_RUNS[suite]
                report["instrumentationRuns"] = []
            passing = 0
            for phase, classes, count in runs:
                if phase == "recovery-resume":
                    _adb(invoke, adb, serial, ["shell", "am", "force-stop", HOST], "Could not stop the owned host between recovery processes")
                    report["recoveryProcessStopRequested"] = True
                if suite != "standard":
                    _require_test_device_ready(invoke, adb, serial)
                result = _adb(invoke, adb, serial,
                              ["shell", "am", "instrument", "-w", "-r", "-e", "disableAnalytics", "true", "-e", "class", classes, TEST + "/" + RUNNER],
                              "Sample instrumentation failed or exceeded its deadline", timeout=1200 if with_models else 300, check=False)
                text = result.stdout + result.stderr
                filename = "instrumentation.txt" if suite == "standard" else f"instrumentation-{phase}.txt"
                (destination / filename).write_text(text.replace(serial, "[selected-device]"), encoding="utf-8")
                if result.returncode or not _instrumentation_passed(text, count):
                    raise RunnerError(f"Instrumentation did not report exactly {count} passing tests")
                passing += count
                if suite != "standard":
                    report["instrumentationRuns"].append({"phase": phase, "selector": classes, "passingTests": count})
                    observed, errors = _collect(invoke, adb, serial, expected, destination, phases=(phase,))
                    report["phases"].update(observed)
                    if errors:
                        raise RunnerError("Reliability phase evidence was missing, invalid, or failed")
                    if phase == "recovery-resume":
                        _validate_recovery_pair(report["phases"])
            report["passingTests"] = passing
    except BaseException as caught:
        failure = caught
    finally:
        errors, removed = [], []
        if action == "test":
            # Absence before install and matching APK bytes do not prove ownership
            # if the reply was lost. Preserve any uncertain installation and its data.
            for package in attempted:
                if package not in installed:
                    try:
                        if _present(invoke, adb, serial, package):
                            errors.append("unconfirmed-ownership:" + package)
                    except BaseException as caught:
                        errors.append("install-state:" + package)
                        failure = failure or caught
            if HOST in installed:
                try:
                    _adb(invoke, adb, serial, ["shell", "am", "force-stop", HOST], "Could not stop the isolated test host")
                except BaseException as caught:
                    errors.append("force-stop")
                    failure = failure or caught
            if started and with_models:
                try:
                    report["phases"], report["reportErrors"] = _collect(invoke, adb, serial, expected, destination, phases=phases)
                    if report["reportErrors"]:
                        failure = failure or RunnerError("Sample model phase reports are missing, invalid, or failed")
                    elif "recovery-resume" in phases:
                        _validate_recovery_pair(report["phases"])
                except BaseException as caught:
                    failure = failure or caught
            for package in reversed(installed):
                try:
                    result = _adb(invoke, adb, serial, ["uninstall", package], "Could not remove an isolated test package")
                    if re.search(r"(?m)^Success\s*$", result.stdout) is None:
                        raise RunnerError("Could not confirm isolated test package cleanup")
                    removed.append(package)
                except BaseException as caught:
                    errors.append(package)
                    failure = failure or caught
        report["cleanup"] = {"removedPackages": removed, "errors": errors}
        report["status"] = "passed" if failure is None else "failed"
        if failure is not None:
            report["failure"] = _install_failure_message(failure, "The sample action was interrupted or could not complete", errors)
        try:
            (destination / "report.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
        except OSError:
            failure = failure or RunnerError("Could not save the sample result report")
    if failure is not None:
        if isinstance(failure, (KeyboardInterrupt, _Interrupted)):
            raise failure
        error = failure if isinstance(failure, RunnerError) else RunnerError("Could not complete the sample action")
        if any(item.startswith(("unconfirmed-ownership:", "install-state:")) for item in errors):
            error = RunnerError(report["failure"])
        error.report_path = destination / "report.json"
        raise error from None
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Explicit adb selector; never saved in reports")
    parser.add_argument("--adb", type=Path, help="Override SDK adb discovery")
    parser.add_argument("--aapt", type=Path, help="Override SDK aapt discovery")
    actions = parser.add_subparsers(dest="action", required=True)
    for action in ("install", "test"):
        command = actions.add_parser(action, help="Install the user-facing demo" if action == "install" else "Run isolated acceptance and remove its packages")
        command.add_argument("--abi", choices=("arm64-v8a", "x86_64"), default="arm64-v8a")
        command.add_argument("--model-pack", type=Path, help="Previously prepared ZIP; every model checksum is verified")
        command.add_argument("--skip-build", action="store_true", help="Explicitly reuse APKs; identities, permissions, ABI, and embedded model pack are still checked")
        command.add_argument("--output", type=Path, help="New result directory; default is ignored build/device-results")
        if action == "test":
            command.add_argument("--with-models", action="store_true", help="Run six UI tests plus four real-model phases; requires --model-pack")
            command.add_argument("--suite", choices=("standard", *SUITE_RUNS), default="standard",
                                 help="Select real-model reliability cases; all nonstandard suites require --with-models")
    args = parser.parse_args(argv)
    previous = {}
    interrupted = False

    def stop(number, _frame):
        nonlocal interrupted
        if not interrupted:
            interrupted = True
            raise _Interrupted(number)

    try:
        for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            previous[number] = signal.signal(number, stop)
        output = args.output or HERE / "build/device-results" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
        run(args.action, args.serial, args.model_pack, getattr(args, "with_models", False), args.abi,
            args.skip_build, output=output, adb=args.adb, aapt=args.aapt, suite=getattr(args, "suite", "standard"))
        print("Sample installed and left available" if args.action == "install" else "Isolated sample acceptance passed")
        print("Results: " + str(output.resolve() / "report.json"))
        return 0
    except RunnerError as failure:
        print(str(failure), file=sys.stderr)
        if failure.report_path is not None:
            print("Results: " + str(failure.report_path), file=sys.stderr)
        return 1
    except _Interrupted as failure:
        print("Sample action interrupted", file=sys.stderr)
        return 128 + failure.number
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


if __name__ == "__main__":
    sys.exit(main())
