#!/usr/bin/env python3
"""Producer-side encapsulation of one source-built LiteRT CPU static slice.

This does not download, publish, edit ORT, or suppress duplicate-symbol errors.
The source-built archive and exact public headers are explicit inputs.
"""

import argparse
import hashlib
import json
import pathlib
import re
import struct
import subprocess


PUBLIC_HEADERS = (
    "api_export.h", "conversation.h", "embedding_engine.h", "engine.h",
    "error_reporter.h", "experimental.h", "model_info.h", "model_sync.h",
)
MARKER = "ONDEVICE_LITERT_DECLARED_PUBLIC_API"


def digest(path):
    with path.open("rb") as source:
        sha = hashlib.file_digest(source, "sha256").hexdigest()
    return {"sizeBytes": path.stat().st_size, "sha256": sha}


def run(arguments, *, input_text=None):
    return subprocess.run(
        arguments, input=input_text, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        text=True, check=True, timeout=600,
    ).stdout


def globals_in(path):
    output = run(["xcrun", "nm", "-gU", str(path)])
    symbols = set()
    for line in output.splitlines():
        fields = line.split()
        # nm also prints archive-member headings, even with -j. Only its
        # defined-symbol rows contribute to the ABI inventory.
        if len(fields) == 3 and re.fullmatch(r"[0-9a-fA-F]+", fields[0]):
            symbols.add(fields[2])
    return symbols


def embedded_llvm_sections(path):
    raw = path.read_bytes()
    header = struct.unpack_from("<8I", raw)
    if header[0] != 0xFEEDFACF or header[3] != 1:
        raise ValueError("Expected one 64-bit relocatable Mach-O object")
    result, offset = [], 32
    for _ in range(header[4]):
        command, size = struct.unpack_from("<II", raw, offset)
        if command == 0x19:
            count = struct.unpack_from("<I", raw, offset + 64)[0]
            for index in range(count):
                section, segment = struct.unpack_from("<16s16s", raw, offset + 72 + index * 80)
                if segment.rstrip(b"\0") == b"__LLVM":
                    result.append(section.rstrip(b"\0").decode())
        offset += size
    return result


