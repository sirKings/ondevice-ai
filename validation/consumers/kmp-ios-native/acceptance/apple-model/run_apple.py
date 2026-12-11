#!/usr/bin/env python3
"""Require real Apple-model generation using the copied staged consumer and one owned simulator."""

from __future__ import annotations

import argparse
from collections import Counter
import datetime
import hashlib
import json
import os
import plistlib
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import time


RUNTIMES = ("com.apple.CoreSimulator.SimRuntime.iOS-27-0", "com.apple.CoreSimulator.SimRuntime.iOS-27-2")
MARKERS = (
    "KMP_IOS_NATIVE_CONSUMER_PASS", "APPLE_MODEL_READY_PASS", "APPLE_MODEL_STREAM_PASS",
    "APPLE_MODEL_REUSE_PASS", "APPLE_MODEL_NATIVE_JSON_PASS", "APPLE_MODEL_SHUTDOWN_PASS",
    "KMP_IOS_APPLE_MODEL_CONSUMER_PASS",
)
AVAILABILITIES = {"AVAILABLE", "UNSUPPORTED_DEVICE", "NOT_READY", "NOT_ENABLED", "MISSING_ENTITLEMENT", "QUOTA_EXHAUSTED"}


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
    require(plan.get("appleModelAcceptance") is True and plan.get("trainedLiteRtAcceptance") is False
            and len(plan["files"]) == 15, "Select only the strict Apple-model profile")
    result = []
    for row in plan["files"]:
        relative = Path(row["path"])
        require(not relative.is_absolute() and ".." not in relative.parts, "Unsafe consumer input path")
        path = root / relative
        require(stat.S_ISREG(path.lstat().st_mode) and path.stat().st_size == row["sizeBytes"]
                and sha256(path) == row["sha256"], "A declared consumer input changed")
        result.append({key: row[key] for key in ("path", "sizeBytes", "sha256")})
    expected_names = {row["path"] for row in result} | {"consumer-inputs.json"}
    require(len(expected_names) == 16, "Duplicate consumer inputs")
    observed_names = set()
    for parent, directories, leaves in os.walk(root, followlinks=False):
        relative = Path(parent).relative_to(root)
        directories[:] = [name for name in directories if relative.parts or name not in {"build", ".gradle", ".kotlin"}]
        for name in [*directories, *leaves]:
            require(not (Path(parent) / name).is_symlink(), "Consumer inputs must not use symlinks")
        observed_names.update((relative / name).as_posix() for name in leaves)
    require(observed_names == expected_names, "Unexpected consumer input")
    return result


def records(text: str, prefix: str) -> list[dict[str, object]]:
    rows = []
    for line in text.splitlines():
        if line.startswith(prefix + " "):
            require(len(line) <= 4096 and len(rows) < 64, "Apple diagnostic record bounds exceeded")
            value = json.loads(line[len(prefix) + 1:])
            require(isinstance(value, dict), "Invalid Apple diagnostic record")
            rows.append(value)
    return rows


def assess(text: str) -> dict[str, object]:
    transitions = records(text, "APPLE_NATIVE_STATUS")
    require(transitions, "No typed native Apple status was recorded")
    previous_time = -1
    for index, row in enumerate(transitions, 1):
        require(set(row) == {"probe", "elapsedMillis", "availability", "contextWindowTokens"}
                and type(row["probe"]) is int and row["probe"] == index
                and type(row["elapsedMillis"]) is int and previous_time <= row["elapsedMillis"] <= 60_000
                and row["availability"] in AVAILABILITIES
                and type(row["contextWindowTokens"]) is int and 0 < row["contextWindowTokens"] <= 2_147_483_647,
                "Invalid typed native Apple status")
        previous_time = row["elapsedMillis"]
    observed = Counter(line for line in text.splitlines() if line in MARKERS)
    # A terminal unavailable reason never becomes a skip or simulated success.
    ready = transitions[-1]["availability"] == "AVAILABLE" and all(row["availability"] == "NOT_READY" for row in transitions[:-1])
    output = {"nativeTransitions": transitions, "markers": list(observed.elements()), "ready": ready,
              "readyContextWindowTokens": transitions[-1]["contextWindowTokens"] if ready else None, "outputCounts": {}}
    output["failures"] = [dict(zip(("phase", "type", "reason"), match.groups())) for line in text.splitlines()
                          if (match := re.fullmatch(r"APPLE_MODEL_FAILURE phase=([a-z_]+) type=([A-Za-z0-9_]+) reason=([A-Z_]+)", line))]
    valid = (ready and observed == Counter(MARKERS) and not output["failures"]
             and not any(line.startswith("APPLE_MODEL_FAILURE") for line in text.splitlines())
             and "KMP_IOS_APPLE_MODEL_CONSUMER_FAIL" not in text.splitlines())
    for prefix, required in (("APPLE_MODEL_STREAM", {"attempts", "updates", "characters"}),
                             ("APPLE_MODEL_REUSE", {"characters"}), ("APPLE_MODEL_NATIVE_JSON", {"characters"})):
        rows = records(text, prefix)
        if len(rows) != 1:
            valid = False
            continue
        row = rows[0]
        expected = required | {"providerId", "location"}
        if set(row) != expected or row["providerId"] != "apple-on-device" or row["location"] != "ON_DEVICE" or any(
                type(row[key]) is not int or row[key] <= 0 or row[key] > 262_144 for key in required):
            valid = False
        if "attempts" in row and row["attempts"] != 1:
            valid = False
        output["outputCounts"][prefix] = row
    output["passed"] = valid
    return output


