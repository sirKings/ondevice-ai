# Apple capacity-readiness acceptance

**Actual fixed-SDK Apple generation passed in ordinary UIKit applications.**
The independent copied Gradle consumer passed on iOS 27.2 and 27.0 with the
same signed app: streaming, provider reuse and native JSON; seven markers and
one local attempt on each runtime. All 15 declared inputs and packaged app
inventories stayed unchanged, with owned shutdown/deletion/absence confirmed.
The fixed CMP app also passed iOS 27.2: one test, no skips/failures.

[acceptance.json](acceptance.json) binds the native capacity-zero diagnosis,
resource-only SDK fix, units/build/stage audits, real results and source guards.
SDK fix: `0d44b00001e16320ec51ab6140e2d3ea8e8ecabd`; UIKit fixture:
`6960185c37365f81852d0e6b82109d24cb798b5e`. Both target apps link normally from
24 staged SDK KLIBs/four bridges, using only the app's own ConsumerCore framework.
No SwiftPM, manual Swift backend, SDK exports or special SDK linker flags.
Ad-hoc signing affects embedded copies only; identity/team/keys are unchanged.

Pre-fix results, console readiness failures and host-recorder corrections remain
historical. Async main alone did not fix console readiness; the ordinary UIKit
lifecycle passed. Runs followed earlier preflight/prewarm/generation, so totals
98.564s and 76.992s are not inference-latency or cold-start benchmarks.

Acceptance is complete for this recorded simulator scope. New Maven publication
remains separate; stage05 is local SNAPSHOT and alpha1 is unchanged. Eligible
physical hardware and broader OS/performance coverage remain unqualified. No
cloud/PCC, settings, keys, preferences, budget or hosted-CI changes. The source
scans recorded here cover their explicit snapshots; Git-history scanning is a
separate gate.