def encapsulate(archive, headers, platform, minimum_os, output, strip_debug=False):
    archive, headers, output = (pathlib.Path(p).resolve() for p in (archive, headers, output))
    if output.exists():
        raise ValueError("Encapsulation output must be a new directory")
    for name in PUBLIC_HEADERS:
        if not (headers / name).is_file():
            raise ValueError("An exact public C header is missing: " + name)
    if not archive.is_file():
        raise ValueError("A source-built static archive is required")
    if platform not in {"ios", "ios-simulator"} or not re.fullmatch(r"\d+\.\d+(?:\.\d+)?", minimum_os):
        raise ValueError("An iOS platform and numeric deployment version are required")
    sdk = "iphoneos" if platform == "ios" else "iphonesimulator"
    sdk_path = run(["xcrun", "--sdk", sdk, "--show-sdk-path"]).strip()
    sdk_version = run(["xcrun", "--sdk", sdk, "--show-sdk-version"]).strip()
    triple = "arm64-apple-ios" + minimum_os + ("-simulator" if platform == "ios-simulator" else "")
    source = "".join('#include "' + name + '"\n' for name in PUBLIC_HEADERS)
    preprocessed = run([
        "xcrun", "--sdk", sdk, "clang", "-target", triple, "-isysroot", sdk_path,
        "-E", "-P", "-x", "c", "-D" + "LITERT_LM_C_API_EXPORT=" + MARKER,
        "-I", str(headers), "-",
    ], input_text=source)
    declared = {"_" + name for name in re.findall(
        MARKER + r"\b[^;{}]*?\b(litert_lm_[A-Za-z0-9_]+)\s*\(", preprocessed,
    )}
    if not declared or "_litert_lm_get_api_version" not in declared:
        raise ValueError("Could not derive the official platform C API declarations")
    output.mkdir(parents=True)
    merged, localized = output / "merged.o", output / "localized.o"
    # Use the actual current Apple linker's supported relocatable mode. The
    # post-localization inventory also rejects any common symbols that nmedit
    # could not localize; the legacy documented -d flag is unsupported here.
    prelink = [
        "xcrun", "ld", "-r", "-arch", "arm64", "-platform_version",
        platform, minimum_os, sdk_version, "-all_load", str(archive), "-o", str(merged),
    ]
    run(prelink)
    # Current Apple ld emits native code without the input archives' legacy
    # embedded IR. Verify that actual output, rather than relying on deprecated
    # bitcode_strip internal linker flags unsupported by current ld.
    if embedded_llvm_sections(merged):
        raise ValueError("Embedded LLVM sections remain after the native prelink")
    before = globals_in(merged)
    exported = before & declared
    if exported != declared:
        raise ValueError("The source-built archive does not define the complete declared LiteRT C API")
    whitelist = output / "exports.txt"
    whitelist.write_text("\n".join(sorted(exported)) + "\n")
    # No -p: ordinary static/local symbols, rather than private extern symbols,
    # prevent an independent ORT archive from binding to LiteRT's private kernels.
    run(["xcrun", "nmedit", "-s", str(whitelist), str(merged), "-o", str(localized)])
    if strip_debug:
        run(["xcrun", "strip", "-S", str(localized)])
    if embedded_llvm_sections(localized):
        raise ValueError("Embedded LLVM sections appeared after localization")
    after = globals_in(localized)
    if after != exported:
        raise ValueError("Non-ABI globals remain or an official API symbol was lost")
    final = output / "libLiteRTLMCPU.a"
    run(["xcrun", "libtool", "-static", "-D", "-o", str(final), str(localized)])
    if globals_in(final) != exported:
        raise ValueError("Rearchiving changed the external C ABI")
    final_bytes = final.read_bytes()
    if strip_debug and any(prefix in final_bytes for prefix in (b"/Users/", b"/private/tmp/")):
        raise ValueError("A publisher path remains after debug stripping; rebuild with source path remapping")
    metadata = {
        "schemaVersion": 1, "kind": "source-built-litert-static-encapsulation",
        "platform": platform, "architecture": "arm64", "minimumOs": minimum_os,
        "sdkVersion": sdk_version, "sourceBuiltDerivative": True,
        "originalArchive": {"name": archive.name, **digest(archive)},
        "embeddedBitcodeRemoval": "native ld -r prelink; actual output verified without __LLVM sections",
        "embeddedLlvmSectionCountAfterPrelink": 0,
        "headers": [{"path": name, **digest(headers / name)} for name in PUBLIC_HEADERS],
        "declaredPlatformPublicApiCount": len(declared), "exportedApiCount": len(exported),
        "declaredButNotDefinedApi": sorted(declared - before),
        "exportedApi": sorted(exported), "localizedGlobalCount": len(before - exported),
        "fullArchivePrelinked": True, "onlyDeclaredAbiDefinedGlobalsRemain": True,
        "privateExternalModeUsed": False, "duplicateSymbolSuppressionUsed": False,
        "debugStripped": strip_debug, "finalArchive": {"path": final.name, **digest(final)},
        "prelinkFlags": ["-r", "-arch", "arm64", "-platform_version", platform,
                         minimum_os, sdk_version, "-all_load"],
        "localizationFlags": ["-s", "exports.txt"],
        "combinedRuntimeLinkOrInferenceEstablished": False,
    }
    (output / "encapsulation.json").write_text(json.dumps(metadata, indent=2, sort_keys=True) + "\n")
    return metadata


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", required=True)
    parser.add_argument("--headers", required=True)
    parser.add_argument("--platform", choices=("ios", "ios-simulator"), required=True)
    parser.add_argument("--minimum-os", default="15.0")
    parser.add_argument("--output", required=True)
    parser.add_argument("--strip-debug", action="store_true")
    args = parser.parse_args()
    try:
        metadata = encapsulate(args.archive, args.headers, args.platform, args.minimum_os, args.output, args.strip_debug)
    except subprocess.CalledProcessError as failure:
        parser.exit(failure.returncode, failure.stderr or "Native encapsulation tool failed\n")
    print(json.dumps({"exportedApiCount": metadata["exportedApiCount"], "finalArchive": metadata["finalArchive"]}))


if __name__ == "__main__":
    main()
