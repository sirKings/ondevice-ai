#!/bin/sh
set -eu

sample_script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
sample_repo_dir=$(CDPATH= cd -- "$sample_script_dir/../.." && pwd)
sample_suite=${1:-all}
case "$sample_suite" in
    native|cmp|all) ;;
    *) echo "Usage: $0 [native|cmp|all]" >&2; exit 2 ;;
esac
if [ "$#" -gt 1 ]; then
    echo "Usage: $0 [native|cmp|all]" >&2
    exit 2
fi

case "$sample_suite" in
    native|all)
        if [ ! -d "$sample_repo_dir/apple/Frameworks/OnDeviceAI.xcframework" ]; then
            echo "Build :apple-bindings:syncAppleFramework before running the native sample tests." >&2
            exit 2
        fi
        ;;
esac
case "$sample_suite" in
    cmp|all)
        if [ ! -d "$sample_repo_dir/samples/cmp/shared/build/bin/iosSimulatorArm64/debugFramework/CmpSample.framework" ]; then
            echo "Build :sample-cmp-shared:linkDebugFrameworkIosSimulatorArm64 before running CMP tests." >&2
            exit 2
        fi
        ;;
esac

mkdir -p "$sample_repo_dir/build/apple-sample-tests"
sample_results=$(mktemp -d "$sample_repo_dir/build/apple-sample-tests/run.XXXXXX")
sample_timeout="$sample_repo_dir/apple/scripts/run_with_timeout.py"
sample_simulator_id=
cleanup() {
    sample_exit_status=$?
    trap - EXIT
    trap '' HUP INT TERM
    if [ -n "$sample_simulator_id" ]; then
        echo "Shutting down owned sample test simulator"
        if python3 "$sample_timeout" --timeout-seconds 30 -- \
            xcrun simctl shutdown "$sample_simulator_id" >/dev/null 2>&1; then :; else
            echo "Owned sample simulator shutdown failed (exit $?)" >&2
        fi
        echo "Deleting owned sample test simulator"
        if python3 "$sample_timeout" --timeout-seconds 30 -- \
            xcrun simctl delete "$sample_simulator_id" >/dev/null 2>&1; then :; else
            echo "Owned sample simulator deletion failed (exit $?)" >&2
        fi
    fi
    exit "$sample_exit_status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

diagnose_boot() {
    if sample_inventory=$(python3 "$sample_timeout" --timeout-seconds 15 -- \
        xcrun simctl list runtimes --json 2>/dev/null); then
        printf '%s\n' "$sample_inventory" | python3 -c '
import json, sys
items = [r for r in json.load(sys.stdin)["runtimes"] if r.get("identifier") == sys.argv[1]]
print(json.dumps({"selectedRuntimePresent": bool(items), "selectedRuntimeAvailable": bool(items and items[0].get("isAvailable") is True)}))
' "$sample_runtime" || echo "Runtime diagnostic unavailable" >&2
    else echo "Runtime diagnostic unavailable" >&2; fi
    if sample_inventory=$(python3 "$sample_timeout" --timeout-seconds 15 -- \
        xcrun simctl list devices --json 2>/dev/null); then
        printf '%s\n' "$sample_inventory" | python3 -c '
import json, sys
items = [d for group in json.load(sys.stdin)["devices"].values() for d in group]
owned = [d for d in items if d.get("udid") == sys.argv[1]]
state = owned[0].get("state") if owned else "Missing"
if state not in {"Booted", "Shutdown", "Booting", "Shutting Down", "Missing"}: state = "Unknown"
print(json.dumps({"ownedDeviceState": state, "otherBootedDeviceCount": sum(d.get("state") == "Booted" and d.get("udid") != sys.argv[1] for d in items)}))
' "$sample_simulator_id" || echo "Device diagnostic unavailable" >&2
    else echo "Device diagnostic unavailable" >&2; fi
}

sample_selection=$(python3 "$sample_repo_dir/apple/scripts/select_simulator.py")
sample_runtime=$(printf '%s\n' "$sample_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["runtimeIdentifier"])')
sample_device_type=$(printf '%s\n' "$sample_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["deviceTypeIdentifier"])')
echo "Selected SDK-compatible simulator: $sample_selection"
echo "Creating owned sample test simulator"
sample_created_id=$(python3 "$sample_timeout" --timeout-seconds 60 -- \
    xcrun simctl create "OnDeviceAI Sample Tests" "$sample_device_type" "$sample_runtime")
sample_simulator_id=$(printf '%s\n' "$sample_created_id" | python3 -c '
import sys, uuid
value = sys.stdin.read().strip()
if str(uuid.UUID(value)) != value.lower(): sys.exit("Invalid created simulator identifier")
print(value)
')
echo "Booting owned sample test simulator"
if python3 "$sample_timeout" --timeout-seconds 60 -- xcrun simctl boot "$sample_simulator_id"; then :; else
    sample_boot_status=$?
    diagnose_boot
    exit "$sample_boot_status"
fi
echo "Waiting for owned sample simulator readiness"
if python3 "$sample_timeout" --timeout-seconds 180 -- xcrun simctl bootstatus "$sample_simulator_id" -b; then :; else
    sample_boot_status=$?
    diagnose_boot
    exit "$sample_boot_status"
fi

run_sample() {
    sample_name=$1
    sample_project=$2
    sample_scheme=$3
    python3 "$sample_timeout" --timeout-seconds 1200 -- \
        xcodebuild -project "$sample_project" -scheme "$sample_scheme" \
        -destination "platform=iOS Simulator,id=$sample_simulator_id" \
        -destination-timeout 60 -parallel-testing-enabled NO \
        -derivedDataPath "$sample_results/$sample_name-derived" \
        -resultBundlePath "$sample_results/$sample_name.xcresult" \
        ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGNING_ALLOWED=NO \
        SKIP_KOTLIN_BUILD=YES test
}
case "$sample_suite" in
    native|all) run_sample native "$sample_repo_dir/samples/ios/OnDeviceAiIos.xcodeproj" OnDeviceAiIos ;;
esac
case "$sample_suite" in
    cmp|all) run_sample cmp "$sample_repo_dir/samples/cmp/iosApp/OnDeviceAiCmp.xcodeproj" OnDeviceAiCmp ;;
esac
echo "Sample test results: $sample_results"
