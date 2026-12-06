package dev.ondevice.ai.onnx

import dev.ondevice.ai.core.FailureReason

/**
 * Explicit configuration for a trusted installed, single-sentence BERT-family ONNX model.
 * Paths are application-owned; no download or model compatibility is inferred from a filename.
 * The revision must identify the immutable artifact (prefer its verified SHA-256).
 */
public class OnnxEmbeddingModel(
    public val path: String,
    public val id: String,
    public val revision: String,
    public val dimensions: Int,
    public val vocabularySize: Int,
    public val estimatedResidentBytes: Long,
    public val maxSequenceTokens: Int = 256,
    public val padToMaximum: Boolean = false,
    public val maxInputCodePoints: Int = 8_192,
    public val documentPrefix: String = "",
    public val queryPrefix: String = "",
    public val inputIdsName: String = "input_ids",
    public val attentionMaskName: String = "attention_mask",
    public val tokenTypeIdsName: String? = "token_type_ids",
    public val outputName: String = "last_hidden_state",
    public val intraOpThreads: Int = 1,
) {
    public val runtimeVersion: String get() = "1.24.3"

    init {
        requireOnnxText(path, 4_096)
        listOf(id, revision, inputIdsName, attentionMaskName, outputName).forEach { requireOnnxText(it, 128) }
        tokenTypeIdsName?.let { requireOnnxText(it, 128) }
        val names = listOfNotNull(inputIdsName, attentionMaskName, tokenTypeIdsName)
        require(names.distinct().size == names.size) { "Input names must be distinct" }
        require(dimensions in 1..4_096 && vocabularySize in 1..65_536) { "Model dimensions or vocabulary size is unsupported" }
        require(maxSequenceTokens in 2..512 && maxInputCodePoints in 1..8_192) { "Model input limits are unsupported" }
        require(estimatedResidentBytes > 0 && intraOpThreads in 1..4) { "Resource configuration is invalid" }
        for (prefix in listOf(documentPrefix, queryPrefix)) {
            require(prefix.length <= 1_024 && prefix.all { it == '\t' || it == '\r' || it == '\n' || it in ' '..'~' }) {
                "Task prefixes must fit the ASCII tokenizer profile"
            }
        }
    }

    override fun toString(): String = "OnnxEmbeddingModel(dimensions=$dimensions, maxSequenceTokens=$maxSequenceTokens)"
}

/** Immutable INT64 inputs for one sentence; masks contain a nonempty prefix followed by optional padding. */
public class OnnxTokenInput(
    ids: LongArray,
    mask: LongArray,
    types: LongArray,
) {
    init {
        require(ids.size in 2..512 && mask.size == ids.size && types.size == ids.size) { "Input tensor lengths are unsupported" }
    }

    private val inputIds = ids.copyOf()
    private val attention = mask.copyOf()
    private val segments = types.copyOf()
    public val sequenceLength: Int get() = inputIds.size
    public val activeTokenCount: Int = attention.count { it == 1L }

    init {
        require(inputIds.all { it in 0..65_535 } && segments.all { it == 0L }) { "Input token values are unsupported" }
        require(activeTokenCount >= 2 && attention.indices.all { attention[it] == if (it < activeTokenCount) 1L else 0L }) {
            "Attention mask must contain a complete sentence followed by padding"
        }
    }

    public fun ids(): LongArray = inputIds.copyOf()

    public fun mask(): LongArray = attention.copyOf()

    public fun types(): LongArray = segments.copyOf()

    override fun toString(): String = "OnnxTokenInput(sequenceLength=$sequenceLength)"
}

/** Non-throwing, thread-safe cancellation; native completion still owns drain and cleanup. */
public interface OnnxOperation {
    public fun cancel()
}

public interface OnnxCompletionCallback {
    public fun onSuccess()

    public fun onFailure(reason: FailureReason)
}

/** Raw bounded FLOAT [1, sequenceLength, dimensions] output, after all per-run native resources drain. */
public interface OnnxEmbeddingCallback {
    public fun onOutput(
        values: FloatArray,
        sequenceLength: Int,
        dimensions: Int,
    )

    public fun onFailure(reason: FailureReason)
}

/**
 * CPU runtime boundary owned by one provider. Calls return promptly; blocking SDK work runs on workers.
 * Exactly one terminal callback is required, including after cancellation. It certifies that temporary
 * tensors/run options are retired and the session can be reused/unloaded. Cancellation never frees live
 * handles. Failed teardown retains/quarantines ownership for a retry; it must not report success.
 */
public interface OnnxEmbeddingBackend {
    public fun load(
        model: OnnxEmbeddingModel,
        completion: OnnxCompletionCallback,
    ): OnnxOperation

    public fun unload(completion: OnnxCompletionCallback): OnnxOperation

    public fun embed(
        input: OnnxTokenInput,
        callback: OnnxEmbeddingCallback,
    ): OnnxOperation
}

internal fun requireOnnxText(
    value: String,
    maximum: Int,
) {
    require(value.isNotBlank() && value.length <= maximum) { "Configuration text is outside its supported range" }
    var index = 0
    while (index < value.length) {
        val c = value[index++]
        require(c >= ' ' && !c.isLowSurrogate()) { "Configuration text must be valid Unicode without controls" }
        if (c.isHighSurrogate()) {
            require(
                index < value.length && value[index++].isLowSurrogate(),
            ) { "Configuration text must be valid Unicode" }
        }
    }
}
