#!/usr/bin/env python3
"""Select an installed iPhone 17 / iOS 27+ pair supported by the active SDK.

Selection only reads inventory. Callers own simulator creation and cleanup.
"""

import json
import re
import subprocess
import sys


class SelectionError(ValueError):
    """Installed inventory cannot provide the required simulator pair."""


def _version(value):
    if not isinstance(value, str) or not re.fullmatch(r"\d+\.\d+(?:\.\d+)?", value):
        raise SelectionError("Invalid simulator version metadata")
    parts = tuple(map(int, value.split(".")))
    return parts + (0,) * (3 - len(parts))


def _bounds(device, runtime_version):
    for prefix, compare in [("min", lambda a, b: a >= b), ("max", lambda a, b: a <= b)]:
        text = device.get(prefix + "RuntimeVersionString")
        if text is not None and not compare(runtime_version, _version(text)):
            return False
        packed = device.get(prefix + "RuntimeVersion")
        if packed is not None:
            if type(packed) is not int or not 0 <= packed <= 0xFFFFFFFF:
                raise SelectionError("Invalid device runtime bounds")
            bound = (packed >> 16, (packed >> 8) & 0xFF, packed & 0xFF)
            if not compare(runtime_version, bound):
                return False
    return True


def _supports(runtime, device_identifier):
    supported = runtime.get("supportedDeviceTypes")
    if supported is None:
        return True
    if not isinstance(supported, list):
        raise SelectionError("Invalid supported device metadata")
    identifiers = set()
    for item in supported:
        identifier = item.get("identifier") if isinstance(item, dict) else item
        if not isinstance(identifier, str):
            raise SelectionError("Invalid supported device metadata")
        identifiers.add(identifier)
    return device_identifier in identifiers


def select(sdk_version, runtime_inventory, device_inventory):
    sdk = _version(sdk_version)
    if sdk[0] < 27:
        raise SelectionError("An active iOS Simulator SDK 27+ is required")
    runtimes = runtime_inventory.get("runtimes")
    devices = device_inventory.get("devicetypes")
    if not isinstance(runtimes, list) or not isinstance(devices, list):
        raise SelectionError("Invalid simulator inventory")
    candidates = []
    for runtime in runtimes:
        identifier = runtime.get("identifier", "")
        if (runtime.get("isAvailable") is not True
                or not identifier.startswith("com.apple.CoreSimulator.SimRuntime.iOS-")):
            continue
        version = _version(runtime.get("version"))
        # A newer installed runtime can be incompatible with the selected Xcode.
        # Runtime patches within a supported SDK major/minor remain eligible.
        if version[0] < 27 or version[:2] > sdk[:2]:
            continue
        for device in devices:
            device_identifier = device.get("identifier", "")
            if (device.get("name") == "iPhone 17"
                    and device_identifier.startswith("com.apple.CoreSimulator.SimDeviceType.")
                    and _bounds(device, version) and _supports(runtime, device_identifier)):
                candidates.append((version, identifier, device_identifier, runtime["version"]))
    if not candidates:
        raise SelectionError("No installed iPhone 17 / iOS 27+ pair is compatible with the active Simulator SDK")
    _, runtime_identifier, device_identifier, runtime_version = max(candidates)
    return {"sdkVersion": sdk_version, "runtimeVersion": runtime_version,
            "runtimeIdentifier": runtime_identifier, "deviceTypeIdentifier": device_identifier}


def _query(arguments):
    return subprocess.run(["xcrun", *arguments], check=True, stdout=subprocess.PIPE,
                          text=True, timeout=30).stdout


def main():
    try:
        result = select(_query(["--sdk", "iphonesimulator", "--show-sdk-version"]).strip(),
                        json.loads(_query(["simctl", "list", "runtimes", "--json"])),
                        json.loads(_query(["simctl", "list", "devicetypes", "--json"])))
        print(json.dumps(result, sort_keys=True))
        return 0
    except subprocess.CalledProcessError as error:
        print("Simulator inventory query failed (exit " + str(error.returncode) + ")", file=sys.stderr)
        return error.returncode if 0 < error.returncode < 256 else 2
    except (OSError, subprocess.TimeoutExpired, ValueError, TypeError, AttributeError):
        print("Could not select an SDK-compatible iPhone 17 / iOS 27+ simulator", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
