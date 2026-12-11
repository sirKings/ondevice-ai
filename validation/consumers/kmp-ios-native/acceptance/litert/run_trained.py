#!/usr/bin/env python3
"""Run the copied, already-built trained-model consumer on one disposable simulator."""

from __future__ import annotations

import argparse
from collections import Counter
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil
import stat
import subprocess
import time


MARKERS = (
    "KMP_IOS_NATIVE_CONSUMER_PASS", "TRAINED_QWEN_SIZE_PASS", "TRAINED_LITERT_OWNED_CACHE_PASS",
    "TRAINED_LITERT_NORMAL_PASS", "TRAINED_LITERT_NATIVE_JSON_PASS",
    "TRAINED_LITERT_CANCEL_DRAIN_ONNX_PASS", "TRAINED_LITERT_RELOAD_PASS",
    "TRAINED_LITERT_OWNED_CACHE_CLEANUP_PASS", "KMP_IOS_TRAINED_LITERT_ONNX_PASS",
)


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def sha256(path: Path) -> str:
    result = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            result.update(chunk)
    return result.hexdigest()


def checked_inputs(root: Path, expected: str) -> list[dict[str, object]]:
    plan_path = root / "consumer-inputs.json"
    require(re.fullmatch(r"[0-9a-f]{64}", expected) is not None and sha256(plan_path) == expected,
            "Consumer plan checksum mismatch")
    plan = json.loads(plan_path.read_bytes())
    require(plan.get("trainedLiteRtAcceptance") is True and len(plan["files"]) == 15, "Select the prepared trained-model profile")
    result = []
    for row in plan["files"]:
        relative = Path(row["path"])
        require(not relative.is_absolute() and ".." not in relative.parts, "Unsafe consumer input path")
        path = root / relative
        require(stat.S_ISREG(path.lstat().st_mode) and path.stat().st_size == row["sizeBytes"] and
                sha256(path) == row["sha256"], "A declared consumer input changed")
        result.append({key: row[key] for key in ("path", "sizeBytes", "sha256")})
    return result


def checked_model(path: Path, pin: dict[str, object]) -> dict[str, object]:
    before = path.lstat()
    require(stat.S_ISREG(before.st_mode) and before.st_size == pin["sizeBytes"], "External model size/type differs from its lock")
    checksum = sha256(path)
    after = path.lstat()
    require(checksum == pin["sha256"] and (before.st_size, before.st_mtime_ns, before.st_ino) ==
            (after.st_size, after.st_mtime_ns, after.st_ino), "External model checksum changed or differs from its lock")
    return {"sizeBytes": before.st_size, "sha256": checksum}


def adjacent_caches(model: Path) -> dict[str, object]:
    return {path.name: {"sizeBytes": path.lstat().st_size, "modifiedNs": path.lstat().st_mtime_ns}
            for path in sorted(model.parent.glob(model.name + "*.xnnpack_cache"))}


def markers_pass(text: str) -> bool:
    observed = Counter(line for line in text.splitlines() if line in MARKERS)
    return observed == Counter(MARKERS)


