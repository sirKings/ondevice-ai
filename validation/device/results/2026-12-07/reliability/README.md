# Android reliability evidence — 7 December 2026

[Pixel 8](pixel-8.json) and [Pixel 9 Pro XL](pixel-9.json) each passed all four
physical instrumentation methods with one APK pair per device. The later Pixel 9
run also passed the added successful-import-retry and measured-file-cleanup
checks. Pixel 8's attempt at those new checks remains **BLOCKED** because its
user needed the device; its earlier four-method pass is retained unchanged.

The [live checklist](../../../checklist.json) now records **34 PASS,
2 OBSERVED_UNAVAILABLE, 81 BLOCKED and 43 NOT_APPLICABLE** item/device slots.
This stage closed nine additional scoped Android gates. These are scenario/device
counts, not instrumentation-method counts; production release acceptance remains open.

Both devices were identified as Android 17, API 37, ARM64, with 4,096-byte pages.
The passing execution used the debug automation application and the pinned
SmolLM2 LiteRT-LM 0.20.0 CPU and MiniLM ONNX Runtime 1.24.3 CPU assets. No cloud
calls were made. The ordinary example application and its data were preserved.

## What passed on both devices

- **Import integrity:** eight rejected imports covered a corrupt directory,
  truncated archive, extra entry, traversal entry, asset digest mismatch,
  cancellation during archive copy, archive output-write failure, and extracted
  asset output-write failure. Every case retained all five installed asset
  hashes, removed staging, completed a real LiteRT turn afterward, and released
  its reservations.
- **Independent request ownership:** both real models loaded within an
  805,306,368-byte declared reservation budget. A third provider was rejected
  before native load without changing the other reservations. Three owners
  queued behind admission control; cancelling one did not prevent the others
  from completing. Cancellation after visible real text output received one
  native terminal acknowledgement before the owner joined. An unrelated
  embedding and subsequent real text request completed. Native inference
  serialized with a maximum of one operation and no late callbacks.
- **Process recovery:** separate seed and resume methods were separated by a
  force-stop of the owned test host. The new PID and process nonce were checked.
  Canonical conversation, authored notes, SQL metadata and vector digests
  survived. A cancelled preview did not add a partial turn. Search used the
  persisted vectors without reindexing, and a subsequent real turn appended to
  the same session generation.

All four phases on each device reported zero remaining declared reservations.
Both owned test packages were removed without cleanup errors. Each receipt retains every phase,
model/catalog digest, APK digest, method selector and safe scalar observation
from the final runner report. It contains no raw prompts, generated answers,
logs, stack traces, device serials or private filesystem paths.

## Additional storage retry proof on Pixel 9

After each of the two injected output-write failures, the fault was disabled and
a valid pack was successfully imported through the same runtime, installer and
private model root. All five pinned asset hashes were verified, staging was
empty, and the existing real generation check then completed. The entire private
model directory was counted after both retries: the minimum observed file count
was **six**. This count includes every file in that directory; the extra file
type was not characterized. The complete isolated workspace was confirmed absent
after deletion. Eight case IDs and eight real generations were retained.

This new proof belongs to the Pixel 9 receipt. Pixel 8's earlier receipt checks
preservation and generation after failed imports, without claiming successful
valid-pack import retries or the new file-count/workspace-removal metrics.

## Source and host verification

The earlier Pixel 8 execution started from base revision
`3258603d91408b70d10adaa6cf588d2d7ea049a2` with the acceptance harness present
as working-tree changes. The receipt records relevant source file SHA-256 values
and the final APK pair SHA-256 values. The matching harness was subsequently
committed as `7322a14`; that post-run source match does not claim the APKs were
built with that commit as Git HEAD. The Pixel 8 receipt and its original source
proof remain byte-identical.

The Pixel 9 execution started from base revision
`7322a1444d5f43961e86f9e502c0a727af138f27` with the storage retry extension
present as working-tree changes. Its receipt records current relevant source
hashes and a separate final APK pair. Those source hashes subsequently matched
`e919fcb6167584c6cd4a0a0e09cf578505562c46`; that is a post-run source match.

The current accompanying host verification passed:

- All **50** `:sample-android:testAutomationDebugUnitTest` tests, including
  14 model installer methods.
- All **66** Python tests from
  `python3 -m unittest discover -s samples/android -p 'test_*.py'`: 52 runner
  tests and 14 pack-preparation tests.
- `:sample-android:ktlintCheck` and the opt-in ARM64 automation test APK build
  with `-PsampleModelTests=true -PsampleAbi=arm64-v8a`.

The historical Pixel 8 receipt retains its original 65 Python test count
(51 runner and 14 preparation tests). Host verification is separate from the
four physical instrumentation methods per device. This stage did not rerun the
full KMP suite, ABI validation or coverage measurement.

## Failed attempts retained

[Historical attempts](historical-attempts.json) preserves seven unsuccessful
runner attempts, their phase statuses and available APK/model bindings. An initial host
parser rejected the singular JUnit success form despite the eight-case integrity
phase passing. Later recovery attempts exposed foreground/UI setup and
ActivityScenario lifecycle failures. The final recovery harness exercises the
same application runtime directly. Earlier phase successes are not combined
across APKs to manufacture the final pass; the final receipt contains all four
passing methods from the same APK pair on each device.

An early retry extension incorrectly required exactly five private model files;
the observed count was six. The corrected check verifies the five pinned hashes
and measures the entire directory, requiring at least five files alongside zero
staging and complete workspace removal. The following Pixel 8 attempt was
interrupted because the user needed the device. That interruption is not an
inference failure, and the newer Pixel 8 retry gate remains blocked.

Pixel 9's earlier [lock-screen receipt](pixel-9-blocked.json) and its latest
preflight block remain historical prerequisite observations: no installation or
inference was attempted in those runs. Its later awake run produced the separate
passing receipt.

## Limits

Output-write failures were injected into private test staging files.
**Actual disk-full behavior was not tested.** Memory overload checks enforce
declared reservation accounting; they do not reproduce Android OOM or low-memory
kills. Process recovery covers an app host restart after completed writes and
joined cancellation, without a device reboot or termination during a write.

The suite establishes safe serialized execution, not parallel native execution.
It does not assess UI lifecycle cancellation, sustained battery/thermal behavior,
older or low-memory hardware, 16-KiB-page devices, iOS, cloud routing, or model
answer accuracy. The additional Pixel 8 storage retry checks remain blocked
until the device is available for its own execution. These results support the
recorded Android provider scopes and do not clear every production release gate
in the repository checklist.
