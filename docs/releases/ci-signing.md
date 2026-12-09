# Manual library release signing in CI

The pipeline has two explicit stages. Ordinary push/PR builds do not prepare a
release candidate or receive signing secrets. Signing retains a verified local
candidate as a short-lived Actions artifact; it does not upload to Maven Central,
create a GitHub release/tag, change repository visibility or grant legal clearance.

## Prepare and review an unsigned candidate

Run **Source preflight** manually on the reviewed commit before spending hosted
Apple build time. It uses one short Ubuntu job to check clean source and the
retained ONNX notice bytes, without building or uploading a candidate. A passing
preflight does not replace full CI or authorize signing.

**Apple simulator preflight** checks the selected hosted runtime and an owned
simulator without compiling the SDK. Run it before another full producer when
simulator startup is failing. Simulator isolation is restricted to ephemeral
GitHub-hosted macOS runners; local scripts continue to manage only their own
devices. Full CI still has to pass its actual SDK and sample tests afterward.

After the reviewed source is committed and available on `main`, run **CI** using
`workflow_dispatch`, with `force_full=true` and `prepare_release_candidate=true`.
The new option defaults to false. This reuses the existing macOS verification
job rather than introducing another automatic native build. It requires clean
committed source before and after the documented alpha staging step, in a fresh
checkout pinned to the run's commit. The earlier test checkout must retain that
commit and unchanged tracked files. Its diagnostic records counts and filename
hashes without exposing filenames or contents; untracked files remain
in the test checkout and do not enter the candidate checkout.

After all producer checks succeed, download the artifact named
`ondevice-ai-unsigned-RUN_ID-RUN_ATTEMPT`. It contains exactly:

```text
candidate.json
review/unsigned-review.zip
review/plan.json
review/audit.json
```

Review the plan, coordinates, payloads, source revision and remaining release
gates. The run summary reports the plan SHA-256; independently compare it with
the downloaded `review/plan.json`. The digest is an integrity identifier, not an
automatic release approval. Candidate metadata binds the source SHA, run ID,
attempt, policy and all three review files. Retention is three days and upload
compression is disabled for the already compressed ZIP.

The expected first-alpha identity and public certificate are committed in
[signing-policy.json](../../validation/releases/signing-policy.json) and
[keys/sirkings.asc](../../validation/releases/keys/sirkings.asc). Only the
public certificate belongs in Git. The full primary fingerprint is
`0D8D02AEC66DDFAE6FC4555AA6D356AE5677F8F8`.

## Configure the protected signing environment

