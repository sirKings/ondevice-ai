#!/bin/sh
set -eu

sdk_script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
sdk_package_dir=$(dirname "$sdk_script_dir")
sdk_derived_dir=$(mktemp -d "${TMPDIR:-/tmp}/ondevice-ai-swift.XXXXXX")
sdk_simulator_id=

cleanup() {
    if [ -n "$sdk_simulator_id" ]; then
        xcrun simctl shutdown "$sdk_simulator_id" >/dev/null 2>&1 || true
        xcrun simctl delete "$sdk_simulator_id" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT HUP INT TERM

sdk_runtime=$(xcrun simctl list runtimes --json | python3 -c '
import json, sys
runtimes = [r for r in json.load(sys.stdin)["runtimes"]
            if r.get("isAvailable") and "iOS" in r["name"]
            and int(r["version"].split(".")[0]) >= 27]
if not runtimes:
    sys.exit("An installed iOS 27+ simulator runtime is required")
print(max(runtimes, key=lambda r: tuple(map(int, r["version"].split("."))))["identifier"])
')
sdk_device_type=$(xcrun simctl list devicetypes --json | python3 -c '
import json, sys
types = [d for d in json.load(sys.stdin)["devicetypes"] if d["name"] == "iPhone 17"]
if not types:
    sys.exit("The iPhone 17 simulator device type is required")
print(types[0]["identifier"])
')
sdk_simulator_id=$(xcrun simctl create "OnDeviceAI SDK Tests" "$sdk_device_type" "$sdk_runtime")
xcrun simctl boot "$sdk_simulator_id"
xcrun simctl bootstatus "$sdk_simulator_id" -b

cd "$sdk_package_dir"
xcodebuild -scheme OnDeviceAIApple-Package \
    -destination "platform=iOS Simulator,id=$sdk_simulator_id" \
    -derivedDataPath "$sdk_derived_dir" \
    ARCHS=arm64 ONLY_ACTIVE_ARCH=YES \
    CODE_SIGNING_ALLOWED=NO test
