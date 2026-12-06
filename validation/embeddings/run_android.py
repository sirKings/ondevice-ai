#!/usr/bin/env python3
"""Run opt-in embedding acceptance on one explicitly selected physical Android device."""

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
import subprocess
import sys


HERE = Path(__file__).resolve().parent
APP = "dev.ondevice.ai.validation.embeddings"
TEST_APP = APP + ".test"
PHASES = ("golden", "retrieval", "lifecycle", "observations")
FORBIDDEN_FIELDS = {"serial", "serialnumber", "androidid", "devicename", "installedapps", "advertisingid"}


class RunnerError(ValueError):
    """Operational failure without device identifiers or arbitrary subprocess diagnostics."""

    report_path = None


class _Interrupted(BaseException):
    def __init__(self, number):
        self.number = number


def _call(invoke, command, operation, timeout=30, check=True, cwd=None):
    try:
        result = invoke(command, capture_output=True, text=True, timeout=timeout, check=False, cwd=cwd)
    except (OSError, UnicodeError, subprocess.SubprocessError):
        raise RunnerError(operation) from None
    if check and result.returncode:
        raise RunnerError(operation)
    return result


def _adb(invoke, adb, serial, arguments, operation, timeout=30, check=True):
    return _call(invoke, [str(adb), "-s", serial, *arguments], operation, timeout, check)


def _find_adb():
    sdk = os.environ.get("ANDROID_HOME")
    candidate = Path(sdk) / "platform-tools/adb" if sdk else None
    if candidate is not None and candidate.is_file():
        return candidate
    found = shutil.which("adb")
    if not found:
        raise RunnerError("Android SDK adb was not found")
    return Path(found)


def _find_aapt(adb):
    candidates = list((Path(adb).parent.parent / "build-tools").glob("*/aapt"))
    if candidates:
        return max(candidates, key=lambda path: tuple(int(item) for item in re.findall(r"\d+", path.parent.name)))
    found = shutil.which("aapt")
    if not found:
        raise RunnerError("Android SDK aapt was not found")
    return Path(found)


def _digest(path):
    result = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def _prepare(here):
    from prepare import prepare

    target = here / "android/app/build/verifiedAssets"
    prepare(lock_path=here / "assets.lock.json", source_dir=here / "build/assets", output=target)
    for name in ("assets.lock.json", "corpus.json", "reference.json"):
        shutil.copyfile(here / name, target / name)


def _build(command, timeout_seconds):
    path = HERE.parents[1] / "apple/scripts/run_with_timeout.py"
    specification = importlib.util.spec_from_file_location("ondevice_build_timeout", path)
    module = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(module)
    return module.run(command, timeout_seconds=timeout_seconds)


def _instrumentation_passed(output):
    if re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|shortMsg=", output, re.IGNORECASE):
        return False
    statuses = [int(code) for code in re.findall(r"(?m)^INSTRUMENTATION_STATUS_CODE:\s*(-?\d+)\s*$", output)]
    return (
        statuses.count(0) == 4
        and all(code >= 0 for code in statuses)
        and re.search(r"(?m)^OK \(4 tests\)\s*$", output) is not None
        and re.findall(r"(?m)^INSTRUMENTATION_CODE:\s*(-?\d+)\s*$", output) == ["-1"]
    )


def _private_identifiers(value):
    if isinstance(value, dict):
        return any(re.sub(r"[_-]", "", key).lower() in FORBIDDEN_FIELDS or _private_identifiers(item)
                   for key, item in value.items())
    if isinstance(value, list):
        return any(_private_identifiers(item) for item in value)
    return False


def _provenance(here):
    lock = json.loads((here / "assets.lock.json").read_text(encoding="utf-8"))
    graph = next(item for item in lock["files"] if item["path"] == "onnx/model.onnx")
    reference = json.loads((here / "reference.json").read_text(encoding="utf-8"))
    if reference["model"]["graphSha256"] != graph["sha256"] or reference["reference"]["onnxRuntime"] != "1.24.3":
        raise RunnerError("Host reference provenance differs")
    return {"modelSha256": graph["sha256"], "runtimeVersion": "1.24.3",
            "corpusSha256": _digest(here / "corpus.json"), "referenceSha256": _digest(here / "reference.json")}


