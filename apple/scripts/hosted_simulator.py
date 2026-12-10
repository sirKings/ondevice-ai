#!/usr/bin/env python3
"""Isolate or probe CoreSimulator only on an ephemeral GitHub-hosted macOS runner."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import uuid


SCRIPTS = Path(__file__).resolve().parent
HOST_ENVIRONMENT = {"GITHUB_ACTIONS": "true", "RUNNER_ENVIRONMENT": "github-hosted", "RUNNER_OS": "macOS"}
DEVICE_STATES = {"Shutdown", "Booted", "Booting", "Shutting Down"}
MAX_JSON_BYTES = 4 * 1024 * 1024


class HealthError(Exception):
    def __init__(self, phase, exit_code=2):
        self.phase = phase
        self.exit_code = exit_code if type(exit_code) is int and 0 < exit_code < 256 else 2
        super().__init__(phase)


def require_hosted():
    if sys.platform != "darwin" or any(os.environ.get(key) != value for key, value in HOST_ENVIRONMENT.items()):
        raise HealthError("github-hosted-macos-required")


def command(arguments, seconds):
    require_hosted()
    # A service descendant must not hold a stdout pipe open after the bounded
    # wrapper exits. Capture to an unnamed temporary file, then read a fixed bound.
    with tempfile.TemporaryFile() as output:
        result = subprocess.run([sys.executable, str(SCRIPTS / "run_with_timeout.py"),
                                 "--timeout-seconds", str(seconds), "--", *arguments],
                                stdout=output, stderr=subprocess.DEVNULL, check=False)
        if result.returncode != 0:
            return subprocess.CompletedProcess(result.args, result.returncode, "")
        output.seek(0)
        raw = output.read(MAX_JSON_BYTES + 1)
        if len(raw) > MAX_JSON_BYTES:
            raise HealthError("command-output-too-large")
        return subprocess.CompletedProcess(result.args, result.returncode, raw.decode("utf-8"))


def invoke(runner, arguments, seconds, phase):
    # Recheck before every command, including global isolation and owned cleanup.
    require_hosted()
    try:
        result = runner(arguments, seconds)
    except (OSError, subprocess.SubprocessError, UnicodeError):
        raise HealthError(phase) from None
    if type(result.returncode) is not int or result.returncode != 0:
        raise HealthError(phase, result.returncode)
    if not isinstance(result.stdout, str):
        raise HealthError(phase)
    return result.stdout


def document(raw, phase):
    try:
        if len(raw.encode("utf-8")) > MAX_JSON_BYTES:
            raise ValueError()
        value = json.loads(raw)
        if not isinstance(value, dict):
            raise ValueError()
        return value
    except (ValueError, TypeError, UnicodeError):
        raise HealthError(phase) from None


def canonical_uuid(value, phase):
    try:
        if not isinstance(value, str) or str(uuid.UUID(value)) != value.lower():
            raise ValueError()
        return value
    except (ValueError, AttributeError):
        raise HealthError(phase) from None


def isolate(runner):
    invoke(runner, ["xcrun", "simctl", "shutdown", "all"], 60, "shutdown-all")
    runtimes = document(invoke(runner, ["xcrun", "simctl", "list", "runtimes", "--json"],
                               15, "runtime-inventory"), "invalid-runtime-inventory").get("runtimes")
    if not isinstance(runtimes, list) or any(not isinstance(row, dict)
            or not isinstance(row.get("identifier"), str) or not row["identifier"]
            or type(row.get("isAvailable")) is not bool for row in runtimes):
        raise HealthError("invalid-runtime-inventory")
    devices = document(invoke(runner, ["xcrun", "simctl", "list", "devices", "--json"],
                              15, "device-inventory"), "invalid-device-inventory").get("devices")
    if not isinstance(devices, dict):
        raise HealthError("invalid-device-inventory")
    counts = dict.fromkeys(sorted(DEVICE_STATES), 0)
    for runtime, rows in devices.items():
        if not isinstance(runtime, str) or not runtime or not isinstance(rows, list):
            raise HealthError("invalid-device-inventory")
        for row in rows:
            if (not isinstance(row, dict) or not isinstance(row.get("state"), str)
                    or row["state"] not in DEVICE_STATES):
                raise HealthError("invalid-device-inventory")
            canonical_uuid(row.get("udid"), "invalid-device-inventory")
            counts[row["state"]] += 1
    return {"runtimeCount": len(runtimes), "availableRuntimeCount": sum(row["isAvailable"] for row in runtimes),
            "deviceCount": sum(counts.values()), "deviceStateCounts": counts}


def run(mode, runner=None):
    runner = command if runner is None else runner
    report = {"schemaVersion": 1, "kind": "github-hosted-simulator-health", "mode": mode,
              "hostedRunnerVerified": False, "status": "failed", "phase": "not-started",
              "exitCode": 2, "ownedDeviceCreated": False, "ownedDeviceBootReady": False,
              "cleanup": []}
    owned = failure = None
    try:
        require_hosted()
        report["hostedRunnerVerified"] = True
        if mode not in {"isolate", "probe"}:
            raise HealthError("invalid-mode")
        report["inventory"] = isolate(runner)
        if report["inventory"]["availableRuntimeCount"] == 0:
            raise HealthError("no-available-runtimes")
        counts = report["inventory"]["deviceStateCounts"]
        if counts["Booted"] or counts["Booting"] or counts["Shutting Down"]:
            raise HealthError("isolation-left-running-devices")
        if mode == "probe":
            selected = document(invoke(runner, [sys.executable, str(SCRIPTS / "select_simulator.py")],
                                       60, "selection"), "invalid-selection")
            runtime, device = selected.get("runtimeIdentifier"), selected.get("deviceTypeIdentifier")
            if (not isinstance(runtime, str)
                    or re.fullmatch(r"com\.apple\.CoreSimulator\.SimRuntime\.[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*", runtime) is None
                    or not isinstance(device, str)
                    or re.fullmatch(r"com\.apple\.CoreSimulator\.SimDeviceType\.[A-Za-z0-9]+(?:-[A-Za-z0-9]+)*", device) is None):
                raise HealthError("invalid-selection")
            created = invoke(runner, ["xcrun", "simctl", "create", "OnDeviceAI Hosted Simulator Probe", device, runtime],
                             60, "create")
            owned = canonical_uuid(created.strip(), "invalid-created-uuid")
            report["ownedDeviceCreated"] = True
            invoke(runner, ["xcrun", "simctl", "boot", owned], 60, "boot")
            invoke(runner, ["xcrun", "simctl", "bootstatus", owned, "-b"], 180, "bootstatus")
            report["ownedDeviceBootReady"] = True
    except HealthError as error:
        failure = error
    finally:
        if owned is not None:
            # A cold hosted simulator can finish booting yet take over 30 seconds
            # to shut down. Keep both cleanup operations mandatory and bounded.
            for phase, seconds in (("shutdown", 90), ("delete", 30)):
                try:
                    invoke(runner, ["xcrun", "simctl", phase, owned], seconds, phase)
                    report["cleanup"].append({"phase": phase, "exitCode": 0})
                except HealthError as error:
                    report["cleanup"].append({"phase": phase, "exitCode": error.exit_code})
                    if failure is None:
                        failure = error
    report.update(status="passed" if failure is None else "failed",
                  phase="complete" if failure is None else failure.phase,
                  exitCode=0 if failure is None else failure.exit_code)
    return report


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("isolate", "probe"))
    args = parser.parse_args(argv)
    report = run(args.mode)
    print(json.dumps(report, sort_keys=True))
    return report["exitCode"]


if __name__ == "__main__":
    sys.exit(main())