Create a GitHub Actions environment named `release-signing`, restricted to the
selected branch `main`. Add required reviewers where the repository plan permits
them. GitHub limits environment secrets and review protections for private
repositories by plan; check the actual account capabilities before connecting
credentials. Do not replace this boundary with PR-visible secrets. See
[GitHub environment protection and availability](https://docs.github.com/en/actions/reference/workflows-and-actions/deployments-and-environments).

The environment needs only two signing secrets:

- `MAVEN_SIGNING_KEY`: the ASCII-armored, passphrase-protected private release key.
- `MAVEN_SIGNING_PASSWORD`: its nonempty passphrase.

Set these yourself in the GitHub UI or a local Terminal. Never paste either into
chat, source files, build properties or command arguments. Protect and check your
offline backup and revocation certificate before relying on this key for releases.

With the GitHub CLI authenticated locally and the environment already configured,
first check access **before exporting any private-key material**:

```sh
gh api user --jq .login
gh api repos/sirKings/ondevice-ai/environments/release-signing \
  --jq '{name, deployment_branch_policy}'
gh api repos/sirKings/ondevice-ai/environments/release-signing/deployment-branch-policies \
  --jq '[.branch_policies[] | {name, type}]'
gh api repos/sirKings/ondevice-ai/environments/release-signing/secrets/public-key --silent
```

The deployment policy must use custom rules allowing only the `main` branch,
and all commands must succeed. The last endpoint serves GitHub's encryption key
for environment-secret storage; it is separate from the OpenPGP release key.
A 404 can mean that the environment is missing or inaccessible to the CLI.
Check the authenticated account, private-repository permissions and plan support
before retrying. Creating the environment alone does not select `main`: add an
explicit branch rule in its **Deployment branches and tags** settings.

On 8 December, the first secret setup failed because this repository had no
environments. The environment was subsequently created with only the `main`
branch allowed, and the encryption-public-key endpoint was verified successfully.
The [configuration receipt](../../validation/releases/results/2026-12-08/signing-environment.json)
records this settings-only change. Secret values remain a separate local step.

The maintainer subsequently completed that local step. A
[metadata-only check](../../validation/releases/results/2026-12-08/signing-secrets.json)
confirmed both expected secret names and the unchanged `main`-only restriction.
Their values cannot be retrieved from GitHub and have not yet been validated by
a real signing run. A successful full candidate producer and hosted real-key
signing proof remain pending. Paid hosted runs are stopped while local artifact
preparation continues; the required release checks remain in place.

After those checks pass, these commands transfer the encrypted private export
directly to its secret:

```sh
set -o pipefail
gpg --no-options --homedir "$HOME/.ondevice-ai-release-signing" \
  --armor --export-secret-keys 0D8D02AEC66DDFAE6FC4555AA6D356AE5677F8F8 \
  | gh secret set MAVEN_SIGNING_KEY --repo sirKings/ondevice-ai --env release-signing

gh secret set MAVEN_SIGNING_PASSWORD --repo sirKings/ondevice-ai --env release-signing
```

GnuPG handles its local passphrase prompt; the second command prompts for the
secret value locally. These are maintainer actions, not commands the preparer has
run. They require no temporary private-key file in the repository. A Sonatype
publisher token is separate and is not used by this signing-only workflow.
[GitHub secret input documentation](https://docs.github.com/en/actions/how-tos/write-workflows/choose-what-workflows-do/use-secrets)
describes environment-scoped secret storage.

## Optional one-job local Apple verification

When hosted simulators cannot start, the manual CI input `apple_runner` can use
`local_ephemeral`. The default stays hosted. Local scheduling is restricted to
manual `main` runs in this repository and a custom label containing the complete
source SHA. It runs the same required Apple checks; Linux verification and
protected release signing stay on hosted Ubuntu. Local test scripts manage only
their own simulators. The operator utility restricts this fallback to the private
repository during release preparation.

The [operator utility](../../validation/ci/local_apple_runner.py) prepares an
offline plan with a pinned official runner artifact, a private work directory,
one-job registration and no OS service. Preparation neither registers nor starts
a runner:

```sh
python3 validation/ci/local_apple_runner.py prepare \
  --source-sha "$(git rev-parse HEAD)" \
  --output "$PWD/build/local-apple-runner-review"
```

Review the plan and its SHA-256 before approving execution. Registration connects
this Mac to GitHub to execute the reviewed repository job with this macOS
account's permissions. The listener accepts one job, and cleanup targets only its
recorded runner ID. This does not authorize
publication or provide signing/provider credentials to the local producer.

## Run signing only after candidate review

Run **Release signing (manual)** on the same `main` commit as the producer. Supply
the producer run ID, its run attempt and the complete lowercase plan SHA-256 you
reviewed. If `main` has advanced, prepare/review a candidate for the new commit;
the signer rejects a candidate from another revision.

Before signing, the workflow checks the successful same-repository manual CI
producer, branch, commit, run attempt, artifact ID, expiry and metadata before and
after download. It downloads one immutable artifact ID. The pinned download
action explicitly fails on a transport digest mismatch; the candidate checker
also validates the actual envelope against the reviewed plan and frozen bytes.
The offline metadata checker itself does not claim to hash the outer transport
archive. No content from the downloaded candidate is executed as a script.

The signing step runs only the isolated core Gradle signing project in
[signer](../../validation/releases/signer), using in-memory keys. It prewarms
without secrets, has no application build scripts/dependencies/repositories,
uses private external caches, disables build/configuration caches and dump files,
and discards child output. The runner removes inherited JVM options and provider
tokens. Only this step receives the signing credentials. Successful signing
alone is insufficient: the public-only batch verifier must validate every exact
expected payload signature, full primary fingerprint and current key/signature
lifetimes against unchanged inputs.

Only then is `ondevice-ai-signed-RUN_ID-RUN_ATTEMPT` retained for three days. It
contains the workspace, public certificate, candidate metadata and verification
receipt. No private key, passphrase, Gradle cache or raw API response is included.
The recorded `uploadReady` and publication-authorization controls stay false.

## Local verification scope

Cheap validation parses both workflows and tests the producer/approval/secret
boundaries. Real standalone Gradle signing has an explicit opt-in fixture:

```sh
ONDEVICE_TEST_GRADLE_SIGNER=1 python3 -m unittest discover \
  -s validation/releases -p 'test_gradle_signer.py'
```

This requires the cached pinned Gradle distribution, a compatible JDK and GnuPG.
It uses disposable encrypted TEST-ONLY keys. Ordinary cheap CI explicitly skips
that build-tool integration to avoid repeated wrapper downloads/build startup;
it still runs the policy, API, candidate, runner and public-verifier tests.
The full local acceptance signs/verifies copies of all 581 frozen payloads with
a TEST-ONLY key. It verifies local components and bytes, not live hosted Actions,
real-key possession, environment configuration or Maven Central acceptance.

The [8 December receipt](../../validation/releases/results/2026-12-08/ci-signing.json)
binds the tested source, workflow/action pins and local acceptance results. It
records 744 passing tests and one explicitly skipped integration case in the
cheap aggregate, plus the separate 581-payload encrypted TEST-ONLY acceptance.
No real private-key export, remote secret setup, hosted run or publication was
performed while preparing this workflow.

## Recorded validation

The first hosted attempt passed the library, sample and consumer checks but
stopped before alpha staging at its combined commit/cleanliness check. The
[failure receipt](../../validation/releases/results/2026-12-08/hosted-candidate-source-gate.json)
records that the original error did not identify the affected paths. The separate
checkout preserves strict candidate checks without resetting the test tree or
adding broad ignore rules. A successful full producer remains required.

The recovery passed a local build of all 581 alpha payloads from an isolated
committed checkout, clean before and after staging, followed by the artifact
audit and candidate checks. All 12 offline tooling suites passed (754 tests,
one explicit opt-in skip). The
[local validation receipt](../../validation/releases/results/2026-12-08/candidate-checkout-recovery.json)
distinguishes this evidence from hosted CI and real-key signing.

A subsequent producer stopped in the native sample's first UI test because
typing began without keyboard focus, before inference. The test helper now waits
for an editable prompt and visible keyboard, handles only the known first-use
keyboard tutorial, and checks the entered text. It types once and retains every
cancellation assertion. Local verification passed 12 native and two CMP tests;
the final native run observed and recovered a missed first tap. The
[failure](../../validation/releases/results/2026-12-09/hosted-candidate-ui-focus.json)
and [local verification](../../validation/releases/results/2026-12-09/ios-focus-guard.json)
receipts preserve the scope and remaining hosted/signing checks.

After the sample fix, the safe diagnostic identified two tracked ONNX notice
rewrites. The provider archive uses CRLF bytes while the old Git blobs contained
LF bytes; a local clean status had concealed the difference. The narrow text
attributes now preserve the original pinned bytes, and SDK preparation verifies
them without rewriting source. The
[diagnostic receipt](../../validation/releases/results/2026-12-09/hosted-candidate-onnx-notices.json)
records the exact affected paths and the unchanged release gates.

Two later Apple attempts stopped at the 180-second simulator readiness boundary,
before Swift test execution. Their remaining diagnostic builds were cancelled
after the known failure, and the retry reused the passed Linux checks. The
[startup receipt](../../validation/releases/results/2026-12-09/hosted-simulator-startup.json)
records both attempts. Phase isolation and a small bootstrap preflight help
diagnose runner startup; they do not establish the cause or waive test failures.

The later [manual run](https://github.com/sirKings/ondevice-ai/actions/runs/48407409702)
(attempt 1, source `4bf6817`) was rejected before every job step by an
account-level Actions budget restriction. Apple and shared checks were skipped.
The approved temporary Apple runner accepted no job; its exact owned registration
and private working directories were removed. No candidate was uploaded and no
real-key signing started. The
[pause receipt](../../validation/releases/results/2026-12-09/hosted-budget-stop.json)
records this interruption separately from test failures. Paid hosted runs remain
stopped. The [local preparation receipt](../../validation/releases/results/2026-12-09/local-alpha-preparation.json)
binds the fresh selected-alpha stage, unsigned audit and passing JVM, Android,
KMP and Apple KMP consumer checks. The complete hosted candidate and real-key
signing proofs remain pending.