BUNDLE_ID = "dev.ondevice.ai.validation.applemodel"
APP_NAME = "AppleModelConsumer"
TARGETS = {"iosArm64": ("iphoneos", "arm64-apple-ios17.0"),
           "iosSimulatorArm64": ("iphonesimulator", "arm64-apple-ios17.0-simulator")}


def inventory(directory: Path) -> list[dict[str, object]]:
    rows = []
    for path in sorted(directory.rglob("*")):
        require(not path.is_symlink(), "Application bundles must not contain symlinks")
        if path.is_file():
            rows.append({"path": path.relative_to(directory).as_posix(), "sizeBytes": path.stat().st_size,
                         "sha256": sha256(path)})
    require(rows and len(rows) <= 64, "Application inventory bounds exceeded")
    return rows


def build_app(root: Path, expected_plan: str, target: str) -> None:
    """Link an ordinary UIKit app; only the app's own framework is embedded."""
    inputs = checked_inputs(root, expected_plan)
    require(target in TARGETS, "Select an ARM64 iOS target")
    framework = root / f"build/bin/{target}/debugFramework/ConsumerCore.framework"
    require(framework.is_dir(), "Build the owned ConsumerCore framework first")
    original = inventory(framework)
    output = root / "build/ios-app" / target
    output.mkdir(parents=True, exist_ok=False)
    app = output / (APP_NAME + ".app")
    app.mkdir()
    source_info = root / "ios-app/Info.plist"
    info = plistlib.loads(source_info.read_bytes())
    require(info.get("CFBundleIdentifier") == BUNDLE_ID and info.get("CFBundleExecutable") == APP_NAME
            and info.get("CFBundlePackageType") == "APPL" and "UIApplicationSceneManifest" in info,
            "Unexpected application identity or lifecycle")
    shutil.copy2(source_info, app / "Info.plist")
    shutil.copy2(root / "assets/tokens.onnx", app / "tokens.onnx")
    embedded = app / "Frameworks/ConsumerCore.framework"
    embedded.parent.mkdir()
    shutil.copytree(framework, embedded)
    sdk_name, triple = TARGETS[target]
    sdk = subprocess.check_output(["xcrun", "--sdk", sdk_name, "--show-sdk-path"], text=True, timeout=40).strip()
    command = ["xcrun", "--sdk", sdk_name, "swiftc", "-parse-as-library", "-target", triple,
               "-sdk", sdk, "-F", str(framework.parent), "-framework", "ConsumerCore", "-framework", "UIKit",
               "-Xlinker", "-rpath", "-Xlinker", "@executable_path/Frameworks",
               str(root / "swift/main.swift"), "-o", str(app / APP_NAME)]
    with (output / "build.log").open("xb") as log:
        subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=180)
        # Normal embed signing. This never uses an identity, keychain, or team.
        for bundle in (embedded, app):
            subprocess.run(["/usr/bin/codesign", "--force", "--sign", "-", "--timestamp=none", str(bundle)],
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=40)
        subprocess.run(["/usr/bin/codesign", "--verify", "--deep", "--strict", str(app)],
                       stdout=log, stderr=subprocess.STDOUT, check=True, timeout=40)
    require(inventory(framework) == original, "Original ConsumerCore changed during embed signing")
    require(checked_inputs(root, expected_plan) == inputs, "Application inputs changed during linking")
    provenance = {"schemaVersion": 1, "kind": "ordinary-uikit-consumer-app", "target": target,
                  "planSha256": expected_plan, "bundleIdentifier": BUNDLE_ID,
                  "signing": "local-ad-hoc-no-identity", "frameworkOriginal": original,
                  "frameworkEmbedded": inventory(embedded), "appFiles": inventory(app),
                  "command": command, "inputHashes": inputs}
    (output / "app-provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
    print(json.dumps({"status": "APP_LINK_PASS", "target": target, "app": str(app)}), flush=True)


def checked_app(root: Path, expected_plan: str) -> tuple[Path, dict[str, object]]:
    output = root / "build/ios-app/iosSimulatorArm64"
    app = output / (APP_NAME + ".app")
    proof = json.loads((output / "app-provenance.json").read_bytes())
    require(proof.get("kind") == "ordinary-uikit-consumer-app" and proof.get("planSha256") == expected_plan
            and proof.get("target") == "iosSimulatorArm64" and proof.get("bundleIdentifier") == BUNDLE_ID,
            "Application provenance mismatch")
    require(inventory(app) == proof["appFiles"], "A packaged application input changed")
    info = plistlib.loads((app / "Info.plist").read_bytes())
    require(info["CFBundleIdentifier"] == BUNDLE_ID and info["CFBundleExecutable"] == APP_NAME
            and (app / "Info.plist").read_bytes() == (root / "ios-app/Info.plist").read_bytes(),
            "Application metadata changed")
    require(sorted(path.name for path in (app / "Frameworks").iterdir()) == ["ConsumerCore.framework"]
            and sha256(app / "tokens.onnx") == sha256(root / "assets/tokens.onnx"),
            "Application resources or embedded framework ownership changed")
    framework = root / "build/bin/iosSimulatorArm64/debugFramework/ConsumerCore.framework"
    require(inventory(framework) == proof["frameworkOriginal"], "Original ConsumerCore changed")
    return app, proof


class RunnerInterrupted(Exception):
    pass


def run(root: Path, expected_plan: str, runtime: str, name: str) -> int:
    require(runtime in RUNTIMES and re.fullmatch(r"[a-z0-9-]{1,40}", name) is not None,
            "Select the explicit 27.0 or 27.2 runtime and a new evidence name")
    inputs_before = checked_inputs(root, expected_plan)
    require(shutil.disk_usage(root).free >= 4 * 1024**3, "Keep 4 GiB free for this validation run")
    app, app_proof = checked_app(root, expected_plan)
    output = root / "build/acceptance"
    output.mkdir(parents=True, exist_ok=True)
    report_path, boot_path, log_path = (output / (name + suffix) for suffix in (".json", "-boot.log", ".log"))
    require(not any(path.exists() for path in (report_path, boot_path, log_path)), "Evidence outputs must be new")
    report = {"schemaVersion": 2, "kind": "strict-staged-kmp-ios-apple-model-acceptance", "status": "running",
              "hostKind": "ordinary-uikit-application", "bundleIdentifier": BUNDLE_ID,
              "startedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(), "planSha256": expected_plan,
              "runtime": runtime, "bootTimeoutSeconds": 300, "processTimeoutSeconds": 300,
              "readinessTimeoutMillis": 30_000, "retryDelayMillis": 500, "retryOnly": "NOT_READY",
              "providerId": "apple-on-device", "location": "ON_DEVICE", "cloudFallback": False,
              "appProvenance": app_proof, "inputHashesBefore": inputs_before, "phase": "boot", "cleanup": {}}
    report_path.write_text(json.dumps(report, indent=2) + "\n")
    uid = None
    started = time.monotonic()
    previous_handlers = {sig: signal.getsignal(sig) for sig in (signal.SIGTERM, signal.SIGHUP, signal.SIGINT)}

    def interrupted(signum, _frame):
        report["interruptedSignal"] = signum
        raise RunnerInterrupted()

    for sig in previous_handlers:
        signal.signal(sig, interrupted)
    try:
        created = subprocess.check_output(["xcrun", "simctl", "create", "OnDeviceAI-" + name,
                                           "com.apple.CoreSimulator.SimDeviceType.iPhone-17", runtime], text=True, timeout=40).strip()
        require(re.fullmatch(r"[0-9A-F-]{36}", created) is not None, "Unexpected owned simulator identifier")
        uid = created
        report["simulatorUuid"] = uid
        report_path.write_text(json.dumps(report, indent=2) + "\n")
        print(json.dumps({"phase": "booting_owned_simulator", "uuid": uid}), flush=True)
        with boot_path.open("xb") as log:
            subprocess.run(["xcrun", "simctl", "boot", uid], stdout=log, stderr=subprocess.STDOUT, check=True, timeout=40)
            subprocess.run(["xcrun", "simctl", "bootstatus", uid, "-b"], stdout=log, stderr=subprocess.STDOUT, check=True, timeout=300)
            subprocess.run(["xcrun", "simctl", "install", uid, str(app)],
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=60)
        report["phase"] = "strict_apple_model"
        print(json.dumps({"phase": "requiring_real_local_apple_generation_in_uikit_app"}), flush=True)
        with log_path.open("xb") as log:
            result = subprocess.run(["xcrun", "simctl", "launch", "--console", uid, BUNDLE_ID],
                                    stdout=log, stderr=subprocess.STDOUT, timeout=300)
        report["processExit"] = result.returncode
        report["assessment"] = assess(log_path.read_text(errors="replace"))
        report["inputHashesAfter"] = checked_inputs(root, expected_plan)
        require(checked_app(root, expected_plan)[1] == app_proof, "Application changed during acceptance")
        report["status"] = "PASS" if result.returncode == 0 and report["assessment"]["passed"] else "FAIL"
    except (Exception, KeyboardInterrupt) as error:
        report["status"] = "FAIL"
        report["errorClass"] = type(error).__name__
    finally:
        # Once cleanup starts, repeated termination requests cannot interrupt it.
        for sig in previous_handlers:
            signal.signal(sig, signal.SIG_IGN)
        try:
            if uid is not None:
                for operation in ("shutdown", "delete"):
                    try:
                        result = subprocess.run(["xcrun", "simctl", operation, uid], capture_output=True, timeout=40)
                        report["cleanup"][operation + "Exit"] = result.returncode
                    except Exception as error:
                        report["cleanup"][operation + "ErrorClass"] = type(error).__name__
                try:
                    devices = json.loads(subprocess.check_output(["xcrun", "simctl", "list", "devices", "--json"],
                                                                text=True, timeout=40))
                    report["cleanup"]["confirmedAbsent"] = not any(
                        row.get("udid") == uid for rows in devices["devices"].values() for row in rows)
                except Exception as error:
                    report["cleanup"]["absenceErrorClass"] = type(error).__name__
            if report["cleanup"] != {"shutdownExit": 0, "deleteExit": 0, "confirmedAbsent": True}:
                report["status"] = "FAIL"
            report["elapsedSeconds"] = round(time.monotonic() - started, 3)
            report["finishedAt"] = datetime.datetime.now(datetime.timezone.utc).isoformat()
            report["evidence"] = [{"path": path.name, "sizeBytes": path.stat().st_size, "sha256": sha256(path)}
                                  for path in (boot_path, log_path) if path.is_file()]
            report_path.write_text(json.dumps(report, indent=2) + "\n")
            print(json.dumps({"status": report["status"], "report": str(report_path), "cleanup": report["cleanup"],
                              "assessment": report.get("assessment"), "elapsedSeconds": report["elapsedSeconds"]}), flush=True)
        finally:
            for sig, handler in previous_handlers.items():
                signal.signal(sig, handler)
    return 0 if report["status"] == "PASS" else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-plan-sha256", required=True)
    parser.add_argument("--runtime", choices=RUNTIMES, default=RUNTIMES[0])
    parser.add_argument("--name", default="apple-model-run-01")
    parser.add_argument("--build-app", choices=TARGETS)
    args = parser.parse_args()
    root = Path(__file__).resolve().parent
    if args.build_app:
        build_app(root, args.expected_plan_sha256, args.build_app)
        return 0
    return run(root, args.expected_plan_sha256, args.runtime, args.name)


if __name__ == "__main__":
    raise SystemExit(main())
