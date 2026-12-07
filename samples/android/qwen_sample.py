#!/usr/bin/env python3
"""Install a new offline Qwen manual sample and leave its verified weights installed.

Uses only the dedicated .qwen package. Existing installations are never replaced.
No downloads, inference tests, instrumentation, or device-setting changes run.
"""

import argparse
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile
import zipfile

import larger_model_device as model
import sample_device as base
from prepare_demo_pack import PreparationError, _no_symlinks


HERE = Path(__file__).resolve().parent
PACKAGE = "dev.ondevice.ai.sample.qwen"
ACTIVITY = PACKAGE + "/dev.ondevice.ai.sample.QwenSampleActivity"
DEVICE_ROOT = "files/larger-model-validation/" + model.MODEL_ID
RunnerError = base.RunnerError


def _stage_lock(here, raw):
    target = here / "app/build/qwenAssets/larger-model.lock.json"
    temporary = None
    try:
        _no_symlinks(target)
        target.parent.mkdir(parents=True, exist_ok=True)
        _no_symlinks(target)
        if any(path.name != target.name for path in target.parent.iterdir()):
            raise RunnerError("Qwen APK asset staging contains unexpected files")
        with tempfile.NamedTemporaryFile(dir=target.parent, prefix=".qwen-lock-", delete=False) as output:
            temporary = Path(output.name)
            output.write(raw)
        if base._digest(temporary) != model.LOCK_SHA256:
            raise RunnerError("The staged Qwen metadata changed")
        temporary.replace(target)
    except (OSError, PreparationError):
        raise RunnerError("Could not stage the verified Qwen metadata") from None
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _inspect_apk(invoke, aapt, apk):
    proof = base._inspect_apk(invoke, aapt, apk, PACKAGE, "arm64-v8a")
    try:
        with zipfile.ZipFile(apk) as archive:
            entries = archive.infolist()
            if len(entries) > 32768 or len({entry.filename for entry in entries}) != len(entries):
                raise RunnerError("Unsupported Qwen APK archive inventory")
            for entry in entries:
                name = entry.filename.lower()
                debug_metadata = entry.filename == "DebugProbesKt.bin" and 0 < entry.file_size <= 65536
                if (name.endswith((".zip", ".litertlm", ".onnx", ".tflite", ".gguf", ".safetensors", ".bin")) and not debug_metadata
                        or name.startswith("assets/") and entry.file_size > 262144
                        or name.startswith("lib/") and name.split("/")[1] != "arm64-v8a"):
                    raise RunnerError("The Qwen APK must contain metadata without embedded model weights or ZIPs")
            with archive.open(model.LOCK_ASSET) as source:
                raw = source.read(32769)
            if len(raw) > 32768 or hashlib.sha256(raw).hexdigest() != model.LOCK_SHA256:
                raise RunnerError("The Qwen APK lock differs; rebuild without --skip-build")
        return proof
    except (OSError, KeyError, zipfile.BadZipFile):
        raise RunnerError("Could not verify the Qwen APK metadata") from None


def _transfer(invoke, adb, serial, directory, asset):
    staging = DEVICE_ROOT + "/." + asset["path"] + ".staging"
    final = DEVICE_ROOT + "/" + asset["path"]
    try:
        with model._transfer_source(directory / asset["path"], asset["sizeBytes"]) as source:
            base._adb(invoke, adb, serial, ["shell", "-T", "run-as", PACKAGE, "dd", "of=" + staging, "bs=1048576"],
                      "Could not stream a verified Qwen asset", timeout=900, stdin=source)
        size = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", PACKAGE, "wc", "-c", staging],
                         "Could not measure a Qwen transfer")
        measured = re.fullmatch(r"\s*([0-9]+)\s+" + re.escape(staging) + r"\s*", size.stdout)
        if measured is None or int(measured.group(1)) != asset["sizeBytes"]:
            raise RunnerError("Transferred Qwen asset size differs")
        checksum = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", PACKAGE, "sha256sum", staging],
                             "Could not verify a Qwen transfer", timeout=180)
        digest = re.fullmatch(r"([0-9a-f]{64})\s+" + re.escape(staging) + r"\s*", checksum.stdout)
        if digest is None or digest.group(1) != asset["sha256"]:
            raise RunnerError("Transferred Qwen asset checksum differs")
        base._adb(invoke, adb, serial, ["shell", "run-as", PACKAGE, "mv", staging, final], "Could not publish a verified Qwen asset")
        return {"sizeBytes": asset["sizeBytes"], "sha256": asset["sha256"], "transport": "adb-shell-no-pty"}
    finally:
        base._adb(invoke, adb, serial, ["shell", "run-as", PACKAGE, "rm", "-f", staging], "Could not remove private Qwen transfer staging")


