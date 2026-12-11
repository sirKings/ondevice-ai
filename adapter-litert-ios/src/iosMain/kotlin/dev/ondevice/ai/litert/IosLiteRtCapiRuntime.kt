@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.ondevice.ai.litert

import dev.ondevice.ai.core.FailureReason
import dev.ondevice.ai.litert.cinterop.LiteRtLmStatusCode
import dev.ondevice.ai.litert.cinterop.kLiteRtLmConstraintProviderTypeLlGuidance
import dev.ondevice.ai.litert.cinterop.kLiteRtLmConstraintTypeJsonSchema
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusCancelled
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusDeadlineExceeded
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusFailedPrecondition
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusInvalidArgument
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusNotFound
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusOk
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusOutOfRange
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusResourceExhausted
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusUnavailable
import dev.ondevice.ai.litert.cinterop.kLiteRtLmStatusUnimplemented
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_cancel_process
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_create
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_set_constraint_provider
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_set_enable_constrained_decoding
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_set_stream_tool_calls
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_set_thinking_config
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_config_set_tools
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_create
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_optional_args_create
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_optional_args_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_optional_args_set_constraint
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_optional_args_set_max_output_tokens
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_render_message_to_string
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_send_message_stream
import dev.ondevice.ai.litert.cinterop.litert_lm_conversation_wait_until_done
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_create
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_create
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_set_cache_dir
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_set_max_num_tokens
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_settings_set_num_threads
import dev.ondevice.ai.litert.cinterop.litert_lm_engine_tokenize
import dev.ondevice.ai.litert.cinterop.litert_lm_get_api_version
import dev.ondevice.ai.litert.cinterop.litert_lm_stream_chunk_get_error
import dev.ondevice.ai.litert.cinterop.litert_lm_stream_chunk_get_text
import dev.ondevice.ai.litert.cinterop.litert_lm_stream_chunk_is_final
import dev.ondevice.ai.litert.cinterop.litert_lm_thinking_config_create
import dev.ondevice.ai.litert.cinterop.litert_lm_thinking_config_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_thinking_config_set_enable_thinking
import dev.ondevice.ai.litert.cinterop.litert_lm_tokenize_result_delete
import dev.ondevice.ai.litert.cinterop.litert_lm_tokenize_result_get_num_tokens
import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.value

internal class CapiIosLiteRtRuntime(
    private val cacheDirectory: (String) -> String = ::iosLiteRtCacheDirectory,
    private val setCacheDirectory: (COpaquePointer, String) -> LiteRtLmStatusCode = ::iosLiteRtSetCacheDirectory,
) : IosLiteRtRuntime {
    override fun createEngine(model: LiteRtModel): IosLiteRtEngine =
        memScoped {
            iosLiteRtCheckApi()
            if (iosLiteRtUtf8(model.path, FailureReason.INVALID_REQUEST).isEmpty() || '\u0000' in model.path) {
                iosLiteRtFail(FailureReason.INVALID_REQUEST)
            }
            val output = alloc<COpaquePointerVar>()
            output.value = null
            iosLiteRtCheck(litert_lm_engine_settings_create(model.path.cstr.ptr, "cpu".cstr.ptr, null, null, output.ptr.reinterpret()))
            val settings = output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
            try {
                iosLiteRtCheck(setCacheDirectory(settings, cacheDirectory(model.path)))
                iosLiteRtCheck(litert_lm_engine_settings_set_max_num_tokens(settings.reinterpret(), model.contextWindowTokens))
                iosLiteRtCheck(litert_lm_engine_settings_set_num_threads(settings.reinterpret(), 2))
                output.value = null
                iosLiteRtCheck(litert_lm_engine_create(settings.reinterpret(), output.ptr.reinterpret()))
                CapiIosLiteRtEngine(output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION))
            } finally {
                litert_lm_engine_settings_delete(settings.reinterpret())
            }
        }
}

internal fun iosLiteRtSetCacheDirectory(
    settings: COpaquePointer,
    directory: String,
): LiteRtLmStatusCode =
    memScoped {
        litert_lm_engine_settings_set_cache_dir(settings.reinterpret(), directory.cstr.ptr)
    }

