#!/usr/bin/env python3
"""Install the isolated vision experiment with a trusted local LiteRT model.

Requires an explicit device, expected model SHA-256 and new receipt directory.
Never downloads weights, replaces an installed app, runs inference, or changes
device settings. A successful install leaves only this experiment open.
"""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import stat
import subprocess
import sys
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
# Reuse the bounded adb/APK helpers; this script also runs from outside the repo.
sys.path.insert(0, str(ROOT / "samples/android"))
try:
    import sample_device as base
    from prepare_demo_pack import PreparationError, _no_symlinks
finally:
    sys.path.pop(0)


PACKAGE = "dev.ondevice.ai.experiment.vision"
ACTIVITY = PACKAGE + "/" + PACKAGE + ".VisionActivity"
DEVICE_ROOT = "files/vision-experiment"
MAX_MODEL_BYTES = 6 * 1024 ** 3
DEVICE_HEADROOM_BYTES = 1024 ** 3
RunnerError = base.RunnerError


@contextmanager
def _source(path, expected_size=None):
    """Open a regular local file without following a leaf or parent symlink."""
    descriptor = None
    try:
        path = Path(os.path.abspath(path))
        _no_symlinks(path)
        descriptor = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        metadata = os.fstat(descriptor)
        if (not stat.S_ISREG(metadata.st_mode) or not 0 < metadata.st_size <= MAX_MODEL_BYTES
                or expected_size is not None and metadata.st_size != expected_size):
            raise RunnerError("A bounded, unchanged regular model file is required")
        with os.fdopen(descriptor, "rb") as source:
            descriptor = None
            yield source
    except (OSError, PreparationError):
        raise RunnerError("Could not read the trusted local model file") from None
    finally:
        if descriptor is not None:
            os.close(descriptor)


def _verify_model(path, expected_sha256):
    if not isinstance(expected_sha256, str) or not re.fullmatch(r"[0-9a-f]{64}", expected_sha256):
        raise RunnerError("Supply a complete lowercase SHA-256 from the trusted model source")
    if Path(path).suffix != ".litertlm":
        raise RunnerError("A local .litertlm model file is required")
    with _source(path) as source:
        size = os.fstat(source.fileno()).st_size
        digest, remaining = hashlib.sha256(), size
        while True:
            chunk = source.read(min(1024 * 1024, remaining + 1))
            if not chunk:
                break
            remaining -= len(chunk)
            if remaining < 0:
                raise RunnerError("The local model changed during verification")
            digest.update(chunk)
        if remaining or digest.hexdigest() != expected_sha256:
            raise RunnerError("The local model checksum does not match the trusted source")
    return {"schemaVersion": 1, "modelSha256": expected_sha256,
            "modelSizeBytes": size, "runtimeVersion": "0.20.0"}


def _inspect_apk(invoke, aapt, apk):
    proof = base._inspect_apk(invoke, aapt, apk, PACKAGE, "arm64-v8a")
    try:
        with zipfile.ZipFile(apk) as archive:
            entries = archive.infolist()
            if len(entries) > 32768 or len({entry.filename for entry in entries}) != len(entries):
                raise RunnerError("Unsupported vision APK inventory")
            for entry in entries:
                name = entry.filename.lower()
                debug_metadata = entry.filename == "DebugProbesKt.bin" and 0 < entry.file_size <= 65536
                if (name.endswith((".zip", ".litertlm", ".onnx", ".tflite", ".gguf", ".safetensors", ".bin"))
                        and not debug_metadata or name.startswith("assets/") and entry.file_size > 262144
                        or name.startswith("lib/") and name.split("/")[1] != "arm64-v8a"):
                    raise RunnerError("The experiment APK must not embed model weights or ZIP archives")
    except (OSError, zipfile.BadZipFile):
        raise RunnerError("Could not verify the weight-free vision APK") from None
    return proof


def _transfer(invoke, adb, serial, source, name, size, sha256):
    staging, final = DEVICE_ROOT + "/." + name + ".staging", DEVICE_ROOT + "/" + name
    base._adb(invoke, adb, serial, ["shell", "-T", "run-as", PACKAGE, "dd", "of=" + staging, "bs=1048576"],
              "Could not transfer a verified vision file", timeout=900, stdin=source)
    measured = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", PACKAGE, "wc", "-c", staging],
                         "Could not measure the transferred vision file")
    if re.fullmatch(r"\s*" + str(size) + r"\s+" + re.escape(staging) + r"\s*", measured.stdout) is None:
        raise RunnerError("The transferred vision file size differs")
    checksum = base._adb(invoke, adb, serial, ["shell", "-T", "run-as", PACKAGE, "sha256sum", staging],
                         "Could not verify the transferred vision file", timeout=180)
    if re.fullmatch(sha256 + r"\s+" + re.escape(staging) + r"\s*", checksum.stdout) is None:
        raise RunnerError("The transferred vision file checksum differs")
    base._adb(invoke, adb, serial, ["shell", "run-as", PACKAGE, "mv", staging, final],
              "Could not publish the verified vision file")


