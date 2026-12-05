package dev.ondevice.ai.apple

import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.FailureReason

/** The execution destination is fixed for a backend's lifetime. PCC is remote. */
public enum class AppleModelMode {
    ON_DEVICE,
    PRIVATE_CLOUD_COMPUTE,
}

/** Native availability without prompt content or arbitrary SDK diagnostics. */
public enum class AppleAvailability {
    AVAILABLE,
    UNSUPPORTED_DEVICE,
    NOT_READY,
    NOT_ENABLED,
    MISSING_ENTITLEMENT,
    QUOTA_EXHAUSTED,
}

/** A native operation handle. [cancel] must be thread-safe, idempotent, and non-throwing. */
public interface AppleOperation {
    public fun cancel()
}

/** A one-shot native status callback. Duplicate and late results are ignored. */
public interface AppleStatusCallback {
    public fun onStatus(
        availability: AppleAvailability,
        contextWindowTokens: Int,
    )

    public fun onFailure(reason: FailureReason)
}

/** A one-shot native input-token callback. An estimate must never be marked exact. */
public interface AppleTokenCountCallback {
    public fun onCount(
        tokens: Int,
        exact: Boolean,
    )

    public fun onFailure(reason: FailureReason)
}

/**
 * Ordered native stream callbacks. Snapshots replace the previous text. Native code
 * emits one terminal callback, after which late callbacks are ignored. Usage -1 means
 * unavailable; otherwise counts must be non-negative. No callback may throw.
 */
public interface AppleStreamCallback {
    public fun onSnapshot(text: String)

    public fun onCompleted(
        inputTokens: Int,
        outputTokens: Int,
    )

    public fun onFailure(reason: FailureReason)
}

/**
 * Swift-friendly reverse-import boundary for Foundation Models.
 *
 * Methods start an operation and return promptly, even when callbacks complete
 * synchronously. The host retains the backend through [AppleProvider]. Implementations
 * must not change [mode], forward requests to another destination, or perform implicit
 * cloud fallback. Every operation must eventually callback unless cancelled.
 */
public interface AppleBackend {
    public val mode: AppleModelMode

    public fun status(callback: AppleStatusCallback): AppleOperation

    public fun countTokens(
        prompt: String,
        callback: AppleTokenCountCallback,
    ): AppleOperation

    public fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: AppleStreamCallback,
    ): AppleOperation
}

/** Optional runtime-schema support. Existing text-only Swift implementations remain valid. */
public interface AppleStructuredBackend : AppleBackend {
    public fun checkSchema(
        schemaJson: String,
        callback: AppleSchemaCallback,
    ): AppleOperation

    public fun countStructuredTokens(
        prompt: String,
        schemaJson: String,
        callback: AppleTokenCountCallback,
    ): AppleOperation

    /** Emits replaceable JSON previews and a complete final JSON snapshot before completion. */
    public fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: AppleStreamCallback,
    ): AppleOperation
}

public interface AppleSchemaCallback {
    public fun onSupported()

    public fun onUnsupported(reason: ConstraintUnsupportedReason)

    public fun onFailure(reason: FailureReason)
}
