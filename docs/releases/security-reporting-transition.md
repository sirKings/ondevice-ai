# Private vulnerability reporting transition

The selected reporting route is GitHub private vulnerability reporting for
`sirKings/ondevice-ai`, with maintainer account `sirKings`. No personal email or
response SLA is proposed. This is a launch plan; it does not change visibility,
enable the setting or submit a report.

## Current checked state

Read-only checks on 10 December 2026 confirmed that the repository is private,
its default branch is `main`, and the authenticated `sirKings` operator has
repository admin permission. The private-reporting status endpoint returned 404.
GitHub documents this reporting feature for
[public repositories](https://docs.github.com/en/code-security/concepts/vulnerability-reporting-and-management/repository-security-advisories).
It cannot be described as enabled or verified here while the repository remains
private.

The repository subscription read also returned 404. That observation does not
verify security-alert subscriptions or email delivery preferences. GitHub's
[watching API](https://docs.github.com/en/rest/activity/watching#get-a-repository-subscription)
has token-type restrictions; notification readiness needs its own check. No
notification settings were changed. The current [security policy](../../SECURITY.md)
must retain its truthful preparation status until the live transition succeeds.

Private local evidence is retained under
`build/public-launch-review-01/security/observed-state.json` and `plan.json`.
These contain selected settings metadata, not credentials or contact emails.

## Launch sequence

Complete source/history review and obtain approval for the exact candidate's
public exposure first. A repository visibility change is separate from enabling
this reporting route. The commands below are prepared instructions and have
not been executed to change settings.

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

5. Have the maintainer verify repository Watch preferences: All Activity or
   Custom with Security alerts, with notifications enabled. Check the desired
   account delivery preferences as well. GitHub describes these prerequisites in
   its [notification guidance](https://docs.github.com/en/code-security/how-tos/report-and-fix-vulnerabilities/configure-vulnerability-reporting/configure-for-a-repository#configuring-notifications-for-private-vulnerability-reporting).
   This plan does not assume an inbox is monitored or promise a turnaround time.

6. Apply the public policy wording only after setting and route checks, and
   retain the setting/form/notification observations. Do not announce the launch
   or describe private reporting as operational before those checks pass.

No test report, draft advisory or notification has been sent. A synthetic
end-to-end delivery test would be a separate explicitly authorized communication;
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

The maintainer account is the public contact identity. This plan does not publish
an email address, create another contact channel, set a support window for an
unpublished alpha, or assert production certification.
