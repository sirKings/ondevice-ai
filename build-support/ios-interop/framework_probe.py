#!/usr/bin/env python3
"""Compare final Swift app links of static/dynamic KMP frameworks, without SDK flags."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import shutil
import subprocess
import sys

from probe import run
from prepare_native_bridge import TARGETS


APPLE_KOTLIN = """@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package probe
import dev.ondevice.ai.apple.cinterop.*
import kotlinx.cinterop.staticCFunction

private var status = -1
public fun abiVersion(): UInt = oda_apple_abi_version()
public fun statusResult(): Int = status
public fun startStatus(): ULong = oda_apple_start(
    1, 0, 1, null, 0uL, null, 0uL, 32, null,
    staticCFunction { _, _, event, code, _, _, _, _ -> if (event == 1) status = code },
)
"""
APPLE_SWIFT = """import Foundation
import NativeProbe
precondition(ProbeKt.abiVersion() == 1)
let operation = ProbeKt.startStatus()
for _ in 0..<50 {
    if ProbeKt.statusResult() > 0 { break }
    Thread.sleep(forTimeInterval: 0.1)
}
precondition(operation != 0 && ProbeKt.statusResult() > 0)
print("APPLE_C_ABI_STATUS_PASS=\\(ProbeKt.statusResult())")
"""
ONNX_KOTLIN = """@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package probe
import dev.ondevice.ai.onnx.cinterop.*
public fun bridgeStatus(): Int = OAIOnnxExecute(null)
"""
ONNX_SWIFT = """import Foundation
import NativeProbe
precondition(ProbeKt.bridgeStatus() == 1)
print("ONNX_C_ABI_STARTUP_PASS")
"""


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, required=True)
    parser.add_argument("--native-home", type=Path, required=True)
    parser.add_argument("--kind", choices=("apple", "onnx"), required=True)
    parser.add_argument("--target", choices=tuple(TARGETS), required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parent
    output = args.output.resolve()
    if not output.is_relative_to(root / "build"):
        parser.error("Output must be below this experiment's build directory")
    output.mkdir(parents=True, exist_ok=False)
    source = args.repository.resolve() / f"adapter-{args.kind}-ios/build/classes/kotlin/{args.target}/main/cinterop" / f"adapter-{args.kind}-ios-cinterop-nativeBridge"
    klib = output / "embedded-interop"
    shutil.copytree(source, klib)
    (output / "Probe.kt").write_text(APPLE_KOTLIN if args.kind == "apple" else ONNX_KOTLIN)
    (output / "main.swift").write_text(APPLE_SWIFT if args.kind == "apple" else ONNX_SWIFT)
    sdk_name, triple, _ = TARGETS[args.target]
    sdk = subprocess.check_output(["xcrun", "--sdk", sdk_name, "--show-sdk-path"], text=True).strip()
    target = "ios_arm64" if args.target == "iosArm64" else "ios_simulator_arm64"
    report = {"kind": args.kind, "target": args.target, "consumerSdkLinkerFlags": [], "frameworks": {}}
    for kind in ("static", "dynamic"):
        folder = output / kind
        folder.mkdir()
        framework = folder / "NativeProbe.framework"
        argv = [str(args.native_home / "bin/konanc"), "-target", target, "-produce", "framework",
                "-library", str(klib), "-module-name", "NativeProbe", "-o", str(framework),
                str(output / "Probe.kt")]
        if kind == "static":
            argv.append("-Xstatic-framework")
        entry = {"frameworkExit": run(argv, output / f"{kind}-framework.log", cwd=output)}
        report["frameworks"][kind] = entry
        if entry["frameworkExit"]:
            continue
        entry["appExit"] = run([
            "xcrun", "swiftc", "-target", triple, "-sdk", sdk, "-F", str(folder),
            "-framework", "NativeProbe", "-module-cache-path", str(folder / "module-cache"),
            "-Xlinker", "-rpath", "-Xlinker", str(folder),
            str(output / "main.swift"), "-o", str(folder / "ConsumerApp"),
        ], output / f"{kind}-app.log", cwd=output)
        if not entry["appExit"]:
            for product in (framework / "NativeProbe", folder / "ConsumerApp"):
                text = subprocess.check_output(["xcrun", "otool", "-l", str(product)], text=True)
                entry[product.name + "WeakFoundationModels"] = any(
                    "LC_LOAD_WEAK_DYLIB" in block and "FoundationModels.framework/FoundationModels" in block
                    for block in text.split("Load command")
                )
                (folder / (product.name + "-load-commands.txt")).write_text(text)
    (output / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))
    return int(report["frameworks"]["dynamic"].get("appExit", 1) != 0)


if __name__ == "__main__":
    sys.exit(main())
