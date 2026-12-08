# Scoped dependency inventory and advisory review

Run these commands from the repository root. Keep each release candidate's inputs,
outputs and tool pins together; use new output paths rather than overwriting
earlier evidence. The inventory and SBOM are preparation evidence, not a complete
security assessment or license clearance.

## Resolve the production graphs

```sh
./gradlew dependencyInventoryConfigurations --offline
./gradlew dependencyInventory --offline
```

Discovery writes `build/release-dependencies/configurations.json` without resolving
dependencies. The second task resolves dependencies in each owning library project
and aggregates `build/release-dependencies/inventory.json`, artifact hashes and
local POM evidence. `--offline` requires the relevant Gradle dependencies to be
cached already; missing inputs are gaps to resolve, not permission to drop a graph.
These tasks do not enable Gradle dependency locking or verification metadata.

The current selection is **123 configuration contexts across 19 library projects**:
production JVM and Android compile/runtime graphs, common metadata compile
fallbacks and iOS device/simulator compile-KLIB fallbacks. Native/common fallbacks
do not establish separate runtime coverage. Consult the generated coverage records
for the exact project, target, role and configuration; recheck the count when the
publication allowlist or target matrix changes.

## Convert to CycloneDX

```sh
python3 validation/dependencies/sbom.py \
  --inventory build/release-dependencies/inventory.json \
  --output NEW_OUTPUT_DIR
```

The output directory must not exist. It receives `bom.cdx.json`, `summary.json`
and `maven-components.json`. Keep the raw inventory and its relative POM files for
replay; hashes are checked before their license declarations are read.

**CycloneDX 1.6** is the explicit compatibility target, not a claim to use the newest
standard. Graph instances stay distinct: an identical coordinate in two target
graphs does not merge their dependency edges. Artifact hashes are attached to
their graph instances. Constraint edges remain in raw evidence and are counted
in the summary, but are excluded from SBOM installation dependency edges.

First-party project components use the repository's known `Apache-2.0` SPDX ID.
External components retain only direct POM license **names** and safe URLs;
the converter does not guess SPDX IDs, follow parent inheritance, infer legal
compatibility or treat missing declarations as permissive. Review each component's
license-evidence status and retain the applicable full texts separately.

## Prepare isolated schema validation tools

[schema.lock.json](schema.lock.json) pins the official 1.6 schema, its referenced
SPDX/JSF schemas and upstream license by URL, size and SHA-256.
[schema-tools.lock.json](schema-tools.lock.json) pins six validator wheels by exact
version, URL and SHA-256. Its current platform is **Python 3.12 on macOS ARM64**;
the `rpds-py` wheel is platform-specific. Other hosts need their own reviewed pins.

The following is an explicit **network-enabled manual preparation recipe**, not
an automatic installer invoked by these tools or CI. It downloads only public
schema/tool files, uploads no inventory, and verifies bytes before installation.
The two destination directories must be new. Use an existing verified cache
instead by placing the same hash-checked files at these locations.

```sh
python3.12 -m venv validation/dependencies/build/schema-venv
python3.12 - <<'PY'
import hashlib
import json
from pathlib import Path
from urllib.request import urlopen

root = Path("validation/dependencies")
for lock_name, destination in [
    ("schema.lock.json", root / "build/schema"),
    ("schema-tools.lock.json", root / "build/schema-wheels"),
]:
    lock = json.loads((root / lock_name).read_text())
    destination.mkdir(parents=True, exist_ok=False)
    for item in lock["files"]:
        name = item.get("file", item["name"])
        with urlopen(item["url"], timeout=60) as response:
            raw = response.read(8 * 1024 * 1024 + 1)
        if (len(raw) > 8 * 1024 * 1024
                or hashlib.sha256(raw).hexdigest() != item["sha256"]
                or ("sizeBytes" in item and len(raw) != item["sizeBytes"])):
            raise SystemExit("Pinned download verification failed")
        (destination / name).write_bytes(raw)
    if lock_name == "schema-tools.lock.json":
        requirements = [
            item["name"] + "==" + item["version"] + " --hash=sha256:" + item["sha256"]
            for item in lock["files"]
        ]
        (destination / "requirements.lock").write_text("\n".join(requirements) + "\n")
PY
validation/dependencies/build/schema-venv/bin/python -m pip install \
  --no-index --no-deps --require-hashes \
  --find-links validation/dependencies/build/schema-wheels \
  -r validation/dependencies/build/schema-wheels/requirements.lock
```

