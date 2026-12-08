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
    if [ -n "$sample_simulator_id" ]; then
        xcrun simctl shutdown "$sample_simulator_id" >/dev/null 2>&1 || true
        xcrun simctl delete "$sample_simulator_id" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

sample_selection=$(python3 "$sample_repo_dir/apple/scripts/select_simulator.py")
sample_runtime=$(printf '%s\n' "$sample_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["runtimeIdentifier"])')
sample_device_type=$(printf '%s\n' "$sample_selection" | python3 -c 'import json, sys; print(json.load(sys.stdin)["deviceTypeIdentifier"])')
echo "Selected SDK-compatible simulator: $sample_selection"
echo "Creating owned sample test simulator"
sample_simulator_id=$(xcrun simctl create "OnDeviceAI Sample Tests" "$sample_device_type" "$sample_runtime")
echo "Booting owned sample test simulator"
xcrun simctl boot "$sample_simulator_id"
python3 "$sample_timeout" --timeout-seconds 180 -- xcrun simctl bootstatus "$sample_simulator_id" -b

run_sample() {
    sample_name=$1
    sample_project=$2
    sample_scheme=$3
    python3 "$sample_timeout" --timeout-seconds 600 -- \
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
