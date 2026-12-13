# Community launch kit

Use this kit to introduce **OnDevice AI `0.1.0-alpha2`**, collect early
integration feedback, and help developers find the right example. The release
is an experimental alpha; APIs and storage formats can change.

[Submission status and remaining steps](submissions.md) record the first batch
and prevent duplicate outreach.

> On-device and hybrid AI for Android, native Swift and Kotlin Multiplatform,
> installed through Maven Central or SwiftPM.

## Ready-to-use material

- [Channel-specific announcement drafts](announcements.md): Kotlin Slack,
  newsletters, Swift Community Showcase and a short social post.
- [Practical tutorial](tutorial.md): explain a study topic in native Android,
  SwiftUI or shared Kotlin, using the published alpha2 dependencies.
- [Early testing guide](early-testing.md): try one local feature and report
  installation, generation and cancellation through the integration feedback form.
- [Article review draft](dev-article.md): an unpublished version with absolute
  links, media and an explicit note about DEV's AI-content restrictions.
- [Example gallery](../../samples/README.md#see-the-examples): runnable source
  examples and downloadable recordings.
- [Platform quick starts](../../README.md#quick-start),
  [support scope](../support.md), and
  [release notes](../releases/alpha-release-notes.md).

## Choose one audience and one feature

| Audience | Lead with | Destination |
|---|---|---|
| Kotlin / KMP | Shared Kotlin APIs and a native iOS provider resolved by Gradle | [KMP quick start](../getting-started/kmp.md) |
| Android | Initialize once, generate from a coroutine, handle foreground/readiness | [Android quick start](../getting-started/android.md) |
| Native Swift | SwiftPM installation and a retained cancellable stream | [Swift quick start](../getting-started/swift.md) |

Disclose maintainer affiliation. Ask a specific question: **Which platform and
provider did you try, and where did installation or the first request become
unclear?** Direct reproducible problems to
[GitHub Issues](https://github.com/sirKings/ondevice-ai/issues). Include the
SDK version, OS, provider, expected behavior and a small synthetic example.

## Images and video

Use the [hero](../media/brand/hero.svg) for a project introduction. The
[SwiftUI recording](../media/demos/swiftui-chat.mp4) and
[CMP recording](../media/demos/cmp-chat.mp4) show real Apple on-device generation
in an iOS simulator, captured from the SDK-source examples. Their
[posters and GIFs](../media/README.md) are available for platforms that cannot
embed video.

The original Android feature-lab recording is a labelled scripted UI walkthrough; no language model
runs in that clip. Retain that qualification when sharing it. The recordings
do not establish physical-device eligibility, performance or model quality.
Native Swift's advanced feature wrappers are not a complete Codable/async
facade. PCC requires Apple's assigned managed entitlement; it is not the
provider shown in these recordings. See [media provenance](../media/README.md)
for the complete capture scope.

The later [real Qwen recording](../media/demos/android-qwen-real.mp4) uses the
historical SDK-source sample on a physical Pixel 9 Pro XL. A
[side-by-side video](../media/demos/android-apple-side-by-side.mp4) pairs it with
the Apple CMP example. Keep the independent-recording, different-prompt and
physical-device/simulator labels visible when sharing that composition.

## Distribution routes

| Route | Submission and current guidance |
|---|---|
| klibs.io | [Listing requirements](https://klibs.io/faq); check exact-version mirror availability and indexing before requesting a listing. |
| Swift Package Index | [Add a package](https://swiftpackageindex.com/add-a-package); use the public repository URL with `.git`. |
| Kotlin Slack | Check the selected channel topic, including `#feed`, and [usage guidelines](https://kotlinlang.org/docs/slack-code-of-conduct.html). Do not copy the same announcement across channels. |
| KMP Weekly | [Submit a link](https://kmpweekly.com/submit); declare original-author affiliation. |
| Kotlin Weekly | [Homepage link-submission form](https://kotlinweekly.net/); editorial selection is separate from sponsorship. |
| Android Weekly | [Link-submission form](https://androidweekly.net/#submit-stuff); inclusion is editorial. |
| Swift Community Showcase | [Category guidance](https://forums.swift.org/t/about-the-community-showcase-category/40043); focus on the Swift interface and avoid frequent repeat announcements. |
| iOS Dev Weekly | [Suggest a link](https://suggest.iosdevweekly.com/); use the Swift guide and disclose maintainer affiliation. |
| DEV | The [AI-content policy](https://dev.to/guidelines-for-ai-assisted-articles-on-dev) excludes AI-assisted promotion of programs. Keep the generated library article unpublished; disclosure alone does not establish eligibility. |

Check live rules before each submission. Keep one record per destination to
avoid duplicate submissions. Receiving a suggestion is different from an
editorial feature or a completed catalog listing. No sponsorship, paid ads or
additional CI is needed for this launch kit.

Hacker News requires authors to write their own posts and comments and prohibits
automated posting. This kit supplies no HN-facing copy; read the
[current rules](https://news.ycombinator.com/newsguidelines.html) before using it.

## First-month sequence and feedback

1. Verify catalog entries and submit missing-listing requests. Share one
   introduction in a suitable Kotlin community and suggest the project to the
   relevant newsletters.
2. Share the Swift-specific introduction and tutorial. Reuse a real-model clip
   with its platform and provider qualification.
3. Help developers complete their first integration. Fix recurring setup
   problems, then share a useful follow-up such as a reproducible downloaded-model
   walkthrough or a typed-output example.

The initial target is **10 external developers completing one integration**,
not a prediction of reach. Count voluntary reports of successful setup,
recurring installation problems, repeat use and contributions. Repository
traffic and stars are supporting signals; Maven downloads alone do not prove
adoption. Keep personal contacts and private prompts out of public tracking.
