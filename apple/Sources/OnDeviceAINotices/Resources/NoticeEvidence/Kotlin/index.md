# Kotlin and native runtime notices

Original version-bound terms for Kotlin/native runtime and the selected aggregate native Kotlin dependency families. Resolved dependency/input coverage, not per-symbol DCE attestation or legal clearance.

Original texts are preserved below. Repeated links can share identical bytes.
The source attribution index includes compiler/test data for context; those sections
are not an assertion that compiler or test dependencies ship in this package.

## kotlin-native 2.4.21

- [LICENSE.txt](objects/cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30.txt) — full_license. JetBrains Kotlin runtime/stdlib Apache terms
- [COPYRIGHT.txt](objects/8f1a1700adb5490604c6094fb137bf73f6c28d3ee554b58f3ff8ef975a79672d.txt) — copyright_notice. Kotlin contributors copyright notice
- [README.md](objects/d6967b20368eabd6d5a57f810543d6ed6941c28170eacd92c47f63dc6cae9afb.md) — source_attribution_index. Upstream index retained intact; its compiler/testdata portions do not imply those components ship
- [gwt_license.txt](objects/cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30.txt) — full_license. Stdlib common/native collections ancestry named by upstream index and cached source
- [guava_license.txt](objects/cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30.txt) — full_license. Native unsigned-number ancestry named by upstream index and cached source
- [threetenbp_license.txt](objects/d1bc53b493a3ab387b42717ed5c4b1976a5048996f81154278100bff86d39331.txt) — full_license_notice. Stdlib Instant source explicitly names ThreeTenBP; retained conservatively across DCE
- [boost_LICENSE.txt](objects/8d8291caf1cee26d23acf3eb67c9f9a2d58f1c681b16a4fbe8cbfb9e3c0b5a9b.txt) — full_license_notice. Native Utils source ancestry named by upstream index
- [harmony_LICENSE.txt](objects/c71d239df91726fc519c6eb72d318ec65820627232b2f796219e87dcf35d0ab4.txt) — full_license. Native/Wasm regex source contains ASF notice referring to Harmony
- [harmony_NOTICE.txt](objects/8a6725437c8f16af6322496d8e22169fdb8988ad43c5b300350ef867fd7d48e4.txt) — attribution_notice. Original Harmony notice accompanying native regex/StringBuilder ancestry
- [unicode_LICENSE.txt](objects/1c3ddd6cc94ad4357e76a589325dd46520850348770536ef66bf8f2b56c77463.txt) — full_license_notice. Native stdlib includes generated Unicode character data
- [libbacktrace_LICENSE.txt](objects/660729a7713d03d375b81ec8126f9c801b11d1eacefbe9685185d4c6a24e79cf.txt) — full_license_notice. Distribution supplies libbacktrace/source_info bitcode inputs for both selected iOS targets
- [mpmc_queue_LICENSE.txt](objects/bd41bc36bf821736a2ad3a2f081da9acc9c53ab96c9e375191003c7176d2ef96.txt) — full_license_notice. Conservative native-runtime queue attribution from selected distribution; exact symbol survival is not asserted

## coroutines 1.10.2

- [LICENSE.txt](objects/b1febe6399dffb10d19d35e7663ab16300c93cb0476a94115df1cc0097a8ffd8.txt) — full_license. Resolved native KLIB dependency; upstream release original retained without alteration
- [NOTICE.txt](objects/1ab6de67ef738bffae63f9aa6a8798a35e87341c83ea28d09c8dc8ca6993232a.txt) — attribution_notice. Resolved native KLIB dependency; upstream release original retained without alteration

## serialization 1.13.0

- [LICENSE.txt](objects/c5accbbd8546e94c34aed24afe689a617627d18eed5a6c48277e48db57c23851.txt) — full_license. Resolved native KLIB dependency; upstream release original retained without alteration
- [COPYRIGHT_HEADER.txt](objects/0eec219eba99cd8da85c3c781732a515fba284c55e9531739f11762c80a754b4.txt) — copyright_notice. Resolved native KLIB dependency; upstream release original retained without alteration
- [NOTICE.txt](objects/ec77bba5c852830abfdefcdefbf4a22577ff4df79ec323a898d5100ca1d6f8d6.txt) — attribution_notice. Resolved native KLIB dependency; upstream release original retained without alteration

## atomicfu 0.26.1

- [LICENSE_HEADER.txt](objects/f4def61b03500df363b99b1781d37b345d335129d33e28d7193de2e6bdb33e96.txt) — copyright_license_reference. Resolved native KLIB dependency; upstream release original retained without alteration
- [NOTICE.txt](objects/2b1db3aa8302414ea2bb1be5391110268b4611a11c9c3d28e34bf3acfddc9ef4.txt) — attribution_notice. Resolved native KLIB dependency; upstream release original retained without alteration
- [Apache-2.0.txt](objects/cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30.txt) — referenced_full_license. Full Apache-2.0 text referenced by Atomicfu LICENSE header; original Kotlin Apache license text retained

## okio 3.18.2

- [LICENSE.txt](objects/cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30.txt) — full_license. Resolved native KLIB dependency; upstream release original retained without alteration

## Scope

- Library dependency and runtime input coverage does not assert every retained source ancestry survives dead-code elimination.
- No Kotlin compiler/testdata dependency is asserted to ship merely because it appears in the original upstream license README.
- This bundle does not replace separately retained LiteRT/ONNX notices or settle their native source obligations.
- No private keys, services, model weights or complete toolchain archive are included.
