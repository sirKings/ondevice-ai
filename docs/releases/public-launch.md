# Public source launch candidate

This prepares the existing `sirKings/ondevice-ai` repository for public source
access. It does not announce an alpha package, change visibility, publish a tag,
upload Maven/SwiftPM binaries or resume paid CI.

The public-facing candidate includes the [README](../../README.md),
[draft alpha release notes](alpha-release-notes.md),
[experimental support scope](../support.md), [changelog](../../CHANGELOG.md)
and [security policy](../../SECURITY.md). Native Swift and KMP integrations remain
part of the intended scope. Unverified providers, hardware conditions and
missing production features are stated explicitly; packages remain unpublished.

## Exposure review and decision

The [preparation receipt](../../validation/releases/results/2026-12-10/public-launch-preparation.json)
records the exact reviewed source, remote Git refs and retained GitHub content.
Raw contacts, log candidates and local review material stay in ignored private
`build/public-launch-review-01/` evidence rather than this document.

The Git history contains personal author/committer name and email metadata.
Selecting `sirKings` as the public POM maintainer does not rewrite that history.
Making this existing repository public requires approval for that exposure.
No history rewrite, identity replacement or deletion has been performed.

GitHub also exposes Actions history and logs when a repository becomes public.
The source review therefore includes retained logs and PR content, with their
coverage limits recorded separately. See GitHub's
[visibility consequences](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/managing-repository-settings/setting-repository-visibility).
Making the repository private again cannot recall copies already obtained by
other people. The launch approval concerns source/history exposure; package
publication remains a separate step.

## Prepared transition

1. Freeze and review the exact candidate. Check local source/history, remote
   branch and PR heads, and the retained-log inventory. If any reviewed input
   changes, review that change before proceeding.
2. Stage the reviewed commits on private `main` with the CI skip instruction,
   then verify the remote SHA and private visibility. This preparation does not
   require another paid build.
3. Obtain approval to expose the existing source, author metadata and GitHub
   history. Keep the repository private if that approval is absent.
4. Change visibility only for the approved repository/candidate, then immediately
   follow the [private reporting transition](security-reporting-transition.md).
   Require successful setting readback; check the reporter entry point and
   maintainer notification readiness before describing the route as operational.
5. Update only the preparation-specific security-policy wording after those
   live checks. No synthetic report or advisory is authorized by this plan.
6. Review branch protection before accepting contributions. The observed browser
   state showed `main` unprotected; no protection rule has been added here.
   Keep release-signing credentials restricted to their existing manual workflow.

There is no automatic public launch, package upload or workflow dispatch in
these steps. Remaining native/source and terms review, protected-key signing,
final candidate CI and hosted package-consumer acceptance stay visible in
[alpha readiness](alpha-readiness.md).
