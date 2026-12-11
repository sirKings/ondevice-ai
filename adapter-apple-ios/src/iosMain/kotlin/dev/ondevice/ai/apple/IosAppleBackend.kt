@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.apple

import dev.ondevice.ai.apple.cinterop.ODA_APPLE_ABI_VERSION
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_COMPLETED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_COUNT
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_DRAINED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_FAILURE
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_SCHEMA_SUPPORTED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_SCHEMA_UNSUPPORTED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_SNAPSHOT
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_EVENT_STATUS
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_CHECK_SCHEMA
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_COUNT
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_COUNT_STRUCTURED
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_STATUS
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_STREAM
import dev.ondevice.ai.apple.cinterop.ODA_APPLE_REQUEST_STREAM_STRUCTURED
import dev.ondevice.ai.apple.cinterop.oda_apple_abi_version
import dev.ondevice.ai.apple.cinterop.oda_apple_cancel
import dev.ondevice.ai.apple.cinterop.oda_apple_start
import dev.ondevice.ai.core.ConstraintUnsupportedReason
import dev.ondevice.ai.core.FailureReason
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.flow.MutableStateFlow

/** Creates the native on-device provider. No Swift package or host-supplied backend is required. */
public fun AppleProvider.Companion.onDevice(): AppleProvider = AppleProvider(IosAppleBackend())

/**
 * Creates the fixed remote PCC provider. The flag records configured entitlement;
 * it cannot grant Apple's entitlement or authorize a request through the router.
 */
public fun AppleProvider.Companion.privateCloudCompute(entitlementGranted: Boolean = false): AppleProvider =
    AppleProvider(IosAppleBackend(AppleModelMode.PRIVATE_CLOUD_COMPUTE, entitlementGranted))

/**
 * Native Foundation Models backend carried by the iOS KLIB, with no Kotlin framework
 * dependency. Constructing it starts no model or network operation. Native callbacks
 * retain their Kotlin context until the Swift task has drained, including cancellation.
 */
public class IosAppleBackend(
    public override val mode: AppleModelMode = AppleModelMode.ON_DEVICE,
    private val privateCloudComputeEntitlementGranted: Boolean = false,
) : AppleStructuredBackend {
    init {
        check(oda_apple_abi_version() == ODA_APPLE_ABI_VERSION.toUInt()) { "Unsupported Apple native bridge ABI" }
    }

    public override fun status(callback: AppleStatusCallback): AppleOperation =
        start(AppleNativeCall(ODA_APPLE_REQUEST_STATUS.toInt(), callback::onFailure, status = callback::onStatus))

    public override fun countTokens(
        prompt: String,
        callback: AppleTokenCountCallback,
    ): AppleOperation = start(AppleNativeCall(ODA_APPLE_REQUEST_COUNT.toInt(), callback::onFailure, count = callback::onCount), prompt)

    public override fun stream(
        prompt: String,
        maxOutputTokens: Int,
        callback: AppleStreamCallback,
    ): AppleOperation = start(streamCall(ODA_APPLE_REQUEST_STREAM.toInt(), callback), prompt, maxOutputTokens = maxOutputTokens)

    public override fun checkSchema(
        schemaJson: String,
        callback: AppleSchemaCallback,
    ): AppleOperation =
        start(
            AppleNativeCall(
                ODA_APPLE_REQUEST_CHECK_SCHEMA.toInt(),
                callback::onFailure,
                supported = callback::onSupported,
                unsupported = callback::onUnsupported,
            ),
            schema = schemaJson,
        )

    public override fun countStructuredTokens(
        prompt: String,
        schemaJson: String,
        callback: AppleTokenCountCallback,
    ): AppleOperation =
        start(
            AppleNativeCall(ODA_APPLE_REQUEST_COUNT_STRUCTURED.toInt(), callback::onFailure, count = callback::onCount),
            prompt,
            schemaJson,
        )

    public override fun streamStructured(
        prompt: String,
        schemaJson: String,
        maxOutputTokens: Int,
        callback: AppleStreamCallback,
    ): AppleOperation = start(streamCall(ODA_APPLE_REQUEST_STREAM_STRUCTURED.toInt(), callback), prompt, schemaJson, maxOutputTokens)

    private fun streamCall(
        kind: Int,
        callback: AppleStreamCallback,
    ): AppleNativeCall = AppleNativeCall(kind, callback::onFailure, snapshot = callback::onSnapshot, completed = callback::onCompleted)

    private fun start(
        call: AppleNativeCall,
        prompt: String = "",
        schema: String = "",
        maxOutputTokens: Int = 0,
    ): AppleOperation {
        if (prompt.length > 1_048_576 || schema.length > 32_768) {
            call.fail(FailureReason.INVALID_REQUEST)
            return call
        }
        val promptBytes: ByteArray
        val schemaBytes: ByteArray
        try {
            promptBytes = prompt.encodeToByteArray(throwOnInvalidSequence = true)
            schemaBytes = schema.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            call.fail(FailureReason.INVALID_REQUEST)
            return call
        }
        if (promptBytes.size > 1_048_576 || schemaBytes.size > 131_072) {
            call.fail(FailureReason.INVALID_REQUEST)
            return call
        }
        val reference = StableRef.create(call)
        val id =
            promptBytes.usePinned { promptBuffer ->
                schemaBytes.usePinned { schemaBuffer ->
                    oda_apple_start(
                        if (mode == AppleModelMode.ON_DEVICE) 1 else 2,
                        if (privateCloudComputeEntitlementGranted) 1 else 0,
                        call.kind,
                        if (promptBytes.isEmpty()) null else promptBuffer.addressOf(0).reinterpret(),
                        promptBytes.size.toULong(),
                        if (schemaBytes.isEmpty()) null else schemaBuffer.addressOf(0).reinterpret(),
                        schemaBytes.size.toULong(),
                        maxOutputTokens,
                        reference.asCPointer(),
                        appleNativeCallback,
                    )
                }
            }
        if (id == 0uL) {
            // ABI rejection guarantees that no callback can hold or access this reference.
            reference.dispose()
            call.fail(FailureReason.PROTOCOL_VIOLATION)
        } else {
            call.acceptId(id)
        }
        return call
    }
}

