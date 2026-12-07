#!/bin/sh
set -eu

acceptance_script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
acceptance_repo_dir=$(CDPATH= cd -- "$acceptance_script_dir/../.." && pwd)
acceptance_suite=${1:-foundation}
case "$acceptance_suite" in
    foundation) acceptance_class=FoundationModelsDeviceAcceptanceTests ;;
    foundation-global) acceptance_class=FoundationGlobalDeviceAcceptanceTests ;;
    foundation-cancellation) acceptance_class=FoundationModelsDeviceAcceptanceTests/testActiveCancellationStopsCallbacksAndNextRealRequestCompletes ;;
    litert) acceptance_class=LiteRTDeviceAcceptanceTests ;;
    *) echo "Usage: $0 [foundation|foundation-global|foundation-cancellation|litert]" >&2; exit 2 ;;
esac
if [ "$#" -gt 1 ]; then
    echo "Usage: $0 [foundation|foundation-global|foundation-cancellation|litert]" >&2
    exit 2
fi
mkdir -p "$acceptance_script_dir/build/simulator-results"
acceptance_output=$(mktemp -d "$acceptance_script_dir/build/simulator-results/run.XXXXXX")
acceptance_simulator_id=
cleanup() {
    if [ -n "$acceptance_simulator_id" ]; then
        xcrun simctl shutdown "$acceptance_simulator_id" >/dev/null 2>&1 || true
        xcrun simctl delete "$acceptance_simulator_id" >/dev/null 2>&1 || true
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM HUP

# The runtime is explicit: host-backed model compatibility is evidence to test,
# rather than a reason to silently substitute a fixture or an older model.
acceptance_simulator_id=$(xcrun simctl create "OnDeviceAI Real Model Acceptance" \
    com.apple.CoreSimulator.SimDeviceType.iPhone-17 \
    com.apple.CoreSimulator.SimRuntime.iOS-27-0)
xcrun simctl boot "$acceptance_simulator_id"
python3 "$acceptance_repo_dir/apple/scripts/run_with_timeout.py" --timeout-seconds 180 -- \
    xcrun simctl bootstatus "$acceptance_simulator_id" -b
cd "$acceptance_script_dir/swift"
python3 "$acceptance_repo_dir/apple/scripts/run_with_timeout.py" --timeout-seconds 600 -- \
    xcodebuild -scheme OnDeviceAIDeviceAcceptance-Package \
    -destination "platform=iOS Simulator,id=$acceptance_simulator_id" \
    -destination-timeout 60 -parallel-testing-enabled NO \
    -only-testing:"OnDeviceAIDeviceAcceptanceTests/$acceptance_class" \
    -derivedDataPath "$acceptance_output/derived" \
    -resultBundlePath "$acceptance_output/$acceptance_suite.xcresult" \
    ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGNING_ALLOWED=NO test
echo "Simulator evidence (not physical iPhone): $acceptance_output"
