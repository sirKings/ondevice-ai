#!/bin/sh
set -eu

sdk_script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
case "$#" in
    0)
        sdk_package_dir=$(dirname "$sdk_script_dir")
        sdk_scheme=OnDeviceAIApple-Package
        ;;
    2)
        sdk_package_dir=$(CDPATH= cd -- "$1" && pwd)
        sdk_scheme=$2
        ;;
    *)
        echo "Usage: $0 [package-directory scheme]" >&2
        exit 2
        ;;
esac
if [ ! -f "$sdk_package_dir/Package.swift" ] || [ -z "$sdk_scheme" ]; then
    echo "A Swift package directory and scheme are required" >&2
    exit 2
fi
sdk_derived_dir=$(mktemp -d "${TMPDIR:-/tmp}/ondevice-ai-swift.XXXXXX")
sdk_simulator_id=

cleanup() {
    if [ -n "$sdk_simulator_id" ]; then
        xcrun simctl shutdown "$sdk_simulator_id" >/dev/null 2>&1 || true
        xcrun simctl delete "$sdk_simulator_id" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT HUP INT TERM

sdk_selection=$(python3 "$sdk_script_dir/select_simulator.py")
sdk_runtime=$(printf '%s\n' "$sdk_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["runtimeIdentifier"])')
sdk_device_type=$(printf '%s\n' "$sdk_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["deviceTypeIdentifier"])')
echo "Selected SDK-compatible simulator: $sdk_selection"
echo "Creating owned SDK test simulator"
sdk_simulator_id=$(xcrun simctl create "OnDeviceAI SDK Tests" "$sdk_device_type" "$sdk_runtime")
echo "Booting owned SDK test simulator"
xcrun simctl boot "$sdk_simulator_id"
python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 180 -- \
    xcrun simctl bootstatus "$sdk_simulator_id" -b

cd "$sdk_package_dir"
python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 600 -- \
    xcodebuild -scheme "$sdk_scheme" \
    -destination "platform=iOS Simulator,id=$sdk_simulator_id" \
    -destination-timeout 60 -parallel-testing-enabled NO \
    -derivedDataPath "$sdk_derived_dir" \
    ARCHS=arm64 ONLY_ACTIVE_ARCH=YES \
    CODE_SIGNING_ALLOWED=NO test