private val appleNativeCallback =
    staticCFunction {
        context: COpaquePointer?,
        id: ULong,
        event: Int,
        code: Int,
        first: Long,
        second: Long,
        bytes: CPointer<UByteVar>?,
        length: ULong,
        ->
        if (context != null) {
            val reference = context.asStableRef<AppleNativeCall>()
            val call = reference.get()
            try {
                call.acceptId(id)
                val text =
                    if (event == ODA_APPLE_EVENT_SNAPSHOT.toInt()) {
                        require(length <= 1_048_576uL && (bytes != null || length == 0uL))
                        val decoded =
                            if (length == 0uL) {
                                ""
                            } else {
                                bytes!!.reinterpret<ByteVar>().readBytes(length.toInt()).decodeToString(throwOnInvalidSequence = true)
                            }
                        require(decoded.length <= 262_144)
                        decoded
                    } else {
                        require(bytes == null && length == 0uL)
                        null
                    }
                call.event(event, code, first, second, text)
            } catch (_: Throwable) {
                // No Kotlin exception may unwind through a Swift/C callback.
                try {
                    call.fail(FailureReason.PROTOCOL_VIOLATION)
                } catch (_: Throwable) {
                }
                call.cancel()
            } finally {
                if (event == ODA_APPLE_EVENT_DRAINED.toInt()) reference.dispose()
            }
        }
    }

