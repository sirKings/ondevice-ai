# Local secret scanning

## Persistent fail-closed guard

Run the guard for every source change, including documentation and receipt-only
changes. It requires Python 3.12, Git, a complete non-shallow local repository,
and one of the pinned Darwin ARM64 or Linux x64 platforms:

```sh
python3 validation/security/guard.py \
  --repo . --revision HEAD --output build/security-guard/local-1
```

The output directory must be new; its parents are created when needed. The guard
downloads only the official public tool on a cache miss. It never uploads source
or findings, fetches Git history, runs model inference, or reads ignored and
untracked user configuration or model caches. A shallow checkout fails; CI must
use `fetch-depth: 0`. All locally available refs are scanned, so this scope is
limited by what the checkout actually fetched.

Use `--offline` after preparation to prohibit tool downloads. The default cache
is `validation/security/build/tool-cache`; `--cache DIRECTORY` selects another
local cache. Each platform has a separate cache entry. Every use rechecks the
archive, executable, README and MIT license against
[gitleaks-platforms.lock.json](gitleaks-platforms.lock.json); the executable is
checked again immediately before each scan. A tampered cache fails instead of
being silently replaced. HTTPS downloads require a full 200 response with exact
bounded size and SHA-256. Redirects must remain HTTPS. Tool extraction accepts
only the three pinned regular members, verifies their bytes, rejects links and
traversal, and atomically publishes a complete cache directory. Temporary files
are removed on failure. The official
[release assets](https://github.com/gitleaks/gitleaks/releases/expanded_assets/v8.30.1)
and [checksum manifest](https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/gitleaks_8.30.1_checksums.txt)
were independently checked for both platforms; the manifest digest is pinned.

Two scans must complete successfully:

1. All locally reachable Git patch history, including HEAD, root commits and
   merge diffs. Replacement objects and inherited Git/Gitleaks overrides are
   disabled; external diff and text-conversion helpers are disabled. Text diffs
   are forced so an attribute marking a historical file binary cannot hide it.
2. The exact selected commit's tracked tree. The guard creates a deterministic
   TAR directly from validated Git tree entries and blob bytes. `export-ignore`
   and `export-subst` cannot omit or rewrite content. Symlinks, submodules,
   malformed paths, missing blobs and oversized trees fail closed. This is a
   committed snapshot: local edits are not claimed as scanned. Reports bind the
   selected commit, tree, archive, file count, reachable commit set and refs.

Neither repository `.gitleaksignore`, inline `gitleaks:allow`, user configuration
nor a Gitleaks baseline can suppress guard findings. The pinned scanner's
embedded default rules and built-in allowlists still apply.

[reviewed-findings.json](reviewed-findings.json) records two previously reviewed
documentation lines. An exception requires the **exact rule, repository path,
and SHA-256 of the complete source line without its newline**. It accepts only a
single-line finding; moving the unchanged line is safe, while changing content,
rule, path or span requires review. There are no wildcard or regex exceptions.
Every reviewed finding remains in `report.json`, with its review evidence. The
local proof for commit `e573d129f6e20d13f779eea1808f0c8e7fe2b148` retained
two candidate and two historical prose matches: four reviewed findings passed,
with zero unreviewed findings. This is never reported as zero matches.
The later [committed-batch receipt](../releases/results/2026-12-08/private-hosted-ci-48087520542.json)
records a separate local scan of source `02acc47c1adc02e07878d833dc3167a76a63b17d`:
523 tracked files, 88 locally reachable commits, four retained reviewed findings
and zero unreviewed findings. Its hosted Linux guard step also passed; the local
finding counts are not represented as a retrieved hosted scanner report.
Exception changes require a deliberate source review, including the line in its
original historical blob or candidate blob. Do not add an actual credential to
this file to make the gate pass; remove/rotate it and address reachable history
through the repository's incident process.

Reports contain no matching text, secret values, authors, contact details or
absolute local paths. Unreviewed filenames are represented by their SHA-256,
preventing a hostile filename from leaking a value through scan output.
Scanner stdout/stderr are discarded. Metadata intermediates and the candidate
TAR live in a private temporary workspace and are removed after the run. The
final report also binds the guard, platform lock and reviewed-exception bytes
captured at the start. The JSON policies are parsed from those captured bytes;
any change to the guard or policy files before report publication fails closed.
Errors emit a closed code rather than raw exceptions. Reports are never
overwritten.

Exit codes are **0** for completed scans with no unreviewed findings, **1** for
retained unreviewed findings, and **2** for preparation, integrity, provenance,
timeout, scanner or report errors. Any nonzero result blocks the gate. A history
change during scanning also fails. `securityComplete` remains false: heuristics
are not proof that no secret exists. Dangling/reflog-only objects, uncommitted
files, unavailable remote refs, and nested archives beyond depth one are outside
the reported scope. The guard does not change or replace previous source-scan
receipts.

Run the offline guard and legacy normalizer checks without downloads, model
inference or scanner execution:

```sh
python3 -m unittest discover -s validation/security -p 'test_*.py'
```

## Legacy manual reporting

The existing CLI and receipt format below remain available for replaying older
evidence. They do not implement the new fail-closed review gate.

[gitleaks.lock.json](gitleaks.lock.json) pins the official Gitleaks **8.30.1**
Darwin ARM64 release, its archive/checksum hashes, source commit and MIT license.
The hashes come from the [official release assets](https://github.com/gitleaks/gitleaks/releases/expanded_assets/v8.30.1).
Upstream currently describes Gitleaks as feature complete with future security
patches only; see its [maintenance notice](https://github.com/gitleaks/gitleaks).
This workflow uses the rules embedded in the pinned version, with explicit
configuration and no local baseline or inline suppression.

`scan.py` prepares a metadata-only report template and normalizes two completed
scans. It does **not** download or execute Gitleaks. Review the pinned tool before
running the execution steps below. Scanning remains local; source code and
findings are not uploaded to a service.

## Prepare the approved tool

From the repository root, create a new private workspace under ignored `build/`:

```sh
security_work=validation/security/build/scan-1
python3 validation/security/scan.py --prepare "$security_work"
curl --fail --location --proto '=https' --tlsv1.2 \
  --output "$security_work/gitleaks.tar.gz" \
  https://github.com/gitleaks/gitleaks/releases/download/v8.30.1/gitleaks_8.30.1_darwin_arm64.tar.gz
printf '%s  %s\n' \
  b40ab0ae55c505963e365f271a8d3846efbc170aa17f2607f13df610a9aeb6a5 \
  "$security_work/gitleaks.tar.gz" | shasum -a 256 --check || exit 1
mkdir "$security_work/tool"
tar -xzf "$security_work/gitleaks.tar.gz" -C "$security_work/tool" gitleaks LICENSE
security_tool="$security_work/tool/gitleaks"
```

The official [MIT license](https://github.com/gitleaks/gitleaks/blob/83d9cd684c87d95d656c1458ef04895a7f1cbd8e/LICENSE)
stays beside the extracted executable. Preparation above downloads public tool
bytes only; the next steps execute that verified tool.

## Scan reachable history and the candidate archive

Set `candidate_source` to the exact source TAR archive intended for release.
Use an existing archive produced by the release workflow; this does not export
or publish a repository. The normalizer accepts TAR/TAR.GZ/TGZ files up to 512 MiB.

```sh
candidate_source=build/release/source.tar.gz
history_code=0
"$security_tool" git . --log-opts='--all --full-history -m' \
  --config "$security_work/gitleaks.toml" \
  --gitleaks-ignore-path "$security_work/empty.ignore" --ignore-gitleaks-allow \
  --report-format template --report-template "$security_work/report.tmpl" \
  --report-path "$security_work/history.jsonl" --redact=100 \
  --max-archive-depth=0 --max-decode-depth=2 --exit-code=42 --timeout=300 \
  --no-banner --no-color --log-level=fatal >/dev/null 2>&1 || history_code=$?

candidate_code=0
"$security_tool" dir "$candidate_source" \
  --config "$security_work/gitleaks.toml" \
  --gitleaks-ignore-path "$security_work/empty.ignore" --ignore-gitleaks-allow \
  --report-format template --report-template "$security_work/report.tmpl" \
  --report-path "$security_work/candidate.jsonl" --redact=100 \
  --max-archive-depth=1 --max-decode-depth=2 --exit-code=42 --timeout=300 \
  --no-banner --no-color --log-level=fatal >/dev/null 2>&1 || candidate_code=$?

python3 validation/security/scan.py \
  --repo . --candidate "$candidate_source" \
  --history-report "$security_work/history.jsonl" --history-code "$history_code" \
  --candidate-report "$security_work/candidate.jsonl" --candidate-code "$candidate_code" \
  --output "$security_work/report.json"
```

The template emits only location metadata, rule IDs, line numbers and
commit IDs. Secret values, matching source text, authors and commit messages are
omitted from both temporary and final reports; scanner console output is discarded.
Every finding starts as `needs_review`. Exit 1 from the normalizer means findings
require review; exit 2 means execution/report validation failed. Existing reports
are never overwritten. Review and resolve findings before release.
The normalizer validates supplied reports and exit statuses; it does not attest
which executable produced them. Preserve the reviewed tool-verification and
command execution evidence with the report.

This supplements the repository's bounded credential/weight recognizers. It adds
the pinned upstream secret rules and locally reachable Git patch history; it
does not cover dangling/reflog-only objects, uncommitted content outside the
candidate, nested archives beyond the selected depth, or every possible secret
format. Upstream rule heuristics and built-in allowlists still apply. A clean
result means no matches in these scopes, and keeps `securityComplete: false`.

Offline normalizer checks, without downloading or executing a scanner:

```sh
python3 -m unittest discover -s validation/security -p 'test_scan.py'
```
