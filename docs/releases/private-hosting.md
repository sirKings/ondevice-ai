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
**19 Swift SDK tests** with exit 0 at **11:17:30 UTC on 8 December 2026**, using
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

Follow-up changes are in preparation to select installed **Xcode 27.2**, stop
Gradle daemons between framework generation and Swift execution, bound simulator
creation/boot/cleanup, and collect bounded diagnostics. A third hosted CI run
has **not started**. The hardened runner also passed **19 local Swift SDK tests**
at **11:52:16 UTC**, with successful owned-simulator shutdown and deletion.
All **38 Apple Python tests** passed, including seven lifecycle regressions that
exercise both shell callers with isolated fake system commands.
These local passes remain separate from hosted verification.

Independent acceptance compilation and local artifact staging now continue after
a simulator-test failure when native checks succeeded; consumers require a
successful staging/audit step. A failed test still fails the overall workflow.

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