/** Callbacks are serialized by the native ABI; cancellation and ID installation may race. */
internal class AppleNativeCall(
    val kind: Int,
    private val failure: (FailureReason) -> Unit,
    private val status: ((AppleAvailability, Int) -> Unit)? = null,
    private val count: ((Int, Boolean) -> Unit)? = null,
    private val snapshot: ((String) -> Unit)? = null,
    private val completed: ((Int, Int) -> Unit)? = null,
    private val supported: (() -> Unit)? = null,
    private val unsupported: ((ConstraintUnsupportedReason) -> Unit)? = null,
    private val cancelNative: (ULong) -> Unit = ::oda_apple_cancel,
) : AppleOperation {
    private val id = MutableStateFlow(0uL)
    private val cancelled = MutableStateFlow(false)
    private val terminal = MutableStateFlow(false)
    private var drained = false

    fun acceptId(value: ULong) {
        require(value != 0uL)
        check(id.compareAndSet(0uL, value) || id.value == value)
        if (cancelled.value) cancelNative(value)
    }

    override fun cancel() {
        cancelled.value = true
        val current = id.value
        if (current != 0uL) cancelNative(current)
    }

    fun fail(reason: FailureReason) {
        if (!cancelled.value && terminal.compareAndSet(false, true)) failure(reason)
    }

    fun event(
        event: Int,
        code: Int,
        first: Long,
        second: Long,
        text: String?,
    ) {
        if (event == ODA_APPLE_EVENT_DRAINED.toInt()) {
            check(!drained && code in 1..2 && first == 0L && second == 0L)
            drained = true
            if (!terminal.value && !cancelled.value) fail(FailureReason.PROTOCOL_VIOLATION)
            return
        }
        if (cancelled.value || terminal.value) return
        when (event) {
            ODA_APPLE_EVENT_STATUS.toInt() -> {
                check(kind == ODA_APPLE_REQUEST_STATUS.toInt() && first in 1..Int.MAX_VALUE.toLong() && second == 0L)
                val availability =
                    when (code) {
                        1 -> AppleAvailability.AVAILABLE
                        2 -> AppleAvailability.UNSUPPORTED_DEVICE
                        3 -> AppleAvailability.NOT_READY
                        4 -> AppleAvailability.NOT_ENABLED
                        5 -> AppleAvailability.MISSING_ENTITLEMENT
                        6 -> AppleAvailability.QUOTA_EXHAUSTED
                        else -> error("Invalid Apple availability code")
                    }
                terminal.value = true
                checkNotNull(status)(availability, first.toInt())
            }
            ODA_APPLE_EVENT_COUNT.toInt() -> {
                check(kind == ODA_APPLE_REQUEST_COUNT.toInt() || kind == ODA_APPLE_REQUEST_COUNT_STRUCTURED.toInt())
                check(code == 0 && first in 0..Int.MAX_VALUE.toLong() && second in 0..1)
                terminal.value = true
                checkNotNull(count)(first.toInt(), second == 1L)
            }
            ODA_APPLE_EVENT_SCHEMA_SUPPORTED.toInt() -> {
                check(kind == ODA_APPLE_REQUEST_CHECK_SCHEMA.toInt() && code == 0 && first == 0L && second == 0L)
                terminal.value = true
                checkNotNull(supported)()
            }
            ODA_APPLE_EVENT_SCHEMA_UNSUPPORTED.toInt() -> {
                check(kind == ODA_APPLE_REQUEST_CHECK_SCHEMA.toInt() && first == 0L && second == 0L)
                val reason =
                    when (code) {
                        1 -> ConstraintUnsupportedReason.UNSUPPORTED_SHAPE
                        2 -> ConstraintUnsupportedReason.UNSUPPORTED_RANGE
                        3 -> ConstraintUnsupportedReason.UNSUPPORTED_FEATURE
                        4 -> ConstraintUnsupportedReason.UNAVAILABLE_BACKEND
                        else -> error("Invalid Apple schema code")
                    }
                terminal.value = true
                checkNotNull(unsupported)(reason)
            }
            ODA_APPLE_EVENT_SNAPSHOT.toInt() -> {
                check(kind == ODA_APPLE_REQUEST_STREAM.toInt() || kind == ODA_APPLE_REQUEST_STREAM_STRUCTURED.toInt())
                check(code == 0 && first == 0L && second == 0L)
                checkNotNull(snapshot)(checkNotNull(text))
            }
            ODA_APPLE_EVENT_COMPLETED.toInt() -> {
                check(kind == ODA_APPLE_REQUEST_STREAM.toInt() || kind == ODA_APPLE_REQUEST_STREAM_STRUCTURED.toInt())
                check(code == 0 && first in -1..Int.MAX_VALUE.toLong() && second in -1..Int.MAX_VALUE.toLong())
                terminal.value = true
                checkNotNull(completed)(first.toInt(), second.toInt())
            }
            ODA_APPLE_EVENT_FAILURE.toInt() -> {
                check(first == 0L && second == 0L)
                fail(
                    when (code) {
                        1 -> FailureReason.UNAVAILABLE
                        2 -> FailureReason.NETWORK
                        3 -> FailureReason.RATE_LIMITED
                        4 -> FailureReason.QUOTA_EXHAUSTED
                        5 -> FailureReason.AUTHENTICATION_FAILED
                        6 -> FailureReason.BLOCKED
                        7 -> FailureReason.INVALID_OUTPUT
                        8 -> FailureReason.CONTEXT_EXCEEDED
                        9 -> FailureReason.INVALID_REQUEST
                        10 -> FailureReason.PROTOCOL_VIOLATION
                        else -> FailureReason.PROTOCOL_VIOLATION
                    },
                )
            }
            else -> error("Invalid Apple native event")
        }
    }
}
