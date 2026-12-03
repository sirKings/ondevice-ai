package dev.ondevice.ai.mlkit

import dev.ondevice.ai.core.ProviderFailure

/** Explicit progress of an OS-managed ML Kit model download. */
public sealed interface MlKitDownloadEvent {
    /** [totalBytes] is null if the SDK does not know the download size. */
    public data class Started(
        public val totalBytes: Long?,
    ) : MlKitDownloadEvent

    /** Cumulative downloaded bytes reported by the SDK. */
    public data class Progress(
        public val bytesDownloaded: Long,
    ) : MlKitDownloadEvent

    /** The SDK download completed and its flow closed normally. */
    public data object Completed : MlKitDownloadEvent

    /** A content-free terminal operational failure. */
    public data class Failed(
        public val failure: ProviderFailure,
    ) : MlKitDownloadEvent
}