private class CapiIosLiteRtEngine(
    private var handle: COpaquePointer?,
) : IosLiteRtEngine {
    override fun conversation(schemaJson: String?): IosLiteRtConversation =
        memScoped {
            val engine = handle ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
            val config = iosLiteRtConversationConfig(schemaJson)
            try {
                val output = alloc<COpaquePointerVar>()
                output.value = null
                iosLiteRtCheck(litert_lm_conversation_create(engine.reinterpret(), config.reinterpret(), output.ptr.reinterpret()))
                CapiIosLiteRtConversation(output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION))
            } finally {
                litert_lm_conversation_config_delete(config.reinterpret())
            }
        }

    override fun tokenize(text: String): Int =
        memScoped {
            val engine = handle ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
            val output = alloc<COpaquePointerVar>()
            output.value = null
            iosLiteRtCheck(litert_lm_engine_tokenize(engine.reinterpret(), text.cstr.ptr, output.ptr.reinterpret()))
            val result = output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
            try {
                val count = alloc<ULongVar>()
                count.value = 0u
                iosLiteRtCheck(litert_lm_tokenize_result_get_num_tokens(result.reinterpret(), count.ptr))
                if (count.value > Int.MAX_VALUE.toULong()) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
                count.value.toInt()
            } finally {
                litert_lm_tokenize_result_delete(result.reinterpret())
            }
        }

    override fun close() {
        handle?.let { litert_lm_engine_delete(it.reinterpret()) }
        handle = null
    }
}

private class CapiIosLiteRtConversation(
    private var handle: COpaquePointer?,
) : IosLiteRtConversation {
    private var context: StableRef<IosLiteRtCContext>? = null
    private var streamAttempted = false
    private var drained = false

    override fun renderInput(message: String): String =
        memScoped {
            val conversation = handle ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
            val output = alloc<CPointerVar<ByteVar>>()
            output.value = null
            iosLiteRtCheck(litert_lm_conversation_render_message_to_string(conversation.reinterpret(), message.cstr.ptr, output.ptr))
            iosLiteRtCopyCString(output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION), 8 * 1_024 * 1_024)
        }

    override fun start(
        message: String,
        maxOutputTokens: Int,
        schemaJson: String?,
        receive: (IosLiteRtChunk) -> Unit,
    ) {
        val conversation = handle ?: iosLiteRtFail(FailureReason.UNAVAILABLE)
        if (streamAttempted || context != null) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
        val args = iosLiteRtConversationArgs(maxOutputTokens, schemaJson)
        try {
            val callback = StableRef.create(IosLiteRtCContext(receive))
            context = callback
            streamAttempted = true
            memScoped {
                iosLiteRtCheck(
                    litert_lm_conversation_send_message_stream(
                        conversation.reinterpret(),
                        message.cstr.ptr,
                        null,
                        args.reinterpret(),
                        iosLiteRtCStreamCallback.reinterpret(),
                        callback.asCPointer(),
                    ),
                )
            }
        } finally {
            litert_lm_conversation_optional_args_delete(args.reinterpret())
        }
    }

    override fun cancel() {
        handle?.let { litert_lm_conversation_cancel_process(it.reinterpret()) }
    }

    override fun waitUntilDone() {
        val conversation = handle ?: return
        var status: LiteRtLmStatusCode
        do {
            status = litert_lm_conversation_wait_until_done(conversation.reinterpret())
            // The native ten-minute timeout does not certify drain. Keep both
            // the C callback StableRef and conversation until waiting succeeds.
        } while (status == kLiteRtLmStatusDeadlineExceeded)
        iosLiteRtCheck(status)
        drained = true
    }

    override fun close() {
        if (streamAttempted && !drained) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
        handle?.let { litert_lm_conversation_delete(it.reinterpret()) }
        handle = null
        context?.dispose()
        context = null
    }
}

internal fun iosLiteRtConversationConfig(schemaJson: String?): COpaquePointer =
    memScoped {
        iosLiteRtSchema(schemaJson)
        val output = alloc<COpaquePointerVar>()
        output.value = null
        iosLiteRtCheck(litert_lm_conversation_config_create(output.ptr.reinterpret()))
        val config = output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
        try {
            iosLiteRtCheck(litert_lm_conversation_config_set_tools(config.reinterpret(), "[]".cstr.ptr))
            iosLiteRtCheck(litert_lm_conversation_config_set_stream_tool_calls(config.reinterpret(), false, null))
            if (schemaJson != null) {
                iosLiteRtCheck(litert_lm_conversation_config_set_enable_constrained_decoding(config.reinterpret(), true))
                iosLiteRtCheck(
                    litert_lm_conversation_config_set_constraint_provider(config.reinterpret(), kLiteRtLmConstraintProviderTypeLlGuidance),
                )
            }
            output.value = null
            iosLiteRtCheck(litert_lm_thinking_config_create(output.ptr.reinterpret()))
            val thinking = output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
            try {
                iosLiteRtCheck(litert_lm_thinking_config_set_enable_thinking(thinking.reinterpret(), false))
                iosLiteRtCheck(litert_lm_conversation_config_set_thinking_config(config.reinterpret(), thinking.reinterpret()))
            } finally {
                litert_lm_thinking_config_delete(thinking.reinterpret())
            }
            config
        } catch (error: Throwable) {
            litert_lm_conversation_config_delete(config.reinterpret())
            throw error
        }
    }

