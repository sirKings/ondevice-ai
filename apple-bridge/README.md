# Foundation Models C bridge

This internal Swift implementation gives the KMP Apple adapter a C ABI without
importing an application-generated Kotlin framework. The Gradle build embeds its
static archive in the adapter's cinterop KLIB. A consuming KMP app owns one Kotlin
core and needs no SwiftPM dependency or handwritten Swift backend.

This integration is newer than the published `0.1.0-alpha1` tag. The prepared
Swift test package is a maintainer harness, not a second consumer package.

## Boundary and ownership

[OnDeviceAIAppleBridge.h](include/OnDeviceAIAppleBridge.h) defines ABI version 1,
explicit numeric codes, buffer limits, callback values and lifetime rules. It
exports `oda_apple_abi_version`, `oda_apple_start` and `oda_apple_cancel`.

Inputs are copied as strict UTF-8 before `start` returns. Operation identifiers
are monotonically allocated and never reused. Callbacks for one operation are
ordered; their text buffers are borrowed only for the callback. C callers must
not throw or block waiting for the same operation. Reentrant start/cancel is
supported, including cancellation from a callback before `start` returns.

Each accepted operation sends exactly one final `DRAINED` callback after its
async native operation body and session scope exit. A terminal status, count,
schema result, completion or failure can precede it. Cancellation can suppress
the terminal result but does not release callback context early. Kotlin retains
its callback `StableRef` until this final drain signal. Cancelling zero, an
unknown ID or an already drained ID is a no-op.

An on-device status query may prepare local model resources when Apple reports
the model available but its context metadata is still zero. One retained session
calls `prewarm` without a prompt, then cooperatively waits up to 30 seconds for
the actual capacity. It never generates dummy text or substitutes a guessed
available budget. Unavailable models are not prepared. Native synchronous calls
cannot be forcibly interrupted; `DRAINED` fences this operation's callbacks and
context, not completion of Apple's internal resource preparation or unloading.

The destination is fixed per request. PCC remains remote, requires explicit host
entitlement configuration and cannot grant Apple's managed entitlement. There
is no implicit fallback, logging of input/output or forwarding of SDK diagnostics.
Availability, token estimate/exactness, cumulative snapshots, complete structured
JSON and privacy-safe failure categories preserve the existing Swift backend.

The canonical schema parser lives at
[`apple/Sources/OnDeviceAIConstraints/ConstraintSchema.swift`](../apple/Sources/OnDeviceAIConstraints/ConstraintSchema.swift).
The `ONDEVICE_AI_C_BRIDGE` compiler define selects its small Swift-only reason
enum; the existing Swift facade keeps its Kotlin enum import. The bounded parser
still rejects duplicate keys, unsupported shapes, ambiguous Swift string
identities and unsupported numeric ranges. `FoundationModelConstraint.swift`
currently retains a prototype copy of the native schema mapping.

## Building the archive

The pinned Xcode 27.2 toolchain provides Swift 6.4.2. Exports use the stable
[`@c @implementation` contract](https://github.com/swiftlang/swift-evolution/blob/main/proposals/0495-cdecl.md),
which checks Swift signatures against the imported C header. Swift language mode
5 remains supported. The source files import only Foundation, FoundationModels
and the header-only `COnDeviceAIAppleBridge` module.

Compile `Sources/*.swift` plus that canonical parser with:

```text
-swift-version 5 -parse-as-library -O -whole-module-optimization
-module-name OnDeviceAIAppleBridge -I apple-bridge/include
-D ONDEVICE_AI_C_BRIDGE -package-name ondevice_ai_bridge
-emit-library -static
-Xfrontend -disable-autolink-framework -Xfrontend FoundationModels
```

Use `arm64-apple-ios17.0` with the iPhoneOS SDK, or
`arm64-apple-ios17.0-simulator` with the iPhoneSimulator SDK. Supply an owned
module-cache path and an output archive path. The Gradle-owned cinterop linker
metadata must add `-weak_framework FoundationModels`; applications should not
add these flags themselves.

Suppressing the default strong FoundationModels autolink is necessary. A literal
`-weak_framework` in a Mach-O `LC_LINKER_OPTION` is ignored by Apple's linker.
The other Swift runtime autolinks stay in the archive. Final C-link probes for
both ARM64 targets confirmed `LC_LOAD_WEAK_DYLIB` for FoundationModels and weak
references to its API symbols.

The declared deployment minimum remains iOS 17. Runtime guards require iOS 26+
for on-device generation and iOS 27+ for PCC. The
[Foundation Models session](https://developer.apple.com/documentation/foundationmodels/languagemodelsession)
and its async stream stay within a fresh operation; no hidden conversation is
shared across requests. Compile/link evidence does not qualify minimum-OS runtime
behavior, hardware eligibility, entitlement access or real model generation.

## Maintainer tests

From the repository root, run the independent test harness:

```sh
python3 apple-bridge/scripts/run_tests.py
```

This prepares a fresh ignored package below `apple-bridge/build/`, copies the
canonical parser with its SHA-256 bound in `prepared-inputs.json`, configures
owned cache paths, and checks all copied source hashes again after testing.
Tests cover C entry points,
strict UTF-8/input bounds, owned copies, cancellation before task installation,
concurrent cancellation, callback reentry, cleanup before drain, terminal
uniqueness, snapshot bounds, content-free failure mapping, and native dynamic
schema construction. They load no model and make no cloud request.
