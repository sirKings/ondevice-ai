# Private vulnerability reporting transition

The selected reporting route is GitHub private vulnerability reporting for
`sirKings/ondevice-ai`, with maintainer account `sirKings`. No personal email or
response SLA is proposed. The source repository is now public and the GitHub
reporting setting is enabled. The
[public source launch receipt](../../validation/releases/results/2026-12-10/public-source-launch.json)
separates setting verification from the remaining reporter and delivery checks.

## Historical pre-transition observations

Read-only checks before the approved transition on 10 December 2026 confirmed
that the repository was private,
its default branch was `main`, and the authenticated `sirKings` operator had
repository admin permission. The private-reporting status endpoint returned 404.
GitHub documents this reporting feature for
[public repositories](https://docs.github.com/en/code-security/concepts/vulnerability-reporting-and-management/repository-security-advisories).
The feature was unavailable while the repository remained private. That earlier
404 observation is historical; it is not the post-transition setting status.

The repository subscription read also returned 404. That observation does not
verify security-alert subscriptions or email delivery preferences. GitHub's
[watching API](https://docs.github.com/en/rest/activity/watching#get-a-repository-subscription)
has token-type restrictions; notification readiness needs its own check. No
notification settings were changed during those checks. The
[security policy](../../SECURITY.md) must describe the actual verification scope.

Private local evidence is retained under
`build/public-launch-review-01/security/observed-state.json` and `plan.json`.
These contain selected settings metadata, not credentials or contact emails.

## Observed post-transition state

The maintainer explicitly approved public exposure of the existing source,
history and reviewed logs, and enabling private reporting. The transition was
performed on reviewed source `52c6e3a755108a1953d63a88834cf50f365765ac`:

- Repository visibility was confirmed as public.
- Reporting enablement returned HTTP 204; readback returned HTTP 200 with
  `enabled: true`.
- A signed-out browser showed **Report a vulnerability**. Following that link
  led to sign-in. This verifies the anonymous entry point, not an authenticated
  non-admin reporter form or a completed submission.
- The maintainer chose to leave notification preferences unchanged. Notification
  readiness remains unverified; no preference change was saved.
- No test report, draft advisory or end-to-end notification delivery test was
  performed. No personal contact email or account notification details are
  published here.

The reporting setting is enabled; a fully operational reporting process and
end-to-end delivery have not been established. The historical preparation
evidence remains unchanged, and the launch receipt records the newer state.

## Procedure and outstanding verification

Repository visibility and reporting enablement are separate operations. The
commands below document the prepared enable/readback procedure; the API steps
were completed as recorded above. Remaining UI and notification checks must not
be inferred from API success alone.

1. Confirm the expected repository is public and the operator still has admin
   permission. Stop if either condition is false:

   ```sh
   gh api repos/sirKings/ondevice-ai \
     --jq '{full_name, visibility, admin: .permissions.admin}'
   ```

2. Immediately enable private reporting and require HTTP 204:

   ```sh
   gh api --include --method PUT \
     -H 'Accept: application/vnd.github+json' \
     -H 'X-GitHub-Api-Version: 2026-03-10' \
     repos/sirKings/ondevice-ai/private-vulnerability-reporting
   ```

3. Read the setting back. Require HTTP 200 and `enabled: true`:

   ```sh
   gh api --include \
     -H 'Accept: application/vnd.github+json' \
     -H 'X-GitHub-Api-Version: 2026-03-10' \
     repos/sirKings/ondevice-ai/private-vulnerability-reporting
   ```

The [status endpoint](https://docs.github.com/en/rest/repos/repos#check-if-private-vulnerability-reporting-is-enabled-for-a-repository)
uses Metadata read permission with supported fine-grained tokens. The
[enable endpoint](https://docs.github.com/en/rest/repos/repos#enable-private-vulnerability-reporting-for-a-repository)
requires repository admin access and Administration write permission.
Do not broaden a credential or create a token as an automatic fallback.

4. Inspect [Report a vulnerability](https://github.com/sirKings/ondevice-ai/security/advisories/new)
   from an authenticated non-admin reporter view, without submitting anything.
   An owner/admin sees an advisory-authoring flow, which does not establish the
   external reporter experience. GitHub treats the reporting setting and
   `SECURITY.md` as
   [separate mechanisms](https://docs.github.com/en/code-security/how-tos/report-and-fix-vulnerabilities/report-privately).

5. If notification readiness is assessed later, verify the actual repository
   Watch and account delivery preferences. GitHub describes its notification
   prerequisites in
   its [notification guidance](https://docs.github.com/en/code-security/how-tos/report-and-fix-vulnerabilities/configure-vulnerability-reporting/configure-for-a-repository#configuring-notifications-for-private-vulnerability-reporting).
   The maintainer chose to retain existing preferences for this transition;
   this guide does not authorize changing them. Do not assume an inbox is
   monitored or promise a turnaround time.

6. Keep public policy wording aligned with the verified scope, and retain the
   setting/form/notification observations. Do not describe private reporting as
   fully operational or delivery-tested before the relevant checks pass.

No test report or draft advisory was submitted, and no test notification was
sent. A synthetic end-to-end delivery test would be a separate explicitly
authorized communication;
enabling the setting and viewing a form do not prove delivery.

## Proposed public policy wording

Replace only the preparation-specific reporting paragraphs after verification;
keep the existing privacy and integration guidance. Suggested wording:

> Report vulnerabilities privately through
> [GitHub's vulnerability-reporting form](https://github.com/sirKings/ondevice-ai/security/advisories/new).
> Do not put exploit details, credentials or private model inputs in public
> issues, pull requests or discussions. Include the affected module and version,
> platform/provider, a minimal reproduction using synthetic data, and impact.
>
> Only the current development branch receives fixes until a versioned support
> policy is published. No response or remediation SLA is committed. If the form
> is unavailable, open an issue asking only for a private contact route; include
> no vulnerability details.

The maintainer account is the public contact identity. This guide does not publish
an email address, create another contact channel, set a support window for an
unpublished alpha, or assert production certification.