internal fun iosLiteRtConversationArgs(
    maxOutputTokens: Int,
    schemaJson: String?,
): COpaquePointer =
    memScoped {
        if (maxOutputTokens <= 0) iosLiteRtFail(FailureReason.INVALID_REQUEST)
        iosLiteRtSchema(schemaJson)
        val output = alloc<COpaquePointerVar>()
        output.value = null
        iosLiteRtCheck(litert_lm_conversation_optional_args_create(output.ptr.reinterpret()))
        val args = output.value ?: iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
        try {
            iosLiteRtCheck(litert_lm_conversation_optional_args_set_max_output_tokens(args.reinterpret(), maxOutputTokens))
            if (schemaJson != null) {
                iosLiteRtCheck(
                    litert_lm_conversation_optional_args_set_constraint(
                        args.reinterpret(),
                        kLiteRtLmConstraintTypeJsonSchema,
                        schemaJson.cstr.ptr,
                    ),
                )
            }
            args
        } catch (error: Throwable) {
            litert_lm_conversation_optional_args_delete(args.reinterpret())
            throw error
        }
    }

internal fun iosLiteRtCheckApi() {
    memScoped {
        val major = alloc<IntVar>()
        val minor = alloc<IntVar>()
        val patch = alloc<IntVar>()
        major.value = 0
        minor.value = 0
        patch.value = 0
        iosLiteRtCheck(litert_lm_get_api_version(major.ptr, minor.ptr, patch.ptr))
        if (major.value != 1 || minor.value < 1) iosLiteRtFail(FailureReason.UNAVAILABLE)
    }
}

internal fun iosLiteRtCheck(status: LiteRtLmStatusCode) {
    if (status == kLiteRtLmStatusOk) return
    iosLiteRtFail(
        when (status) {
            kLiteRtLmStatusInvalidArgument -> FailureReason.INVALID_REQUEST
            kLiteRtLmStatusOutOfRange -> FailureReason.CONTEXT_EXCEEDED
            kLiteRtLmStatusCancelled, kLiteRtLmStatusDeadlineExceeded, kLiteRtLmStatusNotFound,
            kLiteRtLmStatusResourceExhausted, kLiteRtLmStatusFailedPrecondition,
            kLiteRtLmStatusUnimplemented, kLiteRtLmStatusUnavailable,
            -> FailureReason.UNAVAILABLE
            else -> FailureReason.PROTOCOL_VIOLATION
        },
    )
}

internal fun iosLiteRtCopyCString(
    pointer: CPointer<ByteVar>,
    maximumBytes: Int,
): String {
    var count = 0
    while (count <= maximumBytes && pointer[count] != 0.toByte()) count++
    if (count > maximumBytes) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
    return try {
        pointer.readBytes(count).decodeToString(throwOnInvalidSequence = true)
    } catch (_: Throwable) {
        iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
    }
}

private class IosLiteRtCContext(
    val receive: (IosLiteRtChunk) -> Unit,
)

private val iosLiteRtCStreamCallback =
    staticCFunction { context: COpaquePointer?, rawChunk: COpaquePointer? ->
        if (context != null) {
            val receiver = context.asStableRef<IosLiteRtCContext>().get()
            try {
                if (rawChunk == null) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
                val chunk =
                    memScoped {
                        val final = alloc<BooleanVar>()
                        final.value = false
                        iosLiteRtCheck(litert_lm_stream_chunk_is_final(rawChunk.reinterpret(), final.ptr))
                        val output = alloc<CPointerVar<ByteVar>>()
                        output.value = null
                        iosLiteRtCheck(litert_lm_stream_chunk_get_error(rawChunk.reinterpret(), output.ptr))
                        // Observe presence only; diagnostics may contain prompts or paths.
                        if (output.value != null) iosLiteRtFail(FailureReason.PROTOCOL_VIOLATION)
                        iosLiteRtCheck(litert_lm_stream_chunk_get_text(rawChunk.reinterpret(), output.ptr))
                        IosLiteRtChunk(output.value?.let { iosLiteRtCopyCString(it, 1_024 * 1_024) }, final.value)
                    }
                receiver.receive(chunk)
            } catch (error: Throwable) {
                try {
                    receiver.receive(IosLiteRtChunk(isFinal = true, failure = iosLiteRtReason(error)))
                } catch (_: Throwable) {
                    // Never unwind a Kotlin exception through the native callback ABI.
                }
            }
        }
    }