def _require_device_space(invoke, adb, serial, model_size, apk_size):
    """Require known /data capacity before installing or transferring large files."""
    result = base._adb(invoke, adb, serial, ["shell", "df", "-Pk", "/data"],
                       "Could not check available device storage")
    if len(result.stdout) > 8192:
        raise RunnerError("The device storage response is not supported")
    lines = [line.strip() for line in result.stdout.splitlines() if line.strip()]
    if (len(lines) != 2 or re.fullmatch(
            r"Filesystem\s+(?:1024-blocks|1K-blocks)\s+Used\s+Available\s+(?:Capacity|Use%)\s+Mounted on",
            lines[0]) is None):
        raise RunnerError("Available /data storage could not be confirmed")
    # Android may report the current user's bind mount for a query of /data.
    measured = re.fullmatch(
        r"\S+\s+([0-9]{1,16})\s+([0-9]{1,16})\s+([0-9]{1,16})\s+([0-9]{1,3})%\s+/data(?:/user/[0-9]+)?",
        lines[1])
    if measured is None:
        raise RunnerError("Available /data storage could not be confirmed")
    total, used, available, capacity = (int(value) for value in measured.groups())
    if total == 0 or not 0 <= used <= total or not 0 <= available <= total or capacity > 100:
        raise RunnerError("Available /data storage could not be confirmed")
    required = model_size + apk_size + DEVICE_HEADROOM_BYTES
    available_bytes = available * 1024
    if available_bytes < required:
        raise RunnerError("Insufficient device storage for the model, APK and 1 GiB of headroom")
    return {"availableBytes": available_bytes, "requiredBytes": required,
            "headroomBytes": DEVICE_HEADROOM_BYTES}


def _remove_owned(invoke, adb, serial, cleanup):
    try:
        base._adb(invoke, adb, serial, ["shell", "am", "force-stop", PACKAGE], "Could not stop the owned vision experiment")
    except BaseException:
        cleanup["errors"].append("force-stop")
    try:
        removed = base._adb(invoke, adb, serial, ["uninstall", PACKAGE], "Could not remove the owned vision experiment")
        if re.search(r"(?m)^Success\s*$", removed.stdout) is None:
            raise RunnerError("Could not confirm vision experiment cleanup")
        cleanup["removedPackages"].append(PACKAGE)
    except BaseException:
        cleanup["errors"].append(PACKAGE)


