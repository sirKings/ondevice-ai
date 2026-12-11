# Public source launch

The maintainer approved public access to the existing
[`sirKings/ondevice-ai`](https://github.com/sirKings/ondevice-ai) source repository
and its reviewed history and logs. On 10 December 2026, visibility was changed
on reviewed commit `52c6e3a755108a1953d63a88834cf50f365765ac`. The
[launch receipt](../../validation/releases/results/2026-12-10/public-source-launch.json)
records the transition and its verification scope. This was a public source
launch; it did not publish an alpha package or tag, upload Maven/SwiftPM binaries
or resume paid CI. The later **11 December** package release is recorded in the
[publication receipt](../../validation/releases/results/2026-12-11/public-package-release.json).

The public-facing candidate includes the [README](../../README.md),
[alpha release notes](alpha-release-notes.md),
[experimental support scope](../support.md), [changelog](../../CHANGELOG.md)
and [security policy](../../SECURITY.md). Native Swift and KMP integrations remain
part of the intended scope. Unverified providers, hardware conditions and
missing production features are stated explicitly. Packages were unpublished at
the source launch; `0.1.0-alpha1` is now available through Maven Central and SwiftPM.

## Exposure review and decision

The [preparation receipt](../../validation/releases/results/2026-12-10/public-launch-preparation.json)
records the exact reviewed source, remote Git refs and retained GitHub content.
Raw contacts, log candidates and local review material stay in ignored private
`build/public-launch-review-01/` evidence rather than this document.

The Git history contains personal author/committer name and email metadata.
Selecting `sirKings` as the public POM maintainer does not rewrite that history.
The maintainer explicitly approved that existing metadata's public exposure,
together with the reviewed GitHub history and retained Actions logs. No history
rewrite, identity replacement or deletion was performed.

GitHub also exposes Actions history and logs when a repository becomes public.
The source review included retained logs and PR content, with their
coverage limits recorded separately. See GitHub's
[visibility consequences](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/managing-repository-settings/setting-repository-visibility).
Making the repository private again cannot recall copies already obtained by
other people. The launch approval concerned source/history exposure; package
publication had separate authorization and acceptance.

## Recorded transition and remaining checks

The exact candidate was reviewed and pushed to private `main` before the
approved visibility change. The final review covered source/history, remote
branch and PR refs, and retained GitHub content; regenerated PR merge refs were
reviewed separately. The source launch did not require another paid build.

Private vulnerability reporting was then enabled: the API returned HTTP 204,
and readback returned HTTP 200 with `enabled: true`. A signed-out browser showed
the reporting entry point, which led to sign-in. No authenticated non-admin
reporter form or submission was tested. The maintainer chose to leave
notification preferences unchanged; notification readiness remains unverified.
No notification preference change was saved during the transition.
See the [reporting transition](security-reporting-transition.md) for the precise
scope. The setting alone is not evidence of end-to-end delivery or a fully
operational reporting process. No test report or advisory was submitted.

Review branch protection before accepting contributions. The earlier browser
observation showed `main` unprotected; no protection rule was added by this
transition. Keep release-signing credentials restricted to their existing
manual workflow.

The later final candidate CI, protected-key signing and public package-consumer
checks passed within the scope of the 11 December receipt. Remaining
native/source, terms, security and broader platform qualification stay visible
in [alpha readiness](alpha-readiness.md).