def _collect(invoke, adb, serial, expected):
    reports, errors = {}, []
    for phase in PHASES:
        try:
            result = _adb(invoke, adb, serial, ["exec-out", "run-as", APP, "cat", f"files/embedding-validation/{phase}.json"],
                          "Could not collect device phase report")
            if len(result.stdout.encode("utf-8")) > 2 * 1024 * 1024 or serial in result.stdout:
                raise RunnerError("Unsupported device phase report")
            report = json.loads(result.stdout, parse_constant=lambda _: (_ for _ in ()).throw(ValueError()))
            if (not isinstance(report, dict) or type(report.get("schemaVersion")) is not int
                    or report["schemaVersion"] != 1 or report.get("status") not in {"passed", "failed"}
                    or report.get("phase") != phase
                    or _private_identifiers(report)):
                raise RunnerError("Unsupported device phase report")
            if report["status"] == "passed" and any(report.get(key) != value for key, value in expected.items()):
                raise RunnerError("Device phase provenance differs")
            reports[phase] = report
        except (RunnerError, ValueError, UnicodeError, RecursionError):
            errors.append(phase)
    return reports, errors


def run(serial, output=None, skip_build=False, here=HERE, adb=None, aapt=None,
        invoke=subprocess.run, build_runner=None, prepare_assets=None):
    """Return a passing combined report; preserve a report and raise on any failure."""
    if not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:\[\]-]{0,255}", serial):
        raise RunnerError("An explicit valid device selector is required")
    here = Path(here).resolve()
    root = here.parents[1]
    destination = Path(output or here / "build/device-results" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")).resolve()
    try:
        destination.mkdir(parents=True, exist_ok=False)
    except OSError:
        raise RunnerError("A new writable result directory is required") from None
    report = {"schemaVersion": 1, "status": "failed", "recordedAt": datetime.now(timezone.utc).isoformat(), "phases": {}}
    installed = []
    attempted = []
    started = False
    failure = None
    expected = {}
    try:
        adb = adb or _find_adb()
        state = _adb(invoke, adb, serial, ["get-state"], "The selected device is unavailable or unauthorized")
        if state.stdout.strip() != "device":
            raise RunnerError("The selected device is unavailable or unauthorized")
        emulator = _adb(invoke, adb, serial, ["shell", "getprop", "ro.kernel.qemu"], "Could not verify physical-device status")
        if emulator.stdout.strip() == "1":
            raise RunnerError("Physical validation cannot use an emulator")
        for package in (APP, TEST_APP):
            existing = _adb(invoke, adb, serial, ["shell", "pm", "path", package], "Could not verify validation package availability", check=False)
            if existing.stdout.strip().startswith("package:"):
                raise RunnerError("A validation package already exists; no packages were changed")
            if existing.returncode not in (0, 1) or existing.stdout.strip() or existing.stderr.strip():
                raise RunnerError("Could not verify validation package availability")
        (prepare_assets or _prepare)(here)
        expected = _provenance(here)
        report["expectedProvenance"] = expected
        if not skip_build:
            command = [str(root / "gradlew"), "-p", str(here / "android"), ":app:assembleDebug", ":app:assembleDebugAndroidTest",
                       "--console=plain", "--no-daemon", "--no-parallel", "--max-workers=2"]
            if (build_runner or _build)(command, timeout_seconds=1200):
                raise RunnerError("Validation APK build failed")
        apks = {
            APP: here / "android/app/build/outputs/apk/debug/app-debug.apk",
            TEST_APP: here / "android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk",
        }
        aapt = aapt or _find_aapt(adb)
        report["apks"] = {}
        for package, apk in apks.items():
            if not apk.is_file():
                raise RunnerError("A validation APK is missing")
            manifest = _call(invoke, [str(aapt), "dump", "badging", str(apk)], "Could not inspect validation APK identity")
            identity = re.search(r"(?m)^package: name='([^']+)'", manifest.stdout)
            if identity is None or identity.group(1) != package:
                raise RunnerError("Validation APK package identity differs")
            report["apks"][package] = {"sha256": _digest(apk)}
        revision = _call(invoke, ["git", "-C", str(root), "rev-parse", "HEAD"], "Could not inspect harness source revision", check=False)
        dirty = _call(invoke, ["git", "-C", str(root), "status", "--porcelain"], "Could not inspect harness source state", check=False)
        report["hostSourceCommit"] = revision.stdout.strip() if revision.returncode == 0 else None
        report["hostSourceDirty"] = bool(dirty.stdout) if dirty.returncode == 0 else None
        for package, apk in apks.items():
            attempted.append(package)
            result = _adb(invoke, adb, serial, ["install", "-r", "-t", str(apk)], "Could not install a validation APK", timeout=120)
            if re.search(r"(?m)^Success\s*$", result.stdout) is None:
                raise RunnerError("Could not confirm validation APK installation")
            installed.append(package)
        started = True
        instrumentation = _adb(invoke, adb, serial,
                               ["shell", "am", "instrument", "-w", "-r", "-e", "disableAnalytics", "true", "-e", "class",
                                APP + ".DeviceEmbeddingAcceptanceTest", TEST_APP + "/androidx.test.runner.AndroidJUnitRunner"],
                               "Device instrumentation failed or exceeded its deadline", timeout=900, check=False)
        text = instrumentation.stdout + instrumentation.stderr
        (destination / "instrumentation.txt").write_text(text.replace(serial, "[selected-device]"), encoding="utf-8")
        if instrumentation.returncode or not _instrumentation_passed(text):
            raise RunnerError("Instrumentation did not report four passing tests")
    except BaseException as caught:
        failure = caught
    finally:
        cleanup = []
        # A reply can be lost after Android committed an install. All these
        # packages were absent before this invocation and had a verified APK.
        for package in attempted:
            if package not in installed:
                try:
                    observed = _adb(invoke, adb, serial, ["shell", "pm", "path", package], "Could not confirm an attempted install", check=False)
                    if observed.returncode == 0 and observed.stdout.strip().startswith("package:"):
                        installed.append(package)
                except BaseException as caught:
                    cleanup.append("install-state:" + package)
                    if failure is None:
                        failure = caught
        if APP in installed:
            try:
                _adb(invoke, adb, serial, ["shell", "am", "force-stop", APP], "Could not stop the validation app")
            except BaseException as caught:
                cleanup.append("force-stop")
                if failure is None:
                    failure = caught
        try:
            if started:
                report["phases"], report["reportErrors"] = _collect(invoke, adb, serial, expected)
                if failure is None and (report["reportErrors"] or any(item["status"] != "passed" for item in report["phases"].values())):
                    failure = RunnerError("Device phase reports are missing, invalid, or failed")
        except BaseException as caught:
            if failure is None:
                failure = caught
        for package in reversed(installed):
            try:
                result = _adb(invoke, adb, serial, ["uninstall", package], "Could not remove a validation package")
                if re.search(r"(?m)^Success\s*$", result.stdout) is None:
                    cleanup.append(package)
            except BaseException as caught:
                cleanup.append(package)
                if failure is None:
                    failure = caught
        report["cleanup"] = {"removedPackages": [package for package in reversed(installed) if package not in cleanup], "errors": cleanup}
        if failure is None and cleanup:
            failure = RunnerError("Validation package cleanup failed")
        report["status"] = "passed" if failure is None else "failed"
        if failure is not None:
            report["failure"] = str(failure) if isinstance(failure, RunnerError) else "Device validation was interrupted or could not complete"
        (destination / "report.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
    if failure is not None:
        if isinstance(failure, (KeyboardInterrupt, _Interrupted)):
            raise failure
        error = failure if isinstance(failure, RunnerError) else RunnerError("Could not execute device validation")
        error.report_path = destination / "report.json"
        raise error from None
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True, help="Explicit adb device selector; never saved in reports")
    parser.add_argument("--skip-build", action="store_true", help="Explicitly reuse already built APKs")
    parser.add_argument("--output", type=Path, help="A new result directory; defaults below ignored build/device-results")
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
        run(args.serial, output, args.skip_build)
        print("Physical embedding validation passed; results were saved")
        print("Results: " + str(output.resolve() / "report.json"))
        return 0
    except RunnerError as failure:
        print(str(failure), file=sys.stderr)
        if failure.report_path is not None:
            print("Results: " + str(failure.report_path), file=sys.stderr)
        return 1
    except _Interrupted as failure:
        print("Physical embedding validation interrupted", file=sys.stderr)
        return 128 + failure.number
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


if __name__ == "__main__":
    sys.exit(main())
