package dev.ondevice.ai.litert

import dev.ondevice.ai.core.FailureReason

/** A trusted, already installed model. This adapter never downloads files or contacts a server. */
public class LiteRtModel(
    public val path: String,
    public val contextWindowTokens: Int,
    public val maxOutputTokens: Int,
    public val estimatedResidentBytes: Long,
) {
    init {
        require(path.isNotBlank() && '\u0000' !in path) { "Model path must be valid" }
        require(contextWindowTokens > 0) { "Context capacity must be positive" }
        require(maxOutputTokens in 1..contextWindowTokens) { "Output capacity must fit the context" }
        require(estimatedResidentBytes > 0) { "Resident memory estimate must be positive" }
    }
}

/** Thread-safe, idempotent, non-throwing cancellation. Cancellation still requires a terminal callback. */
public interface LiteRtOperation {
    public fun cancel()
}

public interface LiteRtCompletionCallback {
    public fun onSuccess()

    public fun onFailure(reason: FailureReason)
}

public interface LiteRtTokenCountCallback {
    public fun onCount(
        tokens: Int,
        exact: Boolean,
    )

    public fun onFailure(reason: FailureReason)
}

/** Ordered deltas followed by one terminal callback. Usage -1 means unknown. */
public interface LiteRtStreamCallback {
    public fun onDelta(text: String)

    public fun onCompleted(
        inputTokens: Int,
        outputTokens: Int,
    )

    public fun onFailure(reason: FailureReason)
}

/**
 * Native CPU runtime boundary. All methods return promptly and run blocking SDK work off the UI thread.
 * The provider serializes calls. A backend belongs to exactly one provider.
 *
 * Every operation MUST eventually issue one terminal callback, including after cancellation. That callback
 * certifies that operation-owned native callbacks have drained. Failed cleanup may retain native resources;
 * the backend must quarantine them, reject new inference, and retry their deletion during unload. The
 * provider confirms unload after any failed or cancelled load before releasing memory. Unload is idempotent.
 * Every generation uses a fresh conversation, enforces the output cap in native decoding, and deletes the
 * conversation before its terminal callback. Never invoke another provider or expose native diagnostics.
 *
 * Native initialization cannot necessarily be interrupted. Cancellation may wait for it to finish and clean
 * up. Implementations must coordinate cancellation with deletion and never delete handles inside callbacks.
 */
public interface LiteRtBackend {
    public fun load(
        model: LiteRtModel,
        callback: LiteRtCompletionCallback,
    ): LiteRtOperation

    public fun unload(callback: LiteRtCompletionCallback): LiteRtOperation

    public fun countTokens(
        prompt: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation

    public fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation
}

/**
 * Optional native JSON-schema extension. The original text backend contract stays unchanged.
 * [schemaJson] must come from the trusted, bounded core JSON constraint profile. Implementations
 * must install both the native schema provider and the per-request decoding constraint; they
 * must never silently downgrade a structured request to unconstrained text.
 *
 * Counts include the complete prompt, schema, and engine framing. All cancellation, draining,
 * and resource-ownership guarantees of [LiteRtBackend] apply to these operations too.
 */
public interface LiteRtStructuredBackend : LiteRtBackend {
    public fun countStructuredTokens(
        prompt: String,
        schemaJson: String,
        callback: LiteRtTokenCountCallback,
    ): LiteRtOperation

    public fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: LiteRtStreamCallback,
    ): LiteRtOperation
}
