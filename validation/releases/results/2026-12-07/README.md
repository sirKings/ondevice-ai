# Local release preparation — 7 December 2026

These receipts record completed local preparation. No repository, package or
release was published.

- [Local checks](local-checks.json): shared, native, ABI, style, migration and
  coverage gates; 2,306 platform test executions with no failures, errors or
  skips, plus 301 offline Python tests. Common tests repeat across targets.
  Standalone JVM, Android and KMP consumers resolved the staged publications.
- [Staged artifact audit](staging.json): 19 library modules, 88 publications and
  493 metadata-selected files. The bounded audit passed after correcting native
  source paths and license packaging; it does not clear transitive licenses or
  dependency vulnerabilities. See the [artifact review](../../../../docs/releases/staged-artifact-review.md).
- [Source review](source-security.json): verified Gitleaks 8.30.1 scanned frozen
  source snapshot `e18bb6296b058ec4b614d456ec2df15d729ecc38`, its exact plain TAR
  and reachable Git patch history locally. Four matches at two prose locations
  were independently classified as non-secret documentation. Matches are
  preserved, without source values, authors or rule suppressions.

The source archive SHA-256 is
`48ea9d206348d55d187a68d69a5dcb257627dba3b951a1b672cd025fddd151f7`.
It contains the source and preceding evidence at that commit. This receipt and
later documentation commits are outside that archive and scan execution.
The tool and reports stayed local. A separate synthetic, nonfunctional pattern
verified archive traversal; no credential was issued or used by that control.

Maven staging, source scanning, device APK receipts and consumer compilation are
separate checks, with their own byte/source bindings. They are not signed
public-release provenance. Hosted CI, public metadata/namespace/version,
verified private vulnerability reporting, dependency legal/vulnerability review,
SBOM and broader device acceptance remain open. Consult the
[release checklist](../../../../docs/releases/alpha-readiness.md) and
[physical-device results](../../../device/results/2026-12-07/README.md).
