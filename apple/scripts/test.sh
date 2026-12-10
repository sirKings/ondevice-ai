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
    3)
        if [ "$3" != "--locked-resolution" ]; then
            echo "Expected --locked-resolution as the third argument" >&2
            exit 2
        fi
        sdk_package_dir=$(CDPATH= cd -- "$1" && pwd)
        sdk_scheme=$2
        ;;
    *)
        echo "Usage: $0 [package-directory scheme [--locked-resolution]]" >&2
        exit 2
        ;;
esac
if [ "$#" -eq 3 ]; then
    set -- -disableAutomaticPackageResolution -onlyUsePackageVersionsFromResolvedFile -skipPackageUpdates
else
    set --
fi
if [ ! -f "$sdk_package_dir/Package.swift" ] || [ -z "$sdk_scheme" ]; then
    echo "A Swift package directory and scheme are required" >&2
    exit 2
fi
sdk_derived_dir=$(mktemp -d "${TMPDIR:-/tmp}/ondevice-ai-swift.XXXXXX")
sdk_simulator_id=

cleanup() {
    sdk_exit_status=$?
    trap - EXIT
    trap '' HUP INT TERM
    if [ -n "$sdk_simulator_id" ]; then
        echo "Shutting down owned SDK test simulator"
        if python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 30 -- \
            xcrun simctl shutdown "$sdk_simulator_id" >/dev/null 2>&1; then :; else
            echo "Owned SDK simulator shutdown failed (exit $?)" >&2
        fi
        echo "Deleting owned SDK test simulator"
        if python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 30 -- \
            xcrun simctl delete "$sdk_simulator_id" >/dev/null 2>&1; then :; else
            echo "Owned SDK simulator deletion failed (exit $?)" >&2
        fi
    fi
    exit "$sdk_exit_status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

diagnose_boot() {
    if sdk_inventory=$(python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 15 -- \
        xcrun simctl list runtimes --json 2>/dev/null); then
        printf '%s\n' "$sdk_inventory" | python3 -c '
import json, sys
items = [r for r in json.load(sys.stdin)["runtimes"] if r.get("identifier") == sys.argv[1]]
print(json.dumps({"selectedRuntimePresent": bool(items), "selectedRuntimeAvailable": bool(items and items[0].get("isAvailable") is True)}))
' "$sdk_runtime" || echo "Runtime diagnostic unavailable" >&2
    else echo "Runtime diagnostic unavailable" >&2; fi
    if sdk_inventory=$(python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 15 -- \
        xcrun simctl list devices --json 2>/dev/null); then
        printf '%s\n' "$sdk_inventory" | python3 -c '
import json, sys
items = [d for group in json.load(sys.stdin)["devices"].values() for d in group]
owned = [d for d in items if d.get("udid") == sys.argv[1]]
state = owned[0].get("state") if owned else "Missing"
if state not in {"Booted", "Shutdown", "Booting", "Shutting Down", "Missing"}: state = "Unknown"
print(json.dumps({"ownedDeviceState": state, "otherBootedDeviceCount": sum(d.get("state") == "Booted" and d.get("udid") != sys.argv[1] for d in items)}))
' "$sdk_simulator_id" || echo "Device diagnostic unavailable" >&2
    else echo "Device diagnostic unavailable" >&2; fi
}

sdk_selection=$(python3 "$sdk_script_dir/select_simulator.py")
sdk_runtime=$(printf '%s\n' "$sdk_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["runtimeIdentifier"])')
sdk_device_type=$(printf '%s\n' "$sdk_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["deviceTypeIdentifier"])')
echo "Selected SDK-compatible simulator: $sdk_selection"
echo "Creating owned SDK test simulator"
sdk_created_id=$(python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 60 -- \
    xcrun simctl create "OnDeviceAI SDK Tests" "$sdk_device_type" "$sdk_runtime")
sdk_simulator_id=$(printf '%s\n' "$sdk_created_id" | python3 -c '
import sys, uuid
value = sys.stdin.read().strip()
if str(uuid.UUID(value)) != value.lower(): sys.exit("Invalid created simulator identifier")
print(value)
')
echo "Booting owned SDK test simulator"
if python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 60 -- \
    xcrun simctl boot "$sdk_simulator_id"; then :; else
    sdk_boot_status=$?
    diagnose_boot
    exit "$sdk_boot_status"
fi
echo "Waiting for owned SDK simulator readiness"
if python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 180 -- \
    xcrun simctl bootstatus "$sdk_simulator_id" -b; then :; else
    sdk_boot_status=$?
    diagnose_boot
    exit "$sdk_boot_status"
fi

cd "$sdk_package_dir"
echo "Running SDK xcodebuild with a 900-second wall-clock limit"
python3 "$sdk_script_dir/run_with_timeout.py" --timeout-seconds 900 -- \
    xcodebuild -scheme "$sdk_scheme" \
    -destination "platform=iOS Simulator,id=$sdk_simulator_id" \
    -destination-timeout 60 -parallel-testing-enabled NO \
    -derivedDataPath "$sdk_derived_dir" \
    -resultBundlePath "$sdk_derived_dir/SDK-tests.xcresult" \
    "$@" \
    ARCHS=arm64 ONLY_ACTIVE_ARCH=YES \
    CODE_SIGNING_ALLOWED=NO test
echo "SDK xcodebuild completed successfully"
