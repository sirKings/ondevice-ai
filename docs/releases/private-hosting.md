# Private GitHub hosting

Recorded **8 December 2026**. The maintainer authorized creation of the private
[sirKings/ondevice-ai repository](https://github.com/sirKings/ondevice-ai), an
explicit push of reviewed `main` history and execution of hosted CI. Repository
identity, private visibility, `main` as the default branch and administrator
access were verified through the authorized GitHub CLI.

The first push contained **77 commits**, without force or tags. Its remote
`main` tip was verified as
[`dac73f251bc9e0b1bc6ede05534ec51498f1537b`](https://github.com/sirKings/ondevice-ai/commit/dac73f251bc9e0b1bc6ede05534ec51498f1537b).
Private repository links require authorized access; a connector's private-resource
404 did not establish that the repository was missing or public.

## Authorization and privacy scope

Earlier [alpha preparation](alpha-readiness.md), [local publishing](local-publishing.md)
and [changelog](../../CHANGELOG.md) statements that no source was uploaded or
upload was authorized describe their earlier local-only stage. This private-hosting
stage is a later, separately authorized action. Older receipts retain their
original source bindings and are not rewritten as evidence for a later commit.

The upload review of `b9779c3` covered 505 tracked files, 508 historical paths
and all 769 reachable blobs. The sole file above the initial 2 MiB content bound,
a 4,091,121-byte CycloneDX receipt, was reviewed separately within an 8 MiB bound.
No recognized credential candidate, tracked Firebase/signing configuration,
tracked-ignored file, private-home prefix or personal authorship-address literal
was found in the reviewed source. The fourteen 455–603-byte ONNX files are
authored fixtures; no trained model weights or app packages were identified.
The explicit `main` push did not select local Codex checkpoint refs or unreachable
objects.

A fresh local execution of pinned Gitleaks against the pushed source/history and
its archive retained the same **four reviewed benign prose matches**, without
suppression or a zero-match claim. The committed
[8 December source receipt](../../validation/releases/results/2026-12-08/source-security.json)
binds the earlier `ea3b5997` snapshot and its exact archive; it must not be
represented as a receipt for `dac73f2`. Retain a separate execution binding for
the later scan. These bounded checks do not establish complete security clearance.
The separate [private-hosting source receipt](../../validation/releases/results/2026-12-08/private-hosting-source-security.json)
now binds `7e6e90da` and its archive, retaining the four reviewed benign matches
without replacing either earlier source receipt.

The history contains personal author/committer metadata. It remains within the
private repository; a future public-visibility decision must explicitly consider
that exposure. No address is reproduced here, and no noreply identity or history
rewrite is implied. An address supplied for account lookup is not approved public
POM contact metadata.

## First hosted CI: failed

The first hosted [CI run](https://github.com/sirKings/ondevice-ai/actions/runs/48042354991)
completed with **FAILURE**. The Linux shared job passed all its checks. On Apple,
the native simulator tests, iOS device compilation and ABI step passed in
**921 seconds**, and framework synchronization passed in **70 seconds**.
Simulator creation then failed with CoreSimulator error **403, Incompatible
device** (exit **147**) before the Swift tests ran. The remaining Apple steps
were skipped. Those local or skipped suites are not hosted passes for this run.

The [workflow](../../.github/workflows/ci.yml) uses the official `xcode-27` Apple
runner label and `ubuntu-latest` for shared checks. Both jobs explicitly select
Python 3.12 and Temurin Java 25 plus Java 17; Java 17 remains the Gradle launcher
while Java 25 is available for declared toolchains. Android setup invokes
`$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager` explicitly and installs SDK
36/37.1 with build tools 36.0.0/37.0.0. The
[Swift companion runner](../../apple/scripts/test.sh) and
[Apple sample runner](../../samples/scripts/test-apple-samples.sh) bound simulator
`bootstatus` waiting to 180 seconds.

The simulator selector has since been fixed to cap the selected runtime's
major/minor version at the active SDK, check device compatibility bounds and
runtime support, and use the fixed iPhone 17 device choice for iOS 27 or later.
Local Apple tooling checks passed **31 Python tests**, including **17 new
selector tests**. An actual local `apple/scripts/test.sh` run then passed
**19 Apple framework tests** with exit 0 at **11:17:30 UTC on 8 December 2026**, using
active SDK **27.2** and simulator runtime **27.2**. This confirms the local fix;
it does not change the failed hosted conclusion. Commit `e2afda2` records the
simulator fix, Kotlin/Native compiler caching and the main-only push filter,
subsequently included in the second source revision below.

## Second hosted CI: failed

The second [CI run](https://github.com/sirKings/ondevice-ai/actions/runs/48048937473),
bound to source
[`f0c2f7459fa20cc4622a09f77d4330ac31dad8fa`](https://github.com/sirKings/ondevice-ai/commit/f0c2f7459fa20cc4622a09f77d4330ac31dad8fa),
also completed with **FAILURE**. Linux passed all checks: **383 offline Python
tests** and **eight successful Gradle invocations**. Apple native simulator tests,
device compilation and ABI checks passed, and the Kotlin/Native cache was saved.
Framework synchronization passed in **82 seconds**.

With active SDK **27.1**, the selector chose an **iOS 27.0 / iPhone 17** simulator.
Creation succeeded, but `bootstatus` exceeded its **180-second** deadline around
**11:37:51 UTC**, returning exit **124**. Unbounded cleanup then delayed process
exit until approximately **11:42:38 UTC**. The Swift SDK tests never started;
later Apple steps were skipped. Neither hosted run is a complete pass.

The published [runner image inventory](https://github.com/actions/runner-images/blob/main/images/macos/xcode-27-arm64-Readme.md)
lists installed Xcode 27.2 and iPhone 17 simulators on iOS 27.0 and 27.2; its
listed iOS 27.1 simulator is iPhone Duo. Selecting Xcode 27.2 aligns CI with the
passing local SDK/runtime 27.2 pair. The reported
[runner-images issue 14946](https://github.com/actions/runner-images/issues/14946)
provides relevant context, but is not established as this failure's root cause.

Follow-up changes for the third run selected installed **Xcode 27.2**, stopped
Gradle daemons between framework generation and Swift execution, bounded simulator
creation/boot/cleanup, and added bounded diagnostics. The hardened runner also passed **19 local Apple framework tests**
at **11:52:16 UTC**, with successful owned-simulator shutdown and deletion.
All **38 Apple Python tests** passed, including seven lifecycle regressions that
exercise both shell callers with isolated fake system commands.
These local passes remain separate from hosted verification.

Independent acceptance compilation and local artifact staging now continue after
a simulator-test failure when native checks succeeded; consumers require a
successful staging/audit step. A failed test still fails the overall workflow.

## Third hosted CI: sample deadline failure

The third [CI run](https://github.com/sirKings/ondevice-ai/actions/runs/48054391400)
completed with **FAILURE** on source
[`7e6e90daf520aefbfcff1bdd348668f342376b16`](https://github.com/sirKings/ondevice-ai/commit/7e6e90daf520aefbfcff1bdd348668f342376b16).
The [sanitized execution receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48054391400.json)
retains both jobs and all 45 reported steps, including the skipped post-action
step, plus metadata/log hashes. It contains no raw logs, source lines, contact
information or local paths.

Linux passed all **390 Python tests** across eight suites. Its log contains
**eight successful Gradle executions**, including the post-action cleanup run;
all seven workflow verification steps using Gradle passed. Apple native simulator
tests, device compilation and ABI checks passed. Swift companion execution reached
and passed the **19 core Swift SDK tests**. Both weight-free acceptance builds,
the local publication audit and all three isolated consumers also passed.

The historical 19-test figure covers the **10 Foundation constraint tests plus
9 Foundation Models backend tests**. The full Swift companion execution also
passed **11 ONNX and 22 LiteRT tests**, for **52 SDK cases**. The earlier receipt
retains its original subset count and is not rewritten.

The hosted artifact audit selected **19 libraries / 88 publications / 493 files**,
with zero findings within its bounded checks. Its selection manifest SHA-256 is
`9c4e8eece191cc4e9aa47411753975a73b482bb8a3b5fa65dc13333f69d72fe3`.
The Android consumer additionally verified the four separate published Guava
compile/runtime graphs. These results establish artifact consumption and test
fixture behavior, not live cloud or trained-model inference.

The sole failing verification step was the Apple sample runner. All **eight
native ChatModel tests** passed, and the foreground-cancellation UI case passed
in **98.455 seconds**. The second UI case was still typing when the whole-command
**600-second `xcodebuild` deadline** interrupted it around **12:27:51 UTC**,
ultimately returning exit **124**. No assertion failure was observed before the
timeout. The other two native UI cases did not start, and the CMP sample test
invocation was never reached. This is an incomplete sample run, not a completed
UI test failure or a passing sample suite.

The next local change raises only the sample `xcodebuild` budget to **1,200
seconds**; the SDK command remains **600 seconds** and simulator boot remains
**180 seconds**. All **38 local Apple Python checks** passed with the updated
budget expectation. That budget change was used for the fourth source revision
below. The third run's
successful independent steps do not override its overall failure.

## Fourth hosted CI, attempt 1: blocked before execution

The fourth [CI run's first attempt](https://github.com/sirKings/ondevice-ai/actions/runs/48062136064/attempts/1)
completed with **FAILURE** on source
[`6326e46e740519f70f12b2209c62a3c39c60d027`](https://github.com/sirKings/ondevice-ai/commit/6326e46e740519f70f12b2209c62a3c39c60d027).
Both jobs reported **zero steps**. All test, build, staging and consumer results
for attempt 1 are **NOT_RUN**; no source-code test failure was observed because
execution never started. The
[sanitized startup receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48062136064.json)
retains the run/job metadata, a categorized startup restriction and the private
input's hash. Detailed account diagnostics remain in ignored local evidence.

GitHub reported an account-level Actions restriction requiring maintainer review.
That review has been requested; no account settings were changed. Account details
are omitted from the committed receipt.

Separate [local sample verification](../../validation/releases/results/2026-12-08/apple-samples-local.json)
passed on source `6326e46e`: **8 native unit tests, 4 native UI tests and 2 CMP
UI tests**, for **14 passes with zero failures or skips**. Framework preparation
passed in **24 seconds**; the sample runner exited **0** and reported successful
shutdown and deletion of only its newly created simulator. These runs used
scripted/unavailable backend fixtures, with no trained-model or cloud inference.

The native suite recorded **four invalid-frame runtime warnings**; CMP recorded
**zero**. Their cause is not diagnosed, and follow-up remains open. The passing
test result is not a warning-free claim. Both summary files and both raw log
hashes were independently checked against the local receipt.

Those local passes do not change attempt 1's **NOT_RUN** test status. The
subsequent hosted execution is recorded separately below; documentation/evidence
updates remain distinct from test execution.

The existing `7e6e90da` source-security receipt still covers only that revision.
A separate local preflight for `6326e46e` retained the same four reviewed benign
prose matches; its ignored working evidence does not overwrite the earlier
receipt or establish complete security clearance.

## Fourth hosted CI, attempt 2: passed

[Attempt 2](https://github.com/sirKings/ondevice-ai/actions/runs/48062136064/attempts/2)
completed with **SUCCESS** for the same exact source
[`6326e46e740519f70f12b2209c62a3c39c60d027`](https://github.com/sirKings/ondevice-ai/commit/6326e46e740519f70f12b2209c62a3c39c60d027).
Both jobs succeeded. The
[separate successful-attempt receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48062136064-attempt-2.json)
retains all 45 reported job steps, API attempt/start/update fields, and input/log
hashes. The conditional cache-save step is recorded as **SKIPPED**. The API's
`updated_at` remains an update timestamp, rather than an invented completion time.
The failed first-attempt receipt is unchanged.

Linux passed **390 Python tests** across eight suites, all seven Gradle
verification steps and the post-action Gradle cleanup run. Apple native simulator
tests, iOS device compilation and ABI verification passed. All **52 Swift SDK
cases** passed: **11 ONNX, 22 LiteRT, 10 Foundation constraints and 9 Foundation
Models backend tests**. Samples passed **8 native unit tests, 4 native UI tests
and 2 CMP UI tests**. This gives **66 passed Swift cases**, zero observed test
failures or skips, and three successful `xcodebuild` test invocations. Workflow
step skips are recorded separately from test skips.

Both weight-free acceptance builds, the artifact audit and all three isolated
consumers passed. The audit selected **19 libraries / 88 publications / 493 files**,
with zero findings within its bounded checks and selection manifest SHA-256
`180c30594ab2e9c5d1e9b2a8cc059abf77fe6d5d6549fb9d993e5bf86587fe6a`.
The Android consumer's four separate published Guava graphs also passed.

The native sample still emitted **four invalid-frame runtime warnings**. Their
cause remains undiagnosed; success is not a warning-free claim. These are fixture,
simulator, compilation and artifact-consumption results, with no live cloud,
trained-model inference or physical-device acceptance. Later documentation-only
commits do not create another execution or change the tested source binding.

## Local-first hardening after the successful retry

The [CI policy](../../validation/ci/README.md) now keeps a small always-run
`validation` job for every configured push/PR. It runs the pinned
[source/history secret guard](../../validation/security/README.md) first, then
classifies committed changes and runs all offline tooling suites. Known
documentation/new-result changes skip the two expensive build jobs. Code,
configuration, security, workflow, license and uncertain comparisons keep both
jobs. Their existing verification commands remain intact. Each heavy job can
cancel its superseded full run; classified fast-path runs cannot cancel those
jobs or their validation prerequisite. Manual full verification defaults on.

Dependabot groups weekly non-major updates and limits open version-update PRs
to three per ecosystem. Existing PRs, major upgrades, security-update limits,
repository visibility and account settings are unchanged. Branch protection
must require `validation`; skipped heavy checks alone cannot enforce the guard.

All **464 offline tooling tests** passed locally, including **49 security** and
**33 CI-policy** checks. The [native sample comparison](../../validation/releases/results/2026-12-08/native-sample-runtime-warning.json)
also passed **8 unit + 4 UI tests** with zero recorded runtime warnings after
moving the Done button from the keyboard toolbar to a focus-dependent bottom
bar. The original-source control reproduced the warning; its underlying SwiftUI
cause remains unproven. The receipt binds the modified file bytes and base
revision, without claiming a committed-source run before that commit exists.
This stage uses fixture providers and newly owned simulators, with no physical
devices, trained weights or cloud calls. The full batch's hosted result follows;
documentation fast-path results belong to their own exact source revision.

## Fifth hosted CI: hardening batch passed

[Run 48087520542, attempt 1](https://github.com/sirKings/ondevice-ai/actions/runs/48087520542)
passed all three jobs on exact source
`02acc47c1adc02e07878d833dc3167a76a63b17d`. The
[sanitized receipt](../../validation/releases/results/2026-12-08/private-hosted-ci-48087520542.json)
binds the final run/jobs metadata, all three raw-log hashes and the separate
local pre-push guard report. The Linux guard passed before classification and
the nine Python suites: **33 + 43 + 38 + 188 + 8 + 16 + 24 + 49 + 65 = 464**
tests. Source changes selected both heavy jobs as intended.

All **52 Swift SDK cases** and **14 sample cases** passed: **66 observed cases**
and three `TEST SUCCEEDED` markers. The Apple raw log contains **zero invalid-frame
messages**. Hosted XCTest summary bundles were not retrieved, so no hosted
summary-warning count is claimed. All six weight-free acceptance build categories passed.
Staging/audit passed for **19 libraries / 88 publications / 493 files**, with no
scoped findings and selection manifest SHA-256
`a5aa416be2284177730b2a3a901cd961781c3d8f97d7d5cc08cc7980be197cd0`.
All three isolated consumers and the four published Guava graphs passed.

The separate local pre-push guard bound **523 tracked files / 88 locally reachable
commits** to four retained reviewed prose findings and zero unreviewed findings.
It is not a claim about uncommitted files, unavailable remote refs or complete
security. Later documentation/results commits differ from the tested source.
No live cloud, trained-model or physical-device inference was run, and public
visibility, signing, tags and package publication are unchanged.

## Hosted scope

Hosted CI runs source/tooling tests, simulator checks, weight-free acceptance
compilation and local artifact/consumer verification. It makes no cloud inference
or trained-model inference calls, downloads no trained model weights and connects
to no physical devices.
Ordinary build dependencies and the pinned native SDK can still download.

Dependabot opened four pull requests automatically. Their CI is separate from
the initial `main` run. Only verified duplicate push runs matching a pull-request
commit were cancelled; the matching pull-request runs were retained. The
workflow now limits push-triggered CI to `main` while retaining pull-request
CI; that change was not part of the first pushed commit.

This stage did not change public visibility, package publication, release tags,
signing or keys. Public release, registry namespace/version, disclosure setup,
remaining dependency/notice review and broader device acceptance remain separate
decisions and gates.