def run(serial, model_file, model_sha256, output, skip_build=False, root=ROOT,
        adb=None, aapt=None, invoke=subprocess.run, build_runner=None):
    if not isinstance(serial, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:\[\]-]{0,255}", serial):
        raise RunnerError("An explicit valid device selector is required")
    destination = Path(os.path.abspath(output))
    try:
        _no_symlinks(destination)
        destination.mkdir(parents=True, exist_ok=False)
    except (OSError, PreparationError):
        raise RunnerError("A new writable receipt directory without symlinks is required") from None
    report = {"schemaVersion": 1, "action": "install-manual-vision-experiment", "status": "failed",
              "package": PACKAGE, "recordedAt": datetime.now(timezone.utc).isoformat(),
              "leaveInstalled": False, "inferenceAssessed": False}
    attempted, installed, failure = False, False, None
    cleanup = {"removedPackages": [], "errors": []}
    try:
        profile = _verify_model(model_file, model_sha256)
        report["model"] = profile
        adb = adb or base._find_adb()
        if base._adb(invoke, adb, serial, ["get-state"], "The selected device is unavailable or unauthorized").stdout.strip() != "device":
            raise RunnerError("The selected device is unavailable or unauthorized")
        abi = base._adb(invoke, adb, serial, ["shell", "getprop", "ro.product.cpu.abilist"], "Could not check the selected device ABI")
        if "arm64-v8a" not in abi.stdout.strip().split(","):
            raise RunnerError("The vision experiment requires an ARM64 device")
        base._require_test_device_ready(invoke, adb, serial)
        if base._present(invoke, adb, serial, PACKAGE):
            raise RunnerError("A vision experiment already exists; it was left untouched")
        if not skip_build:
            command = [str(Path(root) / "gradlew"), "-p", str(root), ":experiment-vision-android:assembleDebug",
                       "--console=plain", "--no-daemon", "--no-parallel", "--max-workers=2"]
            if (build_runner or base._build)(command, timeout_seconds=1200):
                raise RunnerError("The vision APK build failed or exceeded its deadline")
        apk = base._apk_output(Path(root) / "validation/multimodal/android/build/outputs/apk/debug", PACKAGE, "debug")
        report["apk"] = _inspect_apk(invoke, aapt or base._find_aapt(adb), apk)
        report["deviceStorage"] = _require_device_space(invoke, adb, serial, profile["modelSizeBytes"], apk.stat().st_size)
        if base._present(invoke, adb, serial, PACKAGE):
            raise RunnerError("A vision experiment appeared before installation; it was left untouched")
        attempted = True
        installed_result = base._adb(invoke, adb, serial, ["install", "-t", str(apk)],
                                     "Could not install the vision experiment", timeout=180, check=False)
        if "INSTALL_FAILED_ALREADY_EXISTS" in installed_result.stdout + installed_result.stderr:
            attempted = False
            raise RunnerError("A competing vision installation appeared; it was left untouched")
        if installed_result.returncode or re.search(r"(?m)^Success\s*$", installed_result.stdout) is None:
            raise RunnerError("Could not confirm the vision experiment installation")
        installed = True
        base._require_test_device_ready(invoke, adb, serial)
        base._adb(invoke, adb, serial, ["shell", "run-as", PACKAGE, "mkdir", "-p", DEVICE_ROOT],
                  "Could not prepare private vision model storage")
        with _source(model_file, profile["modelSizeBytes"]) as source:
            _transfer(invoke, adb, serial, source, "model.litertlm", profile["modelSizeBytes"], model_sha256)
        # Publish the profile last; the app never loads a partially staged model.
        raw_profile = (json.dumps(profile, sort_keys=True) + "\n").encode("utf-8")
        with tempfile.TemporaryFile() as source:
            source.write(raw_profile)
            source.seek(0)
            _transfer(invoke, adb, serial, source, "model.json", len(raw_profile), hashlib.sha256(raw_profile).hexdigest())
        base._require_test_device_ready(invoke, adb, serial)
        launched = base._adb(invoke, adb, serial, ["shell", "am", "start", "-W", "-n", ACTIVITY],
                            "Could not launch the vision experiment", timeout=60)
        if re.search(r"(?m)^Status:\s*ok\s*$", launched.stdout) is None:
            raise RunnerError("Could not confirm the vision experiment launch")
    except BaseException as caught:
        failure = caught
    finally:
        if failure is not None and attempted and not installed:
            try:
                if base._present(invoke, adb, serial, PACKAGE):
                    cleanup["errors"].append("unconfirmed-ownership:" + PACKAGE)
            except BaseException:
                cleanup["errors"].append("install-state:" + PACKAGE)
        if failure is not None and installed:
            _remove_owned(invoke, adb, serial, cleanup)
        report.update(status="passed" if failure is None else "failed", leaveInstalled=failure is None and installed, cleanup=cleanup)
        if failure is not None:
            report["failure"] = base._install_failure_message(failure, "Vision experiment installation was interrupted or could not complete", cleanup["errors"])
        try:
            (destination / "report.json").write_text(json.dumps(report, indent=2, allow_nan=False) + "\n", encoding="utf-8")
        except OSError:
            if installed and failure is None:
                _remove_owned(invoke, adb, serial, cleanup)
            failure = failure or RunnerError("Could not save the vision installation receipt")
    if failure is not None:
        if isinstance(failure, (KeyboardInterrupt, base._Interrupted)):
            raise failure
        error = RunnerError(report.get("failure", "Could not install the vision experiment"))
        error.report_path = destination / "report.json"
        raise error from None
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--model-file", required=True, type=Path)
    parser.add_argument("--model-sha256", required=True)
    parser.add_argument("--output", required=True, type=Path)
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
        run(args.serial, args.model_file, args.model_sha256, args.output, args.skip_build, adb=args.adb, aapt=args.aapt)
        print("Vision experiment installed with verified local weights; model inference remains unassessed")
        return 0
    except RunnerError as failure:
        print(str(failure), file=sys.stderr)
        return 1
    except (KeyboardInterrupt, base._Interrupted):
        print("Vision installation interrupted; confirmed owned-install cleanup was attempted", file=sys.stderr)
        return 130
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


if __name__ == "__main__":
    raise SystemExit(main())
