# Dependency preparation and Guava regression — 8 December 2026

The scoped dependency checks passed. Three known Guava advisories were found in
the initial graphs, and both optional Android adapters now export a
`33.7.2-android` minimum constraint. The repeated scan returned
`complete_no_known_advisories` for the 305 selected Maven coordinates at the
recorded query time. This does not establish complete security or legal clearance.

## Evidence

- [Stage receipt](receipt.json): configuration/source hashes, tasks, test counts,
  publication constraints, consumers, scan bindings and explicit limitations.
- [CycloneDX 1.6 SBOM](bom.cdx.json) and [inventory summary](summary.json):
  123 production configuration graphs across 19 library modules, with 2,164
  component instances and 1,132 artifact instances. Target/configuration graphs
  remain separate. Constraint edges are preserved in the source inventory and
  omitted from installation dependency edges. All 305 POMs were retrieved;
  298 have direct license declarations. The remaining seven have separately
  reviewed ancestor evidence in the [Maven license review](../../../../../docs/releases/maven-license-review.md).
- [Official schema validation](schema-validation.json): offline validation of
  the exact SBOM using locked upstream schemas and validator wheels, plus unique
  component and closed dependency reference checks. No URI format checker was
  installed; the stated format-checker scope is limited accordingly.
- [Initial advisory report](advisories-before-fix.json) and
  [patched advisory report](advisories.json): exact public Maven coordinate sets,
  returned IDs, severity metadata, request/response digests and timestamps.
  Both captured transcripts replayed exactly with network disabled. Full response
  captures remain local in ignored build storage; the receipt retains their
  digests. Timestamp comparison uses microseconds and cannot distinguish
  submicrosecond record changes.
- [Fresh staging audit](staging.json): 19 modules, 88 publications and 493
  selected files passed the bounded artifact/license/path audit. The selection
  digest is `4d865fc1d723b84a6f4730fa917dfbf007e2f718e2fde4b0381372dfae1a5d42`.
- [Pixel 9 Qwen regression](pixel-9-qwen.json): one actual-model method passed
  generation, native guided JSON through typed validation, visible cancellation,
  reuse and unload/reload with the patched dependency. Both owned test packages
  were removed without errors and all reservations released. Ordinary sample
  apps were preserved; Pixel 8 was untouched.

The physical phase took 17,378 ms. Its single ordinary generation first displayed
output after 609 ms and completed after 2,628 ms. These are functional regression
timings, not a repeated performance distribution or a replacement for the
[7 December sustained benchmark](../../../../device/results/2026-12-07/qwen-benchmark/README.md).

## Remediation and checks

The initial selected versions were `31.0.1-jre` in the ML Kit adapter and
`33.5.0-android` in LiteRT. The initial report retains
[CVE-2020-8908](https://github.com/advisories/GHSA-5mg8-w23w-74h3),
[CVE-2023-2976](https://github.com/advisories/GHSA-7g45-4rm6-3mm3) and
[CVE-2026-102554](https://github.com/advisories/GHSA-xxph-c9ww-hj94).
The last advisory lists `33.7.2-android` as patched. The constraints apply to
the two adapters' Android API scopes, propagate to their published API/runtime
metadata, and do not introduce Guava where no dependency requires it. They do
not force versions globally or affect JVM/iOS configurations.

Four independently resolved published-consumer graphs verified propagation:
LiteRT API correctly had no Guava dependency; LiteRT runtime and ML Kit API/runtime
selected the patched version. JVM execution and Android/KMP compilation consumers
passed against fresh staging. No ML Kit or cloud inference was performed.

Shared tests, ABI/style, migration and the existing 90% JVM coverage gate passed;
iOS simulator tests/device compilation and affected-adapter publication checks
also passed. Latest per-task XML reports contain 2,306 platform test executions,
with no failures, errors or skips. Common tests repeat across targets. Eight
offline Python suites passed 366 tests, including 65 dependency-tool tests.

## Scope and reproduction

The [maintainer guide](../../../../../validation/dependencies/README.md) documents
resolution, SBOM generation, official-schema validation, explicit OSV queries and
offline replay. The raw Gradle inventory remains under ignored
`build/release-dependencies/inventory.json`; its exact digest is in the receipt.
The exporter resolved the initial snapshot twice byte for byte from cache.

Maven graphs exclude build plugins, tests, sample dependencies, downloaded model
weights, OS frameworks and the internal native components bundled in external
artifacts. Consult the separate [native/model review](../../../../../docs/releases/native-dependency-review.md).
Direct POM declarations and ancestor evidence do not settle applicable notice,
service, redistribution or eligibility requirements. ML Kit GenAI has distinct
terms. Dependency locking, global verification, hosted CI, public metadata,
namespace/version, private reporting, complete native/notice/legal review and
remaining device criteria are still open. No source, package, tag or release was
published by this stage. Build-source hashes do not attest reproducible or
production-signed artifacts.

The subsequent [source snapshot review](../source-security.json) scanned exact
commit `ea3b599` and its source TAR locally, alongside reachable Git patch history.
It retained four matches at the same two previously reviewed prose locations;
the exact line bytes were reverified. No confirmed credentials were found within
that scope. Later receipt/docs commits are outside that scan execution.
