# LiteRT-LM static iOS CPU producer

This maintainer recipe builds a static CPU derivative from LiteRT-LM
`v0.20.0`, source commit `95df4c2a932b4917ace66fcfef6c154e8d2a6699`.
The local build and an ordinary combined LiteRT/ONNX simulator link and run
have passed. This is a producer input for the iOS Gradle adapter; it is not
the unchanged upstream dynamic framework or a newly published release.

The existing official `CLiteRTLM.xcframework.zip` has two ARM64 Mach-O dynamic
libraries with install name `@rpath/CLiteRTLM.framework/CLiteRTLM`. Cinterop can
link those libraries but cannot make an `iosMain` dependency embed and sign them
in an app. A static native dependency is required for dependency-only delivery.

The pinned source provides the full CPU conversation API as
[`//c:engine_cpu`](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/c/BUILD).
Its `engine_lite_cpu` target omits conversation APIs needed for message rendering,
streaming and constrained decoding. The pinned
[rules_apple 3.22.0](https://github.com/bazelbuild/rules_apple/blob/3.22.0/doc/rules-apple.md#apple_static_xcframework)
provides the static XCFramework packaging rule used in this overlay.

Use an isolated, verified copy of the pinned source under an ignored build
directory. Copy `BUILD.bazel.overlay` into that copy as
`ondeviceai_static/BUILD.bazel`. With the source copy as the working directory,
the build command is:

```sh
bazel build \
  --enable_bzlmod=false \
  --config=ios \
  --config=monolithic \
  --dynamic_mode=off \
  --jobs=2 \
  --local_cpu_resources=2 \
  --local_ram_resources=4096 \
  --//build_config:enable_fst_constraints=false \
  --//build_config:enable_llguidance=true \
  --//build_config:enable_constrained_decoding=true \
  //ondeviceai_static:CLiteRTLMCPU
```

The source pins [Bazel 7.6.1](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/.bazelversion).
The overlay selects device and simulator ARM64 independently; the output
is `bazel-bin/ondeviceai_static/CLiteRTLMCPU.xcframework.zip`. The upstream
[`.bazelrc`](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/.bazelrc)
sets the Apple toolchain and the downloaded Python version. Keep the Bazel output
root, repository download cache, temporary files and language caches inside an
ignored task directory. The local build used Bazel 7.6.1, JDK 17, Xcode 27.2
and SDK 27.2, with a 2 GiB Bazel JVM heap, two action jobs and a 4 GiB action
memory budget. It does not claim a hermetic rebuild.

The pinned [WORKSPACE](https://github.com/google-ai-edge/LiteRT-LM/blob/v0.20.0/WORKSPACE)
fetches TensorFlow, LiteRT, Rust toolchains for both iOS targets, Rust crates and
other native dependencies. The default upstream FST configuration references a
separate prebuilt dynamic Gemma constraint provider. The selected supported
configuration removes that dependency and uses the upstream LLGuidance branch;
constrained decoding remains enabled. No fake implementation or FST stub is used.

After extraction, run `encapsulate.py` independently for each static slice:

```sh
python3 build-support/litert-static/encapsulate.py \
  --archive <raw-static-slice.a> \
  --headers <pinned-source>/c \
  --platform ios-simulator \
  --minimum-os 15.0 \
  --output <new-encapsulation-directory> \
  --strip-debug
```

Use `--platform ios` for the device slice. The helper prelinks every archive
member using Apple `ld -r -all_load`, preserving registration objects, then
uses `nmedit -s` without private-external mode to retain only the actual public
C API. It strips debug metadata and creates a single-object static archive.
It refuses incomplete APIs, remaining external private symbols, embedded LLVM
sections and publisher-home paths. No duplicate-symbol suppression is used.
On the tested toolchain, `ld -r` removes the legacy LLVM sections present in
some original Rust objects; the actual output is checked. No runtime string
patch or unsupported `bitcode_strip` linker workaround is applied.

The accepted local slices each retain all 242 declared C APIs, with no embedded
LLVM sections or publisher paths. The device archive is 44,824,920 bytes and
the simulator archive is 44,888,120 bytes. Both original raw archives and all
full producer logs remain in the ignored task directory.

`package_bundle.py` packages the explicit local producer inputs into a new
directory containing the canonical C headers, both target archives, original
notices, source information, relative archive input lists, recipes and a
hash-bound manifest. Its current invocation uses the recorded task layout:

```sh
python3 build-support/litert-static/package_bundle.py \
  --task-directory build/litert-static \
  --source <pinned-source> \
  --execution-root <bazel-output-base>/execroot/litert_lm \
  --output <new-bundle-directory>
```

The native acceptance probe used the unchanged ONNX Runtime 1.24.3 static
archive and an ordinary final simulator link. It ran LiteRT API-version and
CPU configuration operations beside ONNX execution of the authored embedding
graph on iOS Simulator 27.2. This establishes that narrow native coexistence
case; it does not establish LiteRT language-model inference, model quality,
physical-device performance, energy use or minimum-OS qualification. Kotlin
backend tests and a clean Gradle-only final app remain separate acceptance
checks owned by the adapter build.

License and source information must remain available through a Kotlin API or an
explicitly supported resource delivery path; KLIB resource entries alone do not
establish an app-bundle resource copy. Model files remain app-owned and explicitly
loaded.

## Pinned producer distribution

The frozen `bundle-02` can be distributed as
`litertlm-0.20.0-ios-cpu1.zip`. Its manifest SHA-256 is
`c3eed0b04cfdd25ae353b63c775b35f5516f9bc83207ee2ee48db0c1a7463c5c`.
`archive_bundle.py` verifies the complete source inventory and creates a new
distribution directory plus `native-bundle.lock.json`. ZIP entries are sorted,
regular files with fixed timestamps and modes; stored compression avoids
compressor-version differences. The lock pins the outer archive, manifest and
every member. Existing output directories and lock files are never overwritten.

The local distribution is 91,899,115 bytes, SHA-256
`595a7ac723911cbb6352bc71bbb5e0203bacc736ae6b2f1c05647bfcca166268`.
It contains exactly 153 files and expands directly to the bundle root.

Maintainers can prepare a verified local archive without network access:

```sh
python3 build-support/litert-static/prepare_bundle.py \
  --archive build/litert-static/distribution-01/litertlm-0.20.0-ios-cpu1.zip
```

The default cache is `build/native-ios-cache/litertlm-0.20.0-ios-cpu1`.
Preparation checks the outer pin, ZIP structure, complete manifest/member pins
and static archive magic before an atomic no-clobber directory installation.
A matching cache is reverified and reused; an invalid cache is preserved and
reported instead of being silently replaced. Symlinks, path traversal,
duplicates, unexpected members, prefixes/tails and oversized inputs are rejected.

Without `--archive`, the maintainer/CI script fetches only the locked HTTPS
[intended release asset](https://github.com/sirKings/ondevice-ai/releases/download/native-litertlm-0.20.0-ios-cpu1/litertlm-0.20.0-ios-cpu1.zip).
That asset has **not yet been published**. The URL is the selected distribution
destination, not evidence of public availability. No upload or tag is performed
by either script. Gradle library consumers receive the native payload through
the iOS artifact and do not run these producer scripts.

Run the small authored offline tamper/idempotency suite with:

```sh
python3 -m unittest discover -s build-support/litert-static -p test_prepare_bundle.py
```
