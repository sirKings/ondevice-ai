package dev.ondevice.ai.models

import io.ktor.http.URLProtocol
import io.ktor.http.Url
import okio.ByteString.Companion.encodeUtf8
import okio.Path

/**
 * Trusted installation metadata supplied by the application, not by the download server.
 * A hash proves integrity against this manifest, not the trustworthiness or license of a model.
 */
public class ModelManifest(
    public val id: String,
    public val revision: String,
    public val sourceUrl: String,
    public val sizeBytes: Long,
    public val sha256: String,
    public val license: String,
) {
    init {
        require(SAFE_COMPONENT.matches(id)) { "Model identity must be a safe path component of at most 64 characters" }
        require(SAFE_COMPONENT.matches(revision)) { "Model revision must be a safe path component of at most 64 characters" }
        require(sizeBytes > 0) { "Model size must be positive" }
        require(SHA256.matches(sha256)) { "Model digest must be a lowercase SHA-256 hex digest" }
        require(license.isNotBlank()) { "Model license metadata is required" }
    }

    internal val url: Url = parseSource(sourceUrl)

    // Validated components cannot contain NUL. Hashing the identity also prevents
    // different IDs aliasing each other on case-insensitive private filesystems.
    internal val fileName: String = "${"$id\u0000$revision".encodeUtf8().sha256().hex()}-$sha256.model"

    /** Source URLs can contain signed credentials, so they are excluded. */
    override fun toString(): String = "ModelManifest(id=$id, revision=$revision)"
}

/** An installed file whose size and digest have been checked against [manifest]. */
public class VerifiedModel internal constructor(
    public val manifest: ModelManifest,
    public val path: Path,
) {
    override fun toString(): String = "VerifiedModel(id=${manifest.id}, revision=${manifest.revision})"
}

/** Safe failure categories; raw network/file exceptions and source URLs are not retained. */
public enum class ModelFailureReason {
    NETWORK,
    HTTP,
    AUTHENTICATION,
    RATE_LIMITED,
    INVALID_RESPONSE,
    SIZE_MISMATCH,
    INTEGRITY,
    STORAGE,
}

/** A model-management failure without credentials or source response bodies. */
public data class ModelFailure(
    public val reason: ModelFailureReason,
    public val httpStatus: Int? = null,
)

/** Expected single-operation outcomes; cancellation and programming errors propagate. */
public sealed interface ModelResult<out T> {
    public data class Success<T>(
        public val value: T,
    ) : ModelResult<T>

    public data class Failure(
        public val error: ModelFailure,
    ) : ModelResult<Nothing>
}

/** A cold installation stream. Each collection is an explicit authorized asset download. */
public sealed interface ModelDownloadEvent {
    public data class Progress(
        public val downloadedBytes: Long,
        public val totalBytes: Long,
    ) : ModelDownloadEvent

    public data class Completed(
        public val model: VerifiedModel,
    ) : ModelDownloadEvent

    public data class Failed(
        public val error: ModelFailure,
    ) : ModelDownloadEvent
}

private val SAFE_COMPONENT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
private val SHA256 = Regex("[0-9a-f]{64}")

private fun parseSource(value: String): Url {
    require(value.none { it.code <= 0x20 || it.code == 0x7f }) { "Model source must be an HTTPS URL" }
    val url =
        try {
            Url(value)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Model source must be an HTTPS URL")
        }
    require(url.protocol == URLProtocol.HTTPS && url.host.isNotBlank()) { "Model source must be an HTTPS URL" }
    require(url.user == null && url.password == null && url.fragment.isEmpty()) {
        "Model source must not contain user information or a fragment"
    }
    return url
}
