package dev.ondevice.ai.sample

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

data class DemoAsset(
    val entry: String,
    val sizeBytes: Long,
    val sha256: String,
    val repository: String,
    val revision: String,
    val sourcePath: String,
)

data class DemoTextProfile(
    val asset: String,
    val contextTokens: Int,
    val maxOutputTokens: Int,
    val residentBytes: Long,
    val runtimeVersion: String,
    val license: String,
)

data class DemoSearchProfile(
    val graph: String,
    val vocabulary: String,
    val dimensions: Int,
    val vocabularySize: Int,
    val maxTokens: Int,
    val residentBytes: Long,
    val runtimeVersion: String,
    val license: String,
)

/** Trusted application asset; a user-supplied ZIP never supplies model configuration. */
class DemoModelCatalog internal constructor(
    assets: List<DemoAsset>,
    val text: DemoTextProfile,
    val search: DemoSearchProfile,
) {
    val assets: List<DemoAsset> = assets.toList()

    init {
        require(this.assets.size in 1..5)
        require(
            this.assets
                .map { it.entry }
                .toSet()
                .size == this.assets.size,
        )
        require(this.assets.sumOf { it.sizeBytes } <= MAX_TOTAL_BYTES)
        this.assets.forEach {
            require(isSafePath(it.entry) && isSafePath(it.sourcePath))
            require(it.sizeBytes in 1..MAX_FILE_BYTES)
            require(it.sha256.matches(Regex("[0-9a-f]{64}")))
            require(it.repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")))
            require(it.revision.matches(Regex("[0-9a-f]{40}")))
        }
        require(listOf(text.asset, search.graph, search.vocabulary).all { name -> this.assets.any { it.entry == name } })
    }

    internal fun asset(entry: String): DemoAsset = assets.singleOrNull { it.entry == entry } ?: throw SampleFailure("Unknown model asset.")

    companion object {
        internal const val MAX_FILE_BYTES = 160L * 1024 * 1024
        internal const val MAX_TOTAL_BYTES = 250L * 1024 * 1024

        /** Only read the catalog bundled in the application's assets, never one from an import. */
        fun fromJson(value: String): DemoModelCatalog {
            try {
                require(value.length <= 16_384)
                val root = Json.parseToJsonElement(value) as? JsonObject ?: error("catalog")
                requireUniqueKeys(value)
                root.fields("formatVersion", "assets", "text", "search")
                require(root.number("formatVersion") == 1L)
                val assets =
                    (root["assets"] as? JsonArray ?: error("assets")).map { item ->
                        val entry = item as? JsonObject ?: error("entry")
                        entry.fields("entry", "sizeBytes", "sha256", "repository", "revision", "sourcePath")
                        DemoAsset(
                            entry.string("entry"),
                            entry.number("sizeBytes"),
                            entry.string("sha256"),
                            entry.string("repository"),
                            entry.string("revision"),
                            entry.string("sourcePath"),
                        )
                    }
                val text = root["text"] as? JsonObject ?: error("text")
                text.fields("asset", "contextTokens", "maxOutputTokens", "residentBytes", "runtimeVersion", "license")
                val search = root["search"] as? JsonObject ?: error("search")
                search.fields(
                    "graph",
                    "vocabulary",
                    "dimensions",
                    "vocabularySize",
                    "maxTokens",
                    "residentBytes",
                    "runtimeVersion",
                    "license",
                )
                val result =
                    DemoModelCatalog(
                        assets,
                        DemoTextProfile(
                            text.string("asset"),
                            text.integer("contextTokens"),
                            text.integer("maxOutputTokens"),
                            text.number("residentBytes"),
                            text.string("runtimeVersion"),
                            text.string("license"),
                        ),
                        DemoSearchProfile(
                            search.string("graph"),
                            search.string("vocabulary"),
                            search.integer("dimensions"),
                            search.integer("vocabularySize"),
                            search.integer("maxTokens"),
                            search.number("residentBytes"),
                            search.string("runtimeVersion"),
                            search.string("license"),
                        ),
                    )
                require(
                    assets.map { it.entry }.toSet() ==
                        setOf(
                            "text/model.litertlm",
                            "text/MODEL_CARD.md",
                            "search/model.onnx",
                            "search/vocab.txt",
                            "search/MODEL_CARD.md",
                        ),
                )
                require(result.text == DemoTextProfile("text/model.litertlm", 1024, 128, 536870912L, "0.20.0", "Apache-2.0"))
                require(
                    result.search ==
                        DemoSearchProfile("search/model.onnx", "search/vocab.txt", 384, 30522, 256, 268435456L, "1.24.3", "Apache-2.0"),
                )
                require(
                    assets.filter { it.entry.startsWith("text/") }.all {
                        it.repository == "litert-community/SmolLM2-135M-Instruct" &&
                            it.revision == "f7e76881373410af03873a1d92e939495ba98f7b"
                    },
                )
                require(
                    assets.filter { it.entry.startsWith("search/") }.all {
                        it.repository == "sentence-transformers/all-MiniLM-L6-v2" &&
                            it.revision == "1110a243fdf4706b3f48f1d95db1a4f5529b4d41"
                    },
                )
                val sources =
                    mapOf(
                        "text/model.litertlm" to "SmolLM2_135M_Instruct.litertlm",
                        "text/MODEL_CARD.md" to "README.md",
                        "search/model.onnx" to "onnx/model.onnx",
                        "search/vocab.txt" to "vocab.txt",
                        "search/MODEL_CARD.md" to "README.md",
                    )
                require(assets.all { sources[it.entry] == it.sourcePath })
                return result
            } catch (_: IllegalArgumentException) {
                throw SampleFailure("Unsupported bundled model catalog.")
            } catch (_: IllegalStateException) {
                throw SampleFailure("Unsupported bundled model catalog.")
            }
        }

        internal fun isSafePath(value: String): Boolean =
            value.length in 1..128 &&
                value.split('/').all {
                    it != "." && it != ".." && it.matches(Regex("[A-Za-z0-9_.-]+"))
                }

        private fun JsonObject.fields(vararg names: String) = require(keys == names.toSet())

        private fun JsonObject.string(key: String): String =
            (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("string")

        private fun JsonObject.number(key: String): Long =
            (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: error("number")

        private fun JsonObject.integer(key: String): Int =
            (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: error("integer")

        // JsonObject keeps only the last duplicate. Reject duplicates before inspecting its fields.
        private fun requireUniqueKeys(value: String) {
            val objects = mutableListOf<MutableSet<String>>()
            var index = 0
            while (index < value.length) {
                when (value[index]) {
                    '{' -> objects.add(mutableSetOf())
                    '}' -> objects.removeAt(objects.lastIndex)
                    '"' -> {
                        val start = index++
                        while (value[index] != '"') {
                            if (value[index] == '\\') index++
                            index++
                        }
                        var next = index + 1
                        while (next < value.length && value[next].isWhitespace()) next++
                        if (next < value.length && value[next] == ':') {
                            val key = (Json.parseToJsonElement(value.substring(start, index + 1)) as JsonPrimitive).content
                            require(objects.last().add(key))
                        }
                    }
                }
                index++
            }
        }
    }
}
