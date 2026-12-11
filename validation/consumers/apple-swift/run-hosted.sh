#!/bin/sh
set -eu

hosted_consumer_script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
    echo "Usage: $0 expected-release-tag-commit-sha [approved-release-version]" >&2
    exit 2
fi
hosted_consumer_version=${2-0.1.0-alpha1}
hosted_consumer_work=$(mktemp -d "${TMPDIR:-/tmp}/ondevice-ai-hosted-consumer.XXXXXX")
hosted_consumer_work=$(CDPATH= cd -- "$hosted_consumer_work" && pwd -P)
python3 "$hosted_consumer_script_dir/prepare_hosted.py" --output "$hosted_consumer_work/consumer" \
    --expected-revision "$1" --version "$hosted_consumer_version"
echo "Running public SwiftPM consumer; evidence: $hosted_consumer_work/consumer/hosted-consumer-input.json"
cd "$hosted_consumer_work/consumer"
python3 "$hosted_consumer_script_dir/../../../apple/scripts/run_with_timeout.py" --timeout-seconds 600 -- \
    xcodebuild -resolvePackageDependencies -scheme OnDeviceAIHostedConsumer-Package \
    -derivedDataPath "$hosted_consumer_work/resolution" -clonedSourcePackagesDirPath "$hosted_consumer_work/packages"
python3 "$hosted_consumer_script_dir/prepare_hosted.py" --output "$hosted_consumer_work/consumer" \
    --expected-revision "$1" --version "$hosted_consumer_version" --verify-resolved
sh "$hosted_consumer_script_dir/../../../apple/scripts/test.sh" \
    "$hosted_consumer_work/consumer" OnDeviceAIHostedConsumer-Package --locked-resolution
python3 "$hosted_consumer_script_dir/prepare_hosted.py" --output "$hosted_consumer_work/consumer" \
    --expected-revision "$1" --version "$hosted_consumer_version" --verify-resolved
