#!/bin/sh
set -eu

validation_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
repository_dir=$(CDPATH= cd -- "$validation_dir/../.." && pwd)
validation_package_dir="$validation_dir/swift"
validation_assets_dir="$validation_package_dir/Tests/TrainedEmbeddingAcceptanceTests/build/Assets"

# This path is intentionally offline: acquisition is a separate explicit command.
python3 "$validation_dir/prepare.py" \
    --source-dir "$validation_dir/build/assets" \
    --output "$validation_assets_dir"
cp "$validation_dir/assets.lock.json" "$validation_dir/corpus.json" \
    "$validation_dir/reference.json" "$validation_assets_dir/"

"$repository_dir/apple/scripts/test.sh" \
    "$validation_package_dir" OnDeviceAIEmbeddingValidation-Package
