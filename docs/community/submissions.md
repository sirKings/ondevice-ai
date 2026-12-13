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
| [iOS Dev Weekly](https://suggest.iosdevweekly.com/) | Swift quick-start guide, maintainer affiliation and a short pitch describing alpha2 SwiftPM integration | Form redirected to `/thanks` and displayed “Thank you!” Editorial decision pending. The maintainer supplied the required contact email for this submission; that address is omitted from this public record. |
| [Kotlin Slack #feed announcement](https://kotlinlang.slack.com/archives/C0BJ0GTE2/p1797144752406569) | Maintainer introduction, alpha2 status, Kotlin/Swift distribution, examples and media qualifications | Published once in `#feed` after checking its topic and description. Feedback is directed to GitHub Issues because the channel is for links rather than discussion. Verified the sent message and its permanent link. Slack workspace membership may be required to view it. |
| [Swift Community Showcase announcement](https://forums.swift.org/t/ondevice-ai-alpha-swiftpm-integration-for-mobile-on-device-inference/91646) | Swift-focused maintainer introduction, exact-version SwiftPM dependency, initialization, cancellation lifecycle and current Swift API limits | Published under `sirKings` in Community Showcase after reviewing its category guidance. Verified the topic page and rendered post, including both Swift code blocks and guide links. |
| [LinkedIn launch post](https://www.linkedin.com/posts/kingsley-nwankwo-111b5271_kotlinmultiplatform-androiddev-swift-ugcPost-7537785631645667328-4BIi/) | Maintainer-reviewed introduction and the 17.75-second side-by-side Qwen/Apple video | Published after explicit approval of the reviewed draft. Verified the permanent post page, published text and playable 17.75-second video. The clip labels physical Android and simulated iOS separately and identifies the independent recordings and different prompts. |
| [klibs.io request #646](https://github.com/JetBrains/klibs-io/issues/646) | `io.github.sirkings.ondeviceai:runtime:0.1.0-alpha2` in the official indexing-request format | Issue created and labelled `triaged`; no completed listing was verified in this batch. |
| [Swift Package Index request #16709](https://github.com/SwiftPackageIndex/PackageList/issues/16709) | `https://github.com/sirKings/ondevice-ai.git` through the official Add Package web form | The form applied `Add Package`, and its [bot confirmed](https://github.com/SwiftPackageIndex/PackageList/issues/16709#issuecomment-7667796451) creation of [PR #16710](https://github.com/SwiftPackageIndex/PackageList/pull/16710). The PR is open, awaiting review; no completed listing was verified. The earlier [API request #16708](https://github.com/SwiftPackageIndex/PackageList/issues/16708), whose [intake job was skipped](https://github.com/SwiftPackageIndex/PackageList/actions/runs/49077658060), was closed as a duplicate. |

The Kotlin, KMP and Android newsletter suggestions used the repository's current
README and example gallery. The iOS Dev Weekly suggestion used the published
Swift quick-start guide. No unpublished article was submitted. No feature badge
or endorsement has been added. No paid placement or newsletter subscription was
requested.

The community posts were published after the maintainer signed in through
Chrome. The Slack copy was adapted to its link-only topic; the Swift copy kept
two documentation/repository links and provided Swift-specific setup. The
announcements retain experimental status and model eligibility boundaries.
The signed-in Chrome session also allowed the Swift Package Index request to be
replaced through its official form, which applies the template label required
by its automation. Only the replacement request remains active.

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
records the separate exact-tag package checks. The catalog checks did not run
models or qualify physical devices. The later [real-model recordings](../media/README.md#android-and-apple-side-by-side)
have their own SDK-source scope and do not establish alpha2 artifact consumption.

## Prepared, not sent

| Destination | Ready material | Remaining step |
|---|---|---|
| DEV / blog | [Full tutorial](tutorial.md) and [unpublished review draft](dev-article.md) | DEV's [AI-content guidelines](https://dev.to/guidelines-for-ai-assisted-articles-on-dev) exclude AI-assisted articles promoting a program. The generated library article remains unpublished there. |

The [early testing guide](early-testing.md) and integration feedback issue form
provide a voluntary route for developers trying one published-package workflow.

## Follow-up

Check the existing requests before retrying. Confirm a catalog page or editorial
feature before marking it complete; avoid creating duplicate issues or repeated
newsletter suggestions. Both catalog requests remained pending at the follow-up
check on 13 December; no catalog listing was confirmed. Record public result
URLs here when available. Community
questions and integration feedback can be handled through
[GitHub Issues](https://github.com/sirKings/ondevice-ai/issues).

No externally reported successful integration count was established by this
batch. The first-month target remains ten voluntary reports of one working
integration. Keep private prompts, contacts, credentials and device identifiers
out of this public record.
