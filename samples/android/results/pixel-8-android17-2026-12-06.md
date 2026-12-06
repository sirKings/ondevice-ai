# Pixel 8 sample acceptance — 6 December 2026

All eight instrumentation checks passed in 34.95 seconds on a physical Pixel 8,
Android 17 / API 37, ARM64, with 4,096-byte pages. The debug app compiled and
targeted API 36. The [machine-readable receipt](pixel-8-android17-2026-12-06.json)
records model, catalog, and APK hashes without a device identifier or generated text.

## What passed

- Four visible UI checks: labelled scripted streaming and saved history, Stop,
  typed study cards, and notes across activity recreation.
- Real SmolLM2 LiteRT chat: a complete turn persisted; stopping a later preview
  left no additional canonical turn; repeated load retained one reservation;
  unload returned reserved bytes to zero.
- Native-required structured generation: a complete typed `StudyCard` validated,
  without repair, correction, or a scripted fallback.
- Real MiniLM retrieval and LiteRT RAG: the bicycle note ranked first; the SQLite
  index resumed after activity recreation without reindexing; generation
  completed with two supplied passages. Every phase released model reservations.
- The system API reported unavailable in the foreground. No system download or
  generation was attempted. This is an availability observation, not successful
  system-model inference.

The isolated automation and instrumentation packages were removed successfully.
The user-facing example has a different application ID and retains its own data.
The corresponding host build passed 40 sample unit tests and Kotlin lint.
Offline preparation/runner checks passed 46 tests. The example was left installed
with its 233,468,229-byte model pack staged in the private import inbox; remote
size and SHA-256 matched. Import and model loading remain explicit user actions.
The transfer tool fix is recorded at `0311706`.

## Reproduce

Prepare the pinned pack explicitly, then run on an unlocked device:

```sh
python3 samples/android/prepare_demo_pack.py
python3 samples/android/sample_device.py --serial DEVICE_SERIAL test \
  --with-models --model-pack samples/android/build/demo-models-v1.zip
```

App sources are recorded at `75ddd57`; the acceptance runner is recorded at
`9b796ae`. APK hashes identify the binaries actually tested. These source records
are not a reproducible-build attestation.

The first run exposed an old transitive Espresso dependency and a 1,024-token
sample profile that could not accommodate conservative schema/citation counting.
The recorded successful run uses explicit Espresso 3.7.0 and a 2,048-token
profile, with regression tests and unchanged native-output/citation assertions.

## Scope

This run establishes behavior for the pinned fixtures on this debug device. It
does not establish model factual accuracy, sustained performance, energy use,
peak memory, 16 KiB-page execution, cold-process recovery, or a broader device
support envelope. Activity recreation is the persistence scope exercised here.
Gemini, Apple Private Cloud Compute, iOS, and successful Android system-model
generation remain outside this sample receipt.
