#!/usr/bin/env python3
"""Isolated Swift static-library-in-KLIB linking experiment; never publishes."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile


ROOT = Path(__file__).resolve().parent


def run(argv: list[str], log: Path, *, cwd: Path | None = None) -> int:
    with log.open("xb") as stream:
        stream.write(("COMMAND " + json.dumps(argv) + "\n").encode())
        stream.flush()
        result = subprocess.run(argv, cwd=cwd or ROOT, stdout=stream, stderr=subprocess.STDOUT)
    print(f"{log.name}: exit={result.returncode}", flush=True)
    return result.returncode


def output(*argv: str) -> str:
    return subprocess.check_output(argv, text=True).strip()


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--native-home", type=Path, required=True)
    args = parser.parse_args()
    out = args.output.resolve()
    if not out.is_relative_to(ROOT / "build"):
        parser.error("Output must be below this experiment's build directory")
    out.mkdir(parents=True, exist_ok=False)
    native = args.native_home.resolve()
    report: dict[str, object] = {
        "scope": "compile/link only; no inference, installation, publication, or extra Kotlin core",
        "xcode": output("xcodebuild", "-version"),
        "swift": output("xcrun", "swiftc", "--version"),
        "native_home": str(native),
        "targets": {},
    }
    failed = False
    for target, sdk_name, triple in (
        ("ios_simulator_arm64", "iphonesimulator", "arm64-apple-ios17.0-simulator"),
        ("ios_arm64", "iphoneos", "arm64-apple-ios17.0"),
    ):
        directory = out / target
        producer = directory / "producer"
        consumer = directory / "consumer"
        producer.mkdir(parents=True)
        consumer.mkdir()
        sdk = output("xcrun", "--sdk", sdk_name, "--show-sdk-path")
        archive = producer / "libodi_probe.a"
        steps = [
            (["xcrun", "--sdk", sdk_name, "clang", "-target", triple, "-isysroot", sdk,
              "-I", str(ROOT / "include"), "-c", str(ROOT / "src/probe.c"),
              "-o", str(producer / "probe-c.o")], "01-clang.log"),
            (["xcrun", "swiftc", "-target", triple, "-sdk", sdk, "-swift-version", "6",
              "-parse-as-library", "-emit-object", "-module-name", "OdiInteropProbe",
              "-module-cache-path", str(producer / "module-cache"),
              str(ROOT / "src/Probe.swift"), "-o", str(producer / "probe-swift.o")], "02-swift.log"),
            (["xcrun", "libtool", "-static", "-o", str(archive),
              str(producer / "probe-c.o"), str(producer / "probe-swift.o")], "03-archive.log"),
            (["xcrun", "otool", "-l", str(archive)], "04-load-commands.log"),
        ]
        target_report: dict[str, object] = {"sdk": sdk, "triple": triple, "variants": {}}
        report["targets"][target] = target_report
        for command, log in steps:
            code = run(command, directory / log)
            if code:
                failed = True
                target_report["producer_failure"] = log
                break
        else:
            load_commands = (directory / "04-load-commands.log").read_text()
            target_report["autolink"] = [
                "LC_LINKER_OPTION" + segment.split("Load command", 1)[0]
                for segment in load_commands.split("LC_LINKER_OPTION")[1:]
            ]
            for variant, opts in (("baseline", ""), ("portable-swift-search", "-L/usr/lib/swift")):
                definition = producer / f"{variant}.def"
                definition.write_text(
                    "headers = odi_probe.h\nheaderFilter = odi_probe.h\npackage = probe\n"
                    f"staticLibraries = {archive.name}\nlibraryPaths = .\n"
                    f"linkerOpts = {opts}\n"
                )
                klib = consumer / f"{variant}.klib"
                code = run([
                    str(native / "bin/cinterop"), "-target", target, "-def", str(definition),
                    "-compiler-option", f"-I{ROOT / 'include'}", "-o", str(klib),
                ], directory / f"05-cinterop-{variant}.log", cwd=producer)
                variant_report: dict[str, object] = {"cinterop_exit": code, "linker_options": opts}
                target_report["variants"][variant] = variant_report
                if code:
                    failed = True
                    continue
                with zipfile.ZipFile(klib) as package:
                    variant_report["klib_members"] = package.namelist()
                    variant_report["manifest"] = package.read("default/manifest").decode()
                    included = [name for name in package.namelist() if name.endswith(".a")]
                    variant_report["embedded_archive_sha256"] = {
                        name: hashlib.sha256(package.read(name)).hexdigest() for name in included
                    }
                variant_report["archive_sha256"] = hashlib.sha256(archive.read_bytes()).hexdigest()
            # Neither final consumer can see a producer archive at its original location.
            hidden = directory / "producer-unavailable"
            producer.rename(hidden)
            target_report["producer_hidden_during_consumer_link"] = True
            shutil.copyfile(ROOT / "src/Consumer.kt", consumer / "Consumer.kt")
            for variant in ("baseline", "portable-swift-search"):
                variant_report = target_report["variants"][variant]
                if variant_report["cinterop_exit"]:
                    continue
                for product in ("program", "framework"):
                    command = [
                        str(native / "bin/konanc"), "-target", target,
                        "-library", str(consumer / f"{variant}.klib"),
                        "-produce", product, "-module-name", "IndependentInteropConsumer",
                        "-o", str(consumer / f"{variant}-{product}"),
                        "-verbose", str(consumer / "Consumer.kt"),
                    ]
                    if product == "program":
                        command.extend(["-entry", "consumer.main"])
                    code = run(command, directory / f"06-link-{variant}-{product}.log", cwd=consumer)
                    variant_report[f"{product}_exit"] = code
                    if variant == "portable-swift-search" and code:
                        failed = True
    (out / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    print(f"Report: {out / 'report.json'}", flush=True)
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