def _launch(invoke, adb, serial):
    result = base._adb(invoke, adb, serial, ["shell", "am", "start", "-W", "-n", ACTIVITY],
                       "Could not launch the dedicated Qwen sample", timeout=60)
    if re.search(r"(?m)^Status:\s*ok\s*$", result.stdout) is None:
        raise RunnerError("Could not confirm the dedicated Qwen sample launch")


def _remove_owned(invoke, adb, serial, cleanup):
    try:
        base._adb(invoke, adb, serial, ["shell", "am", "force-stop", PACKAGE], "Could not stop the owned Qwen sample")
    except BaseException:
        cleanup["errors"].append("force-stop")
    try:
        result = base._adb(invoke, adb, serial, ["uninstall", PACKAGE], "Could not remove the newly owned Qwen sample")
        if re.search(r"(?m)^Success\s*$", result.stdout) is None:
            raise RunnerError("Could not confirm owned Qwen sample cleanup")
        cleanup["removedPackages"].append(PACKAGE)
        return False
    except BaseException:
        cleanup["errors"].append(PACKAGE)
        return True


def run(serial, model_dir, skip_build=False, output=None, here=HERE, adb=None, aapt=None,
        invoke=subprocess.run, build_runner=None):
    if not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:\[\]-]{0,255}", serial):
        raise RunnerError("An explicit valid device selector is required")
    here = Path(here).resolve()
    root = here.parents[1]
    destination = Path(output or here / "build/qwen-results" / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")).resolve()
    try:
        destination.mkdir(parents=True, exist_ok=False)
    except OSError:
        raise RunnerError("A new writable Qwen result directory is required") from None
    report = {"schemaVersion": 1, "action": "install-manual-sample", "status": "failed", "package": PACKAGE,
              "recordedAt": datetime.now(timezone.utc).isoformat(), "abi": "arm64-v8a",
              "leaveInstalled": False, "inferenceAssessed": False, "transfers": {}}
    attempted, installed, failure = False, False, None
    cleanup = {"removedPackages": [], "errors": []}
    try:
        lock, raw = model._load_lock(here)
        directory = model._verify_models(model_dir, lock)
        report["modelId"], report["lockSha256"] = model.MODEL_ID, model.LOCK_SHA256
        adb = adb or base._find_adb()
        state = base._adb(invoke, adb, serial, ["get-state"], "The selected device is unavailable or unauthorized")
        if state.stdout.strip() != "device":
            raise RunnerError("The selected device is unavailable or unauthorized")
        abi = base._adb(invoke, adb, serial, ["shell", "getprop", "ro.product.cpu.abilist"], "Could not check the selected device ABI")
        if "arm64-v8a" not in abi.stdout.strip().split(","):
            raise RunnerError("The manual Qwen sample requires an ARM64 device")
        base._require_test_device_ready(invoke, adb, serial)
        if base._present(invoke, adb, serial, PACKAGE):
            raise RunnerError("A Qwen sample already exists; it was left untouched")
        _stage_lock(here, raw)
        if not skip_build:
            command = [str(root / "gradlew"), "-p", str(root), ":sample-android:assembleQwenDebug", "-PsampleAbi=arm64-v8a",
                       "-PsampleModelTests=false", "-PsampleLargerModelTests=false", "--console=plain", "--no-daemon",
                       "--no-parallel", "--max-workers=2"]
            if (build_runner or base._build)(command, timeout_seconds=1200):
                raise RunnerError("Qwen APK build failed or exceeded its deadline")
        apk = base._apk_output(here / "app/build/outputs/apk/qwen/debug", PACKAGE, "qwenDebug")
        report["apk"] = _inspect_apk(invoke, aapt or base._find_aapt(adb), apk)
        if base._present(invoke, adb, serial, PACKAGE):
            raise RunnerError("A Qwen sample appeared before installation; it was left untouched")
        attempted = True
        result = base._adb(invoke, adb, serial, ["install", "-t", str(apk)], "Could not install the dedicated Qwen sample", timeout=180, check=False)
        if "INSTALL_FAILED_ALREADY_EXISTS" in result.stdout + result.stderr:
            attempted = False
            raise RunnerError("A competing Qwen installation appeared; it was left untouched")
        if result.returncode or re.search(r"(?m)^Success\s*$", result.stdout) is None:
            raise RunnerError("Could not confirm the Qwen sample installation")
        installed = True
        base._require_test_device_ready(invoke, adb, serial)
        # The missing-files screen keeps this owned window awake during the long transfer.
        _launch(invoke, adb, serial)
        base._adb(invoke, adb, serial, ["shell", "run-as", PACKAGE, "mkdir", "-p", DEVICE_ROOT], "Could not prepare private Qwen model storage")
        for asset in lock["assets"]:
            report["transfers"][model.ASSET_ROLES[asset["path"]]] = _transfer(invoke, adb, serial, directory, asset)
        base._require_test_device_ready(invoke, adb, serial)
        base._adb(invoke, adb, serial, ["shell", "am", "force-stop", PACKAGE], "Could not restart the owned Qwen sample")
        _launch(invoke, adb, serial)
    except BaseException as caught:
        failure = caught
    finally:
        if failure is not None and attempted and not installed:
            try:
                if base._present(invoke, adb, serial, PACKAGE):
                    cleanup["errors"].append("unconfirmed-ownership:" + PACKAGE)
            except BaseException as caught:
                cleanup["errors"].append("install-state:" + PACKAGE)
                failure = failure or caught
        if failure is not None and installed:
            installed = _remove_owned(invoke, adb, serial, cleanup)
        report["cleanup"] = cleanup
        report["status"] = "passed" if failure is None else "failed"
        report["leaveInstalled"] = failure is None and installed
        if failure is not None:
            report["failure"] = base._install_failure_message(failure, "Qwen sample installation was interrupted or could not complete", cleanup["errors"])
        try:
            (destination / "report.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
        except OSError:
            failure = failure or RunnerError("Could not save the Qwen installation receipt")
            if installed:
                installed = _remove_owned(invoke, adb, serial, cleanup)
    if failure is not None:
        if isinstance(failure, (KeyboardInterrupt, base._Interrupted)):
            raise failure
        error = failure if isinstance(failure, RunnerError) else RunnerError("Could not install the manual Qwen sample")
        if any(item.startswith(("unconfirmed-ownership:", "install-state:")) for item in cleanup["errors"]):
            error = RunnerError(report["failure"])
        error.report_path = destination / "report.json"
        raise error from None
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--model-dir", required=True, type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--skip-build", action="store_true")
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
        run(args.serial, args.model_dir, args.skip_build, args.output, adb=args.adb, aapt=args.aapt)
        print("Qwen manual sample installed with verified local weights and left open")
        return 0
    except RunnerError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (KeyboardInterrupt, base._Interrupted):
        print("Qwen sample installation interrupted; owned-install cleanup was attempted", file=sys.stderr)
        return 130
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


if __name__ == "__main__":
    raise SystemExit(main())
