# Alpha2 community submission record

First outreach batch: **13 December 2026**. Project version:
**`0.1.0-alpha2`**. This record distinguishes a received suggestion, a pending
catalog request and an actual public listing or feature.

## Submitted

| Destination | Material sent | Observed result |
|---|---|---|
| [KMP Weekly](https://kmpweekly.com/submit) | Repository URL; original-author affiliation selected; optional email left blank | Form displayed “Link Submitted!” and said it would review the link for an upcoming issue. Editorial decision pending. |
| [Kotlin Weekly](https://kotlinweekly.net/) | Repository URL through the link-suggestion form | Form displayed “Thank you for your link submission!” Editorial decision pending. |
| [Android Weekly](https://androidweekly.net/#submit-stuff) | Repository URL through the link-suggestion form | Page displayed “Thanks for your link submission”. Editorial decision pending. |
| [klibs.io request #646](https://github.com/JetBrains/klibs-io/issues/646) | `io.github.sirkings.ondeviceai:runtime:0.1.0-alpha2` in the official indexing-request format | Issue created and labelled `triaged`; no completed listing was verified in this batch. |
| [Swift Package Index request #16708](https://github.com/SwiftPackageIndex/PackageList/issues/16708) | `https://github.com/sirKings/ondevice-ai.git` in the official add-package format | Issue created, but the required `Add Package` label was not applied. Its [automatic intake run](https://github.com/SwiftPackageIndex/PackageList/actions/runs/49077658060) skipped the add job. Pending intake correction or maintainer triage; this is not a completed listing. |

The three newsletter suggestions used the repository's current README and
example gallery, not an unpublished article. No feature badge or endorsement
has been added. No paid placement or newsletter subscription was requested.

## Catalog checks

Before submitting, neither catalog had a verified project listing. The
[klibs runtime status URL](https://klibs.io/package/io.github.sirkings.ondeviceai/runtime/0.1.0-alpha2/status)
was also missing, and Swift Package Index's official package list did not
contain this repository.

Google's Maven Central mirror served the exact alpha2
[runtime POM](https://maven-central.storage-download.googleapis.com/maven2/io/github/sirkings/ondeviceai/runtime/0.1.0-alpha2/runtime-0.1.0-alpha2.pom)
and [Kotlin tooling metadata](https://maven-central.storage-download.googleapis.com/maven2/io/github/sirkings/ondeviceai/runtime/0.1.0-alpha2/runtime-0.1.0-alpha2-kotlin-tooling-metadata.json).
The POM links to the GitHub repository, and metadata identifies Android, JVM and
ARM64 iOS device/simulator targets, satisfying the published klibs.io prerequisites.

The root Swift manifest passed `swift package dump-package` locally and declares
four library products. Existing [public alpha2 consumer evidence](../../validation/releases/results/2026-12-11/alpha2-package-release.json)
records the separate exact-tag package checks. No new public-package build,
model inference or physical-device qualification was performed for this outreach.

## Prepared, not sent

| Destination | Ready material | Remaining step |
|---|---|---|
| Kotlin Slack | [Introduction](announcements.md#kotlin-slack) | Sign in to the Kotlin workspace, verify the selected channel's topic, then send once. No authenticated Kotlin session was available during this batch. |
| Swift Community Showcase | [Swift introduction](announcements.md#swift-forums-community-showcase) | Sign in to Swift Forums and post in Community Showcase. No authenticated forum session was available. |
| iOS Dev Weekly | [Swift guide pitch](announcements.md#ios-dev-weekly); submission form prepared | The form requires a contact email. No private contact address was supplied to the form or submitted. |
| DEV / blog | [Full tutorial](tutorial.md) | Publish through the maintainer's chosen account with working absolute links. The article is currently hosted in this repository only. |
| LinkedIn / social | [Short introduction](announcements.md#linkedin-or-a-short-social-post) | Select the maintainer account and attach a qualified real-inference recording. No social post was sent. |

## Follow-up

Check the existing requests before retrying. Confirm a catalog page or editorial
feature before marking it complete; avoid creating duplicate issues or repeated
newsletter suggestions. Record public result URLs here when available. Community
questions and integration feedback can be handled through
[GitHub Issues](https://github.com/sirKings/ondevice-ai/issues).

No externally reported successful integration count was established by this
batch. The first-month target remains ten voluntary reports of one working
integration. Keep private prompts, contacts, credentials and device identifiers
out of this public record.
