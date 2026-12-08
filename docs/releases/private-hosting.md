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
it does not change the failed hosted conclusion. Commit `e2afda2` records the simulator fix, Kotlin/Native compiler caching and
the main-only push filter. A second hosted CI run has not yet started.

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