Do not substitute a global `pip install` or silently select another validator
version. This tool environment is local validation tooling, excluded from the
SDK inventory. Preserve the downloaded `LICENSE-CycloneDX` alongside the schemas.

Validation itself is offline:

```sh
validation/dependencies/build/schema-venv/bin/python \
  validation/dependencies/validate_sbom.py \
  --bom NEW_OUTPUT_DIR/bom.cdx.json \
  --schema-directory validation/dependencies/build/schema \
  --output NEW_VALIDATION_REPORT.json
```

The report path must be new and its parent directory must exist. Validation checks
pinned schema bytes, installed package versions, the official Draft-7 schema,
available format checkers, unique component references and closed dependency
references. A schema pass does not prove inventory completeness, correct licenses
or absence of vulnerabilities.

## Query OSV explicitly, then replay offline

Before opting in, establish that **every input coordinate is public**. Syntax
validation cannot distinguish a private Maven coordinate from a public one.
The query sends only exact Maven group/artifact/version coordinates to fixed
OSV HTTPS endpoints; it does not upload repository source or the whole SBOM.

```sh
python3 validation/dependencies/advisory.py \
  --components NEW_OUTPUT_DIR/maven-components.json \
  --query --capture-output NEW_CAPTURE.json --output NEW_REPORT.json
```

Keep the capture as local evidence. It contains bounded raw public API responses,
which are untrusted data; the normalized report omits advisory prose and reference
URLs. Queries preserve pagination, hydrate full advisory records and reject
inconsistent revisions. Network errors, exhausted bounds or incomplete captures
must not become an advisory-free result.

Replay the same captured exchanges without network access:

```sh
python3 validation/dependencies/advisory.py \
  --components NEW_OUTPUT_DIR/maven-components.json \
  --evidence NEW_CAPTURE.json --output NEW_REPLAY_REPORT.json
```

All output/capture paths must be new and distinct. Exit **0** means the bounded
query/replay completed with no reported records, **1** means records were returned
and need review, and **2** means incomplete/invalid evidence. Read the report's
status, matched versions, aliases, withdrawn records, database severity values and
component-set binding. This is OSV's matching for exact versions, not a separate
local affected-range or CVSS evaluation. Even a complete result keeps
`securityComplete: false`; no-match does not establish that the dependency is safe.

## Coverage limits and evidence status

Tests, samples, build plugins/compiler tooling, Kotlin/Native distribution and
cinterop system libraries, Swift package binaries, embedded native libraries,
OS frameworks, services and optional model weights are outside this Gradle SBOM.
Use the separate [native/model inventory](native-components.json) and
[native review](../../docs/releases/native-dependency-review.md) for their scoped
evidence; neither file completes a transitive native SBOM or terms review.

The separate [offline notice-evidence collectors](../notices/README.md) retain
candidate license/notice bytes from hash-matched cached Maven and Apple native
archives. They preserve provenance and gaps without changing direct-only POM
license findings or concluding redistribution rights. Their generated bundles
are review inputs, not automatically packaged or approved release notices.

**PENDING:** bind generated inventory, schema-validation results and advisory
captures/reports to the actual release candidate after execution and review.
Commands and fixture tests alone do not establish that result.

The offline fixture suites run without Gradle, downloads or OSV access:

```sh
python3 -m unittest discover -s validation/dependencies -p 'test_*.py'
```

CI runs this command alongside the other offline tooling suites. It does not
perform a live advisory query or install the platform-specific schema tools.
