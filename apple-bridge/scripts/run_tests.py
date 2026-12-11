#!/usr/bin/env python3
"""Prepare a source-bound, ignored Swift test package; never copy parser source into Git."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import tempfile
import time


REPO = Path(__file__).resolve().parents[2]
BRIDGE = REPO / "apple-bridge"
CANONICAL = REPO / "apple/Sources/OnDeviceAIConstraints/ConstraintSchema.swift"
READINESS = REPO / "apple/Sources/OnDeviceAIConstraints/AppleModelReadiness.swift"
READINESS_TESTS = REPO / "apple/Tests/OnDeviceAIAppleTests/AppleModelReadinessTests.swift"


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, help="New ignored directory below apple-bridge/build")
    args = parser.parse_args()
    build = BRIDGE / "build"
    build.mkdir(exist_ok=True)
    if args.output:
        output = args.output.resolve()
        if not output.is_relative_to(build.resolve()):
            parser.error("output must be below apple-bridge/build")
        output.mkdir(parents=True, exist_ok=False)
    else:
        output = Path(tempfile.mkdtemp(prefix="prepared-tests-", dir=build))

    plan = {
        "Package.swift": BRIDGE / "Package.swift.template",
        "Header.c": BRIDGE / "Header.c",
        "Sources/ConstraintSchema.swift": CANONICAL,
        "Sources/AppleModelReadiness.swift": READINESS,
        "Tests/AppleModelReadinessTests.swift": READINESS_TESTS,
    }
    for source in sorted((BRIDGE / "Sources").glob("*.swift")):
        plan[f"Sources/{source.name}"] = source
    for source in sorted((BRIDGE / "Tests").glob("*.swift")):
        plan[f"Tests/{source.name}"] = source
    for source in sorted((BRIDGE / "include").iterdir()):
        if source.is_file():
            plan[f"include/{source.name}"] = source
    records = []
    for relative, source in sorted(plan.items()):
        data = source.read_bytes()
        destination = output / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_bytes(data)
        records.append({"source": source.relative_to(REPO).as_posix(), "copy": relative,
                        "sizeBytes": len(data), "sha256": digest(data)})
    receipt = {"schemaVersion": 1, "canonicalSchemaSource": CANONICAL.relative_to(REPO).as_posix(),
               "canonicalReadinessSource": READINESS.relative_to(REPO).as_posix(),
               "compilerDefine": "ONDEVICE_AI_C_BRIDGE", "files": records}
    (output / "prepared-inputs.json").write_text(json.dumps(receipt, indent=2) + "\n")
    cache = output / "module-cache"
    env = dict(os.environ, CLANG_MODULE_CACHE_PATH=str(cache), SWIFTPM_MODULECACHE_OVERRIDE=str(cache))
    command = ["swift", "test", "--package-path", str(output), "--scratch-path", str(output / "swift-build"),
               "--cache-path", str(output / "cache"), "--config-path", str(output / "config"),
               "--security-path", str(output / "security"), "--disable-sandbox"]
    started = time.monotonic()
    log = output / "test.log"
    with log.open("wb") as stream:
        process = subprocess.Popen(command, cwd=REPO, env=env, stdout=stream, stderr=subprocess.STDOUT,
                                   start_new_session=True)
        try:
            exit_code = process.wait(timeout=180)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGTERM)
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
            except ProcessLookupError:
                process.wait()
            exit_code = 124
    changed = [r["source"] for r in records if digest((REPO / r["source"]).read_bytes()) != r["sha256"]]
    text = log.read_text(errors="replace")
    totals = re.findall(r"Executed (\d+) tests?, with (\d+) failures?", text)
    count, failures = (map(int, totals[-1]) if totals else (0, 0))
    report = {"schemaVersion": 1, "exitCode": exit_code, "durationSeconds": round(time.monotonic() - started, 3),
              "testCount": count, "failureCount": failures, "changedInputs": changed,
              "inputsSha256": digest((output / "prepared-inputs.json").read_bytes()),
              "logSha256": digest(log.read_bytes()), "modelInference": False, "cloudRequest": False}
    (output / "test-result.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({"output": str(output), **report}, indent=2))
    if exit_code or failures or count == 0 or changed:
        print("\n".join(text.splitlines()[-35:]))
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
