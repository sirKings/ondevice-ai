# Local secret scanning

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
