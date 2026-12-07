# Opt-in real Apple backend acceptance

This package exercises actual Foundation Models and LiteRT-LM backends. It has
no scripted model, fake runtime, automatic cloud fallback or successful no-op
tests. An explicitly selected positive case fails when its model is unavailable.
The caller records that availability blocker separately from a passing test.

The package supports four independently selectable classes:

- `FoundationModelsDeviceAcceptanceTests`: six positive native-model cases for
  availability/context capacity, token counting, streaming, native guided JSON,
  active cancellation/reuse and real context-overflow failure.
- `FoundationGlobalDeviceAcceptanceTests`: two real public `OnDeviceAi` cases for
  local-only streaming, visible cancellation, collection drain and successful reuse.
- `FoundationUnavailableDeviceAcceptanceTests`: two real unsupported-device
  cases, intended for hardware such as iPhone 12, and a missing PCC entitlement
  rejection. These do not establish successful local or PCC generation.
- `LiteRTDeviceAcceptanceTests`: four actual-weight CPU cases for load/count/
  generate/unload/reload, native constrained JSON, active cancellation/drain/
  reuse and invalid output-reserve rejection.

All generation requests reserve at most 64 output tokens. Each callback wait is
bounded. Run tests sequentially under the repository's process timeout wrapper;
the native SDK can still be blocked below the callback boundary, and a test
timeout does not certify native cleanup.

## Prepare existing verified assets

Build `:apple-bindings:syncAppleFramework` and prepare the pinned native SDKs
using the [Apple companion instructions](../../../apple/README.md).

From the repository root, reverify and stage the cached model inputs:

```sh
python3 validation/device/prepare_apple_assets.py
```

This tool copies 15 verified cached files into the ignored
`Tests/OnDeviceAIDeviceAcceptanceTests/build/Assets` directory. It includes the
pinned text and embedding assets plus catalog, lock, corpus and independent
reference metadata, so the hosted iOS target can also run the existing trained
ONNX tests. No manual copy or merge is required. This tool performs no downloads
and fails if the cached inputs are missing or invalid.

If the caches have not been prepared, these separate, explicit commands acquire
and verify the pinned inputs:

```sh
python3 validation/embeddings/prepare.py
python3 samples/android/prepare_demo_pack.py
python3 validation/device/prepare_apple_assets.py
```

The tests also recheck the exact SmolLM2-135M artifact size, SHA-256 and full
upstream revision plus its model card. The 142,819,328-byte text model and the
trained embedding graph remain ignored local resources. No test downloads them.
Retain upstream model cards and licenses with the prepared resource bundle.

## Physical-device execution

Use the [signed physical iOS host project](../ios/README.md) with a paired,
unlocked device and an existing development signing team/profile. Its hosted
XCTest target reuses these test sources and resources. The bare Swift package
test product is an unsigned, hostless runner; passing `DEVELOPMENT_TEAM` to that
package scheme does not supply the application host required for physical iOS
execution.

Select `FoundationUnavailableDeviceAcceptanceTests` for actual unsupported
hardware. Select `FoundationModelsDeviceAcceptanceTests` for eligible hardware
with Apple Intelligence enabled. The hosted target additionally includes
`TrainedEmbeddingAcceptanceTests` from the embedding validation package.

Physical execution requires the signed host and its signed test bundle;
`CODE_SIGNING_ALLOWED=NO` is suitable for simulator compilation. The downloaded
text product also requires its dynamic `CLiteRTLM` framework to be embedded and
signed in the runner. Verify those artifacts before counting device execution.

## Simulator execution

After preparing the framework, native SDKs and assets, run from the repository
root:

```sh
validation/device/run_simulator.sh foundation
validation/device/run_simulator.sh foundation-global
```

Each invocation creates its own iPhone 17 / iOS 27.0 simulator, runs the selected
class sequentially under a ten-minute process deadline, and removes that
simulator afterward. `foundation` selects the six native backend cases;
`foundation-global` selects the two public API cases. Two other explicit
selections are available:

```sh
validation/device/run_simulator.sh foundation-cancellation
validation/device/run_simulator.sh litert
```

`foundation-cancellation` runs only the real Foundation Models cancellation/reuse
case. `litert` runs the four actual-weight LiteRT cases. The runner never replaces
an unavailable model with scripted output or another provider.

An iOS simulator can run the positive Foundation tests only if its actual native
framework reports a ready model, including any host-backed model configuration.
Such a result is **simulator execution**, even though the native model is real;
it does not establish physical iPhone execution, memory, energy or performance.
Do not automatically upgrade an OS or substitute a fixture to satisfy eligibility.

The existing `apple/scripts/test.sh` also creates a simulator; its fixture tests
and the real-model runner above provide different evidence from physical iOS
acceptance.

### Cold model readiness

Each positive Foundation case has a 30-second readiness budget for an actual
`NOT_READY` status to become ready, waiting at most 500 ms between completed
status probes. Other
unavailability reasons and protocol/status failures fail immediately. The
prerequisite emits `ONDEVICE_AI_ACCEPTANCE_PREREQUISITE` scalar diagnostics for
state transitions, probe counts and elapsed time, with zero generation attempts.

This is a bounded model-readiness wait before the case begins inference. It does
not retry a failed generation, change providers, enable Apple Intelligence or
download an operating-system update. If readiness does not arrive before the
deadline, the selected positive case fails and the executor records the blocker;
it cannot be counted as a successful no-op.

## Evidence and limits

Each test emits a line prefixed `ONDEVICE_AI_ACCEPTANCE ` containing JSON with
an explicit case ID, pass/fail status and allowlisted scalar metrics. Markers
contain no prompts, generated text, model paths, raw token IDs or credentials.
The invoking runner should record device class/OS, physical-versus-simulator
execution, source revision and binary/asset hashes separately. Native SDK-owned
diagnostics may appear outside these markers; keep raw logs private.

Foundation Models cancellation suppresses later callbacks and is followed by
a successful request after a 500 ms quiet observation. Its operation protocol
does not acknowledge native task exit, so this test makes no task-exit timing
claim. LiteRT's terminal callback follows its native wait/delete boundary; the
test checks a subsequent request and unload after that callback.

The guided-output case validates a complete, closed one-boolean object using
an anchored lexical grammar. It rejects duplicate/extra fields, markdown and
incomplete output without inventing missing values. It tests structural fidelity,
not whether an arbitrary generated answer is factually correct.

This package establishes no successful PCC request, iOS persistent-session/RAG
workflow, broad model compatibility, sustained thermal behavior or energy budget.
Those remain separate rows in the device-release checklist.
