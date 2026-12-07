package dev.ondevice.ai.sample

/** Instrumented-test profile; standalone TEST components must not reference this Kotlin object. */
internal object BenchmarkProfile {
    const val HOST = "dev.ondevice.ai.sample.testhost"
    const val TEST = "$HOST.test"
    const val AUTHORITY = "$TEST.benchmark-files"
    const val READ_PERMISSION = "$TEST.permission.READ_BENCHMARK_ASSETS"
    const val MODEL_ID = "qwen2.5-1.5b-int8"
    const val LOCK_SHA256 = "cf599114d924655a4692272b5870fdf3706cb94a48697bcdac519bfd54f0c457"
    const val RESIDENT_BYTES = 4_294_967_296L
    const val MINIMUM_AVAILABLE_BYTES = 3_221_225_472L
    const val CONTEXT_TOKENS = 2048
    const val OUTPUT_TOKENS = 64
    val ASSET_KEYS =
        linkedMapOf(
            "model.litertlm" to "model",
            "conversion-card.md" to "conversionCard",
            "upstream-card.md" to "upstreamCard",
            "LICENSE" to "license",
        )
}