def run(root: Path, model: Path, expected_plan: str, runtime: str, name: str) -> int:
    require(re.fullmatch(r"[a-z0-9-]{1,40}", name) is not None, "Use a short lowercase evidence name")
    require(re.fullmatch(r"com\.apple\.CoreSimulator\.SimRuntime\.iOS-[A-Za-z0-9.-]{1,40}", runtime) is not None,
            "Select an installed iOS simulator runtime identifier")
    inputs_before = checked_inputs(root, expected_plan)
    lock = json.loads((root / "assets/qwen2.5-1.5b-int8.lock.json").read_bytes())
    require(lock["id"] == "qwen2.5-1.5b-int8", "Unexpected model lock")
    pin = next(row for row in lock["assets"] if row["role"] == "model")
    model_before = checked_model(model, pin)
    adjacent_before = adjacent_caches(model)
    require(shutil.disk_usage(root).free >= 6 * 1024**3, "Keep at least 6 GiB free for this validation run")
    executable = root / "build/ConsumerApp-iosSimulatorArm64"
    require(executable.is_file(), "Link the ordinary Swift simulator executable first")
    output = root / "build/acceptance"
    output.mkdir(parents=True, exist_ok=True)
    report_path, boot_path, log_path = (output / (name + suffix) for suffix in (".json", "-boot.log", ".log"))
    require(not any(path.exists() for path in (report_path, boot_path, log_path)), "Evidence outputs must be new")
    report = {"schemaVersion": 1, "kind": "independent-staged-kmp-ios-owned-cache-acceptance", "status": "running",
              "startedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(), "planSha256": expected_plan,
              "runtime": runtime, "bootTimeoutSeconds": 300, "processTimeoutSeconds": 660,
              "modelBefore": model_before, "inputHashesBefore": inputs_before, "phase": "boot", "cleanup": {}}
    report_path.write_text(json.dumps(report, indent=2) + "\n")
    uid = None
    started = time.monotonic()
    try:
        created = subprocess.check_output(["xcrun", "simctl", "create", "OnDeviceAI-" + name,
                                           "com.apple.CoreSimulator.SimDeviceType.iPhone-16-Pro", runtime], text=True, timeout=40).strip()
        require(re.fullmatch(r"[0-9A-F-]{36}", created) is not None, "Unexpected owned simulator identifier")
        uid = created
        report["simulatorUuid"] = uid
        report_path.write_text(json.dumps(report, indent=2) + "\n")
        print(json.dumps({"phase": "booting_owned_simulator", "uuid": uid}), flush=True)
        with boot_path.open("xb") as log:
            subprocess.run(["xcrun", "simctl", "boot", uid], stdout=log, stderr=subprocess.STDOUT, check=True, timeout=40)
            subprocess.run(["xcrun", "simctl", "bootstatus", uid, "-b"], stdout=log, stderr=subprocess.STDOUT, check=True, timeout=300)
        report["phase"] = "app"
        print(json.dumps({"phase": "running_baseline_trained_model_and_owned_cache_checks"}), flush=True)
        with log_path.open("xb") as log:
            result = subprocess.run(["xcrun", "simctl", "spawn", uid, str(executable), str(root / "assets/tokens.onnx"), str(model)],
                                    stdout=log, stderr=subprocess.STDOUT, timeout=660)
        report["processExit"] = result.returncode
        text = log_path.read_text(errors="replace")
        report["markers"] = [line for line in text.splitlines() if line in MARKERS]
        report["modelAfter"] = checked_model(model, pin)
        report["inputHashesAfter"] = checked_inputs(root, expected_plan)
        report["adjacentCachesUnchanged"] = adjacent_caches(model) == adjacent_before
        report["status"] = "PASS" if result.returncode == 0 and markers_pass(text) and report["adjacentCachesUnchanged"] else "FAIL"
    except Exception as error:
        report["status"] = "FAIL"
        report["errorClass"] = type(error).__name__
    finally:
        if uid is not None:
            for operation in ("shutdown", "delete"):
                try:
                    result = subprocess.run(["xcrun", "simctl", operation, uid], capture_output=True, timeout=40)
                    report["cleanup"][operation + "Exit"] = result.returncode
                except Exception as error:
                    report["cleanup"][operation + "ErrorClass"] = type(error).__name__
        if report["cleanup"] != {"shutdownExit": 0, "deleteExit": 0}:
            report["status"] = "FAIL"
        report["elapsedSeconds"] = round(time.monotonic() - started, 3)
        report["finishedAt"] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        report["evidence"] = [{"path": path.name, "sizeBytes": path.stat().st_size, "sha256": sha256(path)}
                              for path in (boot_path, log_path) if path.is_file()]
        report_path.write_text(json.dumps(report, indent=2) + "\n")
        print(json.dumps({"status": report["status"], "report": str(report_path), "cleanup": report["cleanup"],
                          "markers": report.get("markers", []), "elapsedSeconds": report["elapsedSeconds"]}), flush=True)
    return 0 if report["status"] == "PASS" else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--expected-plan-sha256", required=True)
    parser.add_argument("--runtime", default="com.apple.CoreSimulator.SimRuntime.iOS-27-2")
    parser.add_argument("--name", default="trained-cache-run-01")
    args = parser.parse_args()
    return run(Path(__file__).resolve().parent, args.model.absolute(), args.expected_plan_sha256, args.runtime, args.name)


if __name__ == "__main__":
    raise SystemExit(main())
