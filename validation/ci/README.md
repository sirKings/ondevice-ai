# CI scope policy

Every configured `main` push, pull request and manual dispatch starts the cheap
Ubuntu `validation` job. After checkout and Python setup, it runs the
[committed-source/history secret guard](../security/guard.py) before the classifier
or offline Python tooling suites. A failed guard stops those later steps. It scans the
selected checkout commit and all locally reachable history after a full checkout;
documentation and receipt changes do not bypass it.
Checkouts do not persist Git credentials. Only validation fetches full history;
later commands need local Git objects or public dependency downloads, with no
authenticated Git operation after checkout and no added token/write permission.

The existing `shared-tests` and `apple-tests` jobs keep their verification commands.
They depend on successful validation and run when [scope.py](scope.py) requests
heavy verification. Job-level conditions intentionally mark the jobs as skipped
for a recognized fast path, rather than preventing the workflow from reporting
checks with top-level path filters. GitHub [treats skipped jobs as successful](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-jobs-with-conditions), so
require **`validation`** when configuring branch protection. Skipped heavy checks
are not substitutes for that guard/validation result.
This source change does not configure account or repository protection settings.

There is no workflow-wide cancellation or shared validation concurrency group.
Changes classified for the fast path do not acquire heavy-job concurrency groups,
so they cannot supersede older heavy jobs. Each heavy job has its own workflow/ref
group, allowing a newer full run to supersede it. PRs use the complete
merge-base-to-head diff: a docs-only follow-up within a code-changing PR still
requests full verification and may supersede earlier heavy jobs for that PR.
Cheap validation continues independently for each source SHA unless explicitly
cancelled.

The fast path permits only ordinary UTF-8, non-executable, non-symlink files:

- The explicit root/module/sample/validation documentation allowlist and Markdown
  under `docs/`.
- Newly added Markdown/JSON results in the existing result-directory patterns.
  Dated device/release trees require a valid date. JSON must parse without
  non-finite numbers or duplicate keys.

Edits/deletions of historical results, code, licenses, workflow/configuration,
security tooling and unknown paths require both heavy jobs. Renames are evaluated
as deletion plus addition, so moving code to a documentation name cannot hide the
code deletion. Changed file modes, non-text/oversized inputs, missing/shallow
history, unknown events and empty comparisons also require full verification.
The classifier reports only decisions/counts; it prints no filenames, source
content, account details or commit IDs.

Pull requests compare their head against the merge base with the target branch.
Pushes compare the event's previous and current commits. Neither path uses a
GitHub API call. A new branch or unavailable comparison falls back to full CI.
The classifier operates on committed blobs, independently of worktree contents.

Use **Run workflow → force_full=true** to verify a release candidate. Manual
dispatch defaults to full verification; without a safe event comparison it stays
full even when the checkbox is cleared. Force-full does not suppress the secret
guard or change any assertion, timeout or provider acceptance criterion.

Dependabot still checks Gradle and GitHub Actions weekly. Each ecosystem groups
minor/patch version updates and permits at most three open version-update PRs;
major upgrades remain separate. The [version-update limit](https://docs.github.com/en/code-security/reference/supply-chain-security/dependabot-options-reference#open-pull-requests-limit) does not cap security
update PRs. No auto-merge, existing-PR closure or repository/account change is
performed by this policy.

Run the policy tests locally:

```sh
python3 -m unittest discover -s validation/ci -p 'test_*.py'
```

Python 3.12 and Git are required. Static workflow tests also require Ruby's
standard-library safe YAML parser, without installing a Python package. They
parse shell commands and embedded
Python without executing build, simulator, network or GitHub operations.

Policy tests establish the classifier and workflow wiring; a hosted run is
separate evidence. Receipt classification does not revalidate device results or
grant release approval, and secret scanning does not establish complete security.
