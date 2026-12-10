#!/bin/sh
set -eu

consumer_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
repo_dir=$(CDPATH= cd -- "$consumer_dir/../../.." && pwd)

if [ "$#" -ne 2 ]; then
    echo "Usage: $0 app-owned-framework-provenance.json verified-kotlin-notice-bundle" >&2
    exit 2
fi
provenance_path=$1
kotlin_notices=$2
case "$provenance_path" in
    /*) ;;
    *) provenance_path="$PWD/$provenance_path" ;;
esac
case "$kotlin_notices" in
    /*) ;;
    *) kotlin_notices="$PWD/$kotlin_notices" ;;
esac

python3 "$repo_dir/apple/scripts/package_distribution.py" kmp-companion \
    --framework "$consumer_dir/build/XCFrameworks/release/OnDeviceAI.xcframework" \
    --provenance "$provenance_path" \
    --kotlin-notices "$kotlin_notices" \
    --version 0.1.0-alpha1 \
    --output "$consumer_dir/build/companion" \
    --backends apple

cd "$consumer_dir/host"
for platform in "iOS Simulator" "iOS"; do
    case "$platform" in
        "iOS Simulator") derived_name=simulator ;;
        "iOS") derived_name=device ;;
    esac
    python3 "$repo_dir/apple/scripts/run_with_timeout.py" --timeout-seconds 600 -- \
        xcodebuild -scheme KmpAppleHost \
        -configuration Release \
        -destination "generic/platform=$platform" \
        -derivedDataPath "$consumer_dir/build/host-$derived_name" \
        -disableAutomaticPackageResolution -skipPackageUpdates \
        ARCHS=arm64 ONLY_ACTIVE_ARCH=YES CODE_SIGNING_ALLOWED=NO build
done

# Run one construction/ownership test on an owned simulator, then remove it.
# The existing harness bounds startup/test/cleanup and never selects a physical device.
"$repo_dir/apple/scripts/test.sh" "$consumer_dir/host" KmpAppleHost
