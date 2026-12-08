#!/bin/sh
set -eu

swift_consumer_script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ "$#" -ne 1 ]; then
    echo "Usage: $0 prepared-local-release-package" >&2
    exit 2
fi
swift_consumer_package=$(CDPATH= cd -- "$1" && pwd)
swift_consumer_work=$(mktemp -d "${TMPDIR:-/tmp}/ondevice-ai-artifact-consumer.XXXXXX")
python3 "$swift_consumer_script_dir/prepare.py" --package "$swift_consumer_package" \
    --output "$swift_consumer_work/consumer"
export ONDEVICEAI_SWIFT_PACKAGE_PATH="$swift_consumer_package"
echo "Running isolated Swift artifact consumer; evidence: $swift_consumer_work/consumer/artifact-consumer-input.json"
sh "$swift_consumer_script_dir/../../../apple/scripts/test.sh" \
    "$swift_consumer_work/consumer" OnDeviceAISwiftConsumer-Package
