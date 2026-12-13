# Community announcement drafts

Copy for the `0.1.0-alpha2` community launch. Check the channel's current rules
and update release links before reusing it for a later version. Submission
status belongs in the [launch checklist](README.md), not in these drafts.

## Shared facts and media

- **Project:** [OnDevice AI](https://github.com/sirKings/ondevice-ai).
- **Status:** experimental alpha, `0.1.0-alpha2`; APIs and storage formats may change.
- **Distribution:** Maven Central for Kotlin/Android/KMP; the same repository's
  SwiftPM package for native Swift. KMP iOS uses Gradle dependencies without SwiftPM.
- **Best launch media:** the [SwiftUI recording](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/demos/swiftui-chat.mp4?raw=true)
  and [Compose Multiplatform recording](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/demos/cmp-chat.mp4?raw=true)
  show actual Apple on-device responses in an iOS simulator, captured from the
  SDK-source examples. They do not establish physical-device eligibility,
  performance or exact public artifact-byte verification.
- **Android recording:** the [feature-lab recording](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/demos/android-lab.mp4?raw=true)
  is a permanently labelled scripted UI walkthrough. No language model runs in
  that clip. Keep that qualification whenever sharing it.
- **Real Android model:** the [Qwen recording](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/demos/android-qwen-real.mp4?raw=true)
  shows Qwen2.5-1.5B-Instruct INT8 on a physical Pixel 9 Pro XL through LiteRT-LM.
  The [side-by-side version](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/demos/android-apple-side-by-side.mp4?raw=true)
  pairs it with the Apple CMP recording. Keep the different-prompt,
  independent-recording and simulator labels visible. The Android build is a
  historical SDK-source example, not a fresh alpha2 package-consumer build.
- **Boundaries:** native Swift has a stream callback bridge; structured output,
  sessions and retrieval remain Kotlin-first. Actual model eligibility applies.
  PCC is a separate remote provider requiring Apple's assigned managed entitlement;
  successful entitled PCC inference is not part of the recorded acceptance evidence.
- **References:** [support scope](https://github.com/sirKings/ondevice-ai/blob/main/docs/support.md)
  and [media provenance](https://github.com/sirKings/ondevice-ai/blob/main/docs/media/README.md).

## Kotlin Slack

Check the topic and additional rules of the selected channel before posting.
Use one suitable announcement channel rather than copying this across channels.

> I'm sharing OnDevice AI, an open-source library for on-device and explicitly
> authorized cloud AI in Android, native Swift and Kotlin Multiplatform apps.
>
> The experimental `0.1.0-alpha2` is on Maven Central and SwiftPM. KMP iOS resolves
> its native provider through Gradle, without an app-side SwiftPM dependency.
> Shared Kotlin APIs cover streaming and cancellation, typed output, conversation
> context and local retrieval. Providers include system models and app-managed
> downloaded models; actual device/model eligibility still applies.
>
> The repository has Android, SwiftUI and Compose Multiplatform examples. The
> SwiftUI/CMP recordings show actual Apple on-device responses in a simulator;
> the Android UI recording is explicitly scripted.
>
> I'd welcome feedback through the repository's GitHub Issues: which
> platform/provider did you try, and where did setup become unclear?
>
> [Repository and quick starts](https://github.com/sirKings/ondevice-ai#quick-start)
> · [Examples](https://github.com/sirKings/ondevice-ai/blob/main/samples/README.md)

## KMP Weekly

Suggested link:
<https://github.com/sirKings/ondevice-ai>

Suggested title: **OnDevice AI: on-device and hybrid AI for Kotlin Multiplatform**

> OnDevice AI is an Apache-2.0 experimental library for mobile inference,
> structured output, conversation context and local retrieval. Alpha2 is
> published on Maven Central, including native iOS adapters resolved through
> Gradle. The repository includes a Compose Multiplatform example and separate
> native Android and Swift examples. Cloud providers require explicit
> authorization. The author is seeking early integration feedback.

Declare original-author affiliation in the submission form.

## Kotlin Weekly

Suggested link:
<https://github.com/sirKings/ondevice-ai>

Suggested title: **OnDevice AI `0.1.0-alpha2` — mobile AI with shared Kotlin APIs**

> An open-source Kotlin Multiplatform library for streaming local inference,
> bounded cloud fallback, `kotlinx.serialization`-based structured output,
> conversation context and local retrieval. Kotlin consumers install alpha2
> from Maven Central; native Swift uses SwiftPM. Includes platform quick starts
> and Android, SwiftUI and Compose Multiplatform examples. Experimental APIs;
> device/model requirements and provider limitations are documented.

## Android Weekly

Suggested link:
<https://github.com/sirKings/ondevice-ai/blob/main/docs/getting-started/android.md>

Suggested title: **OnDevice AI: a Kotlin API for mobile inference and shared AI features**

> OnDevice AI's experimental alpha2 offers application-startup initialization,
> streaming/cancellation, typed output and shared conversation/retrieval APIs.
> Android apps can use eligible ML Kit system models or explicitly loaded LiteRT
> models, with optional explicitly authorized Gemini integration. Install the
> runtime and selected adapter from Maven Central. The Android guide covers
> foreground lifecycle and model readiness; these are application-owned concerns.

Use the Android guide as the submission link. If attaching the existing Android
video, describe it as a scripted UI walkthrough, not an inference demonstration.

## Swift Forums Community Showcase

Suggested title: **OnDevice AI alpha: SwiftPM integration for mobile on-device inference**

> I'm sharing OnDevice AI, an Apache-2.0 library with a native Swift integration
> for mobile AI. The experimental `0.1.0-alpha2` is available through SwiftPM
> from the existing repository, with prebuilt framework artifacts.
>
> Add the package and select the `OnDeviceAIApple` product:
>
> ```swift
> .package(
>     url: "https://github.com/sirKings/ondevice-ai.git",
>     exact: "0.1.0-alpha2"
> )
> ```
>
> Initialize once during application startup:
>
> ```swift
> import OnDeviceAI
> import OnDeviceAIApple
>
> OnDeviceAi.shared.initialize(
>     provider: AppleProviders.onDevice(),
>     maxOutputTokens: 128,
>     policy: RoutingPolicyKt.localOnly(maxAttempts: 2, safetyMarginTokens: 64)
> )
> ```
>
> The [Swift quick start](https://github.com/sirKings/ondevice-ai/blob/main/docs/getting-started/swift.md)
> supplies a retained view model using the cancellable stream callback bridge.
> Actual Foundation Models generation needs iOS 26+, eligible Apple Intelligence
> hardware/settings and a ready model. The iOS 17 deployment target alone does
> not establish eligibility. Downloaded-model providers are separate products.
>
> The shared runtime is written in Kotlin. Its structured-output, session and
> retrieval features are Kotlin-first; this release does not expose a complete
> Swift Codable/async facade for those features.
>
> The [SwiftUI source example and recording](https://github.com/sirKings/ondevice-ai/blob/main/samples/ios/README.md)
> show an actual Apple on-device response in an iOS simulator. That is separate
> from physical-device qualification and the public package-consumer checks.
>
> I'd appreciate feedback on SwiftPM setup, the stream cancellation lifecycle,
> and the Swift-facing API. Please include the version, platform/provider and a
> small synthetic reproduction when reporting an issue.
>
> [Repository](https://github.com/sirKings/ondevice-ai)
> · [Support scope](https://github.com/sirKings/ondevice-ai/blob/main/docs/support.md)

## iOS Dev Weekly

Suggested link:
<https://github.com/sirKings/ondevice-ai/blob/main/docs/getting-started/swift.md>

Suggested title: **Using OnDevice AI from native Swift with SwiftPM**

> This open-source library has an experimental SwiftPM integration for mobile
> inference, backed by a shared Kotlin core. The Swift guide demonstrates
> application-startup initialization and a retained, cancellable streaming view
> model using Apple's on-device provider. A SwiftUI source example includes an
> actual simulator inference recording. Alpha2 is prebuilt for Swift consumers;
> model eligibility and the current Swift API boundaries are documented.

Declare that the submission comes from the project's maintainer. Inclusion is
editorial; submitting is not an endorsement or promise of publication.

## LinkedIn or a short social post

> I'm opening up OnDevice AI for early integration feedback.
>
> It brings mobile on-device and explicitly authorized cloud inference to
> Android, native Swift and Kotlin Multiplatform, with shared Kotlin features
> for typed output, conversation context and local retrieval.
>
> The experimental `0.1.0-alpha2` is available on Maven Central and SwiftPM.
> KMP iOS uses Gradle dependencies. There are Android, SwiftUI and Compose
> Multiplatform examples, plus platform-specific setup guides.
>
> If you're building a mobile AI feature, try one workflow and tell me where
> integration becomes difficult. Device/model requirements and current alpha
> limitations are documented.
>
> https://github.com/sirKings/ondevice-ai
>
> #KotlinMultiplatform #AndroidDev #Swift #OnDeviceAI

Pair the post with the real SwiftUI or CMP source-example recording and retain
its simulator/provider qualification. Share tutorial follow-ups when they add
new technical detail rather than repeatedly reposting this announcement.

## Hacker News

No Show HN copy is supplied. Hacker News currently requires authors to write
their own submissions and comments and prohibits generated text and automated
posting. The maintainer should read the
[current guidelines](https://news.ycombinator.com/newsguidelines.html) and
[Show HN rules](https://news.ycombinator.com/showhn.html) before participating.
