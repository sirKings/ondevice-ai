#!/bin/sh
set -eu

hosted_consumer_script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$#" -ne 1 ]; then
    echo "Usage: $0 expected-release-tag-commit-sha" >&2
    exit 2
fi
hosted_consumer_work=$(mktemp -d "${TMPDIR:-/tmp}/ondevice-ai-hosted-consumer.XXXXXX")
hosted_consumer_work=$(CDPATH= cd -- "$hosted_consumer_work" && pwd -P)
python3 "$hosted_consumer_script_dir/prepare_hosted.py" --output "$hosted_consumer_work/consumer" --expected-revision "$1"
echo "Running public SwiftPM consumer; evidence: $hosted_consumer_work/consumer/hosted-consumer-input.json"
cd "$hosted_consumer_work/consumer"
python3 "$hosted_consumer_script_dir/../../../apple/scripts/run_with_timeout.py" --timeout-seconds 600 -- \
    xcodebuild -resolvePackageDependencies -scheme OnDeviceAIHostedConsumer-Package \
    -derivedDataPath "$hosted_consumer_work/resolution" -clonedSourcePackagesDirPath "$hosted_consumer_work/packages"
python3 "$hosted_consumer_script_dir/prepare_hosted.py" --output "$hosted_consumer_work/consumer" \
    --expected-revision "$1" --verify-resolved
sh "$hosted_consumer_script_dir/../../../apple/scripts/test.sh" \
    "$hosted_consumer_work/consumer" OnDeviceAIHostedConsumer-Package --locked-resolution
python3 "$hosted_consumer_script_dir/prepare_hosted.py" --output "$hosted_consumer_work/consumer" \
    --expected-revision "$1" --verify-resolved
