import CLiteRTLM
import Foundation
import OnDeviceAI
import OnDeviceAIConstraints

internal final class LiteRTEngineHandle {
    let raw: OpaquePointer
    init(_ raw: OpaquePointer) { self.raw = raw }
}

internal final class LiteRTConversationHandle {
    let raw: OpaquePointer
    // Retained until wait_until_done succeeds and the conversation is deleted.
    var callbackContext: AnyObject?
    init(_ raw: OpaquePointer) { self.raw = raw }
}

internal struct LiteRTNativeChunk {
    var json: String?
    var isFinal: Bool
    var failure: FailureReason?
}

internal protocol LiteRTNativeAPI: AnyObject {
    func createEngine(model: LiteRtModel) throws -> LiteRTEngineHandle
    func deleteEngine(_ engine: LiteRTEngineHandle)
    func createConversation(engine: LiteRTEngineHandle, schemaJson: String?) throws -> LiteRTConversationHandle
    func deleteConversation(_ conversation: LiteRTConversationHandle)
    func renderInput(conversation: LiteRTConversationHandle, message: String) throws -> String
    func tokenize(engine: LiteRTEngineHandle, text: String) throws -> Int32
    func startStream(
        conversation: LiteRTConversationHandle,
        message: String,
        maxOutputTokens: Int32,
        schemaJson: String?,
        receive: @escaping (LiteRTNativeChunk) -> Void
    ) throws
    func cancel(_ conversation: LiteRTConversationHandle)
    func waitUntilDone(_ conversation: LiteRTConversationHandle) throws
}

internal final class LiteRTCAPIRuntime: LiteRTNativeAPI {
    func createEngine(model: LiteRtModel) throws -> LiteRTEngineHandle {
        try Self.requireSupportedAPI()
        guard !model.path.isEmpty, !model.path.utf8.contains(0) else {
            throw LiteRTRuntimeFailure(.invalidRequest)
        }
        var settings: OpaquePointer?
        try checked(litert_lm_engine_settings_create(model.path, "cpu", nil, nil, &settings))
        guard let settings else { throw LiteRTRuntimeFailure(.protocolViolation) }
        defer { litert_lm_engine_settings_delete(settings) }
        try checked(litert_lm_engine_settings_set_max_num_tokens(settings, model.contextWindowTokens))
        // A conservative CPU default avoids consuming every device core.
        try checked(litert_lm_engine_settings_set_num_threads(settings, 2))
        var engine: OpaquePointer?
        try checked(litert_lm_engine_create(settings, &engine))
        guard let engine else { throw LiteRTRuntimeFailure(.protocolViolation) }
        return LiteRTEngineHandle(engine)
    }

    func deleteEngine(_ engine: LiteRTEngineHandle) {
        litert_lm_engine_delete(engine.raw)
    }

    func createConversation(engine: LiteRTEngineHandle, schemaJson: String?) throws -> LiteRTConversationHandle {
        let config = try Self.conversationConfig(schemaJson: schemaJson)
        defer { litert_lm_conversation_config_delete(config) }
        var conversation: OpaquePointer?
        try checked(litert_lm_conversation_create(engine.raw, config, &conversation))
        guard let conversation else { throw LiteRTRuntimeFailure(.protocolViolation) }
        return LiteRTConversationHandle(conversation)
    }

    internal static func conversationConfig(schemaJson: String?) throws -> OpaquePointer {
        if let schemaJson { _ = try NativeConstraintSchema(json: schemaJson) }
        var config: OpaquePointer?
        try checked(litert_lm_conversation_config_create(&config))
        guard let config else { throw LiteRTRuntimeFailure(.protocolViolation) }
        do {
            try checked(litert_lm_conversation_config_set_tools(config, "[]"))
            try checked(litert_lm_conversation_config_set_stream_tool_calls(config, false, nil))
            if schemaJson != nil {
                try checked(litert_lm_conversation_config_set_enable_constrained_decoding(config, true))
                try checked(litert_lm_conversation_config_set_constraint_provider(config, kLiteRtLmConstraintProviderTypeLlGuidance))
            }
            var thinking: OpaquePointer?
            try checked(litert_lm_thinking_config_create(&thinking))
            guard let thinking else { throw LiteRTRuntimeFailure(.protocolViolation) }
            defer { litert_lm_thinking_config_delete(thinking) }
            try checked(litert_lm_thinking_config_set_enable_thinking(thinking, false))
            try checked(litert_lm_conversation_config_set_thinking_config(config, thinking))
            return config
        } catch {
            litert_lm_conversation_config_delete(config)
            throw error
        }
    }

    func deleteConversation(_ conversation: LiteRTConversationHandle) {
        litert_lm_conversation_delete(conversation.raw)
        conversation.callbackContext = nil
    }

    func renderInput(conversation: LiteRTConversationHandle, message: String) throws -> String {
        var messagePointer: UnsafePointer<CChar>?
        try checked(litert_lm_conversation_render_message_to_string(conversation.raw, message, &messagePointer))
        guard let messagePointer else { throw LiteRTRuntimeFailure(.protocolViolation) }
        // A fresh conversation renders its full first turn, including the
        // preface and generation prefix. Adding render_preface would count it twice.
        return try copiedCString(messagePointer, maximumBytes: Self.maximumRenderedBytes)
    }

    func tokenize(engine: LiteRTEngineHandle, text: String) throws -> Int32 {
        var result: OpaquePointer?
        try checked(litert_lm_engine_tokenize(engine.raw, text, &result))
        guard let result else { throw LiteRTRuntimeFailure(.protocolViolation) }
        defer { litert_lm_tokenize_result_delete(result) }
        var count = 0
        try checked(litert_lm_tokenize_result_get_num_tokens(result, &count))
        guard let bounded = Int32(exactly: count), bounded >= 0 else {
            throw LiteRTRuntimeFailure(.protocolViolation)
        }
        return bounded
    }

    func startStream(
        conversation: LiteRTConversationHandle,
        message: String,
        maxOutputTokens: Int32,
        schemaJson: String?,
        receive: @escaping (LiteRTNativeChunk) -> Void
    ) throws {
        let args = try Self.conversationArgs(maxOutputTokens: maxOutputTokens, schemaJson: schemaJson)
        defer { litert_lm_conversation_optional_args_delete(args) }
        let context = LiteRTCStreamContext(receive: receive)
        conversation.callbackContext = context
        try checked(litert_lm_conversation_send_message_stream(
            conversation.raw, message, nil, args, liteRTCStreamCallback,
            Unmanaged.passUnretained(context).toOpaque()
        ))
    }

    internal static func conversationArgs(maxOutputTokens: Int32, schemaJson: String?) throws -> OpaquePointer {
        guard maxOutputTokens > 0 else { throw LiteRTRuntimeFailure(.invalidRequest) }
        if let schemaJson { _ = try NativeConstraintSchema(json: schemaJson) }
        var args: OpaquePointer?
        try checked(litert_lm_conversation_optional_args_create(&args))
        guard let args else { throw LiteRTRuntimeFailure(.protocolViolation) }
        do {
            try checked(litert_lm_conversation_optional_args_set_max_output_tokens(args, maxOutputTokens))
            if let schemaJson {
                try checked(litert_lm_conversation_optional_args_set_constraint(args, kLiteRtLmConstraintTypeJsonSchema, schemaJson))
            }
            return args
        } catch {
            litert_lm_conversation_optional_args_delete(args)
            throw error
        }
    }

    func cancel(_ conversation: LiteRTConversationHandle) {
        // Only the canonical status is observed. SDK error strings can contain
        // model paths or user text and never cross the bridge or enter adapter logs.
        _ = litert_lm_conversation_cancel_process(conversation.raw)
    }

    func waitUntilDone(_ conversation: LiteRTConversationHandle) throws {
        var status: LiteRtLmStatusCode
        repeat {
            status = litert_lm_conversation_wait_until_done(conversation.raw)
            // The pinned SDK's default wait has a ten-minute timeout. A timeout
            // does not certify drain, so retain ownership and continue waiting.
        } while status == kLiteRtLmStatusDeadlineExceeded
        try checked(status)
    }

    internal static func requireSupportedAPI() throws {
        var major: Int32 = 0
        var minor: Int32 = 0
        var patch: Int32 = 0
        try checked(litert_lm_get_api_version(&major, &minor, &patch))
        guard major == 1, minor >= 1 else { throw LiteRTRuntimeFailure(.unavailable) }
    }

    private static let maximumRenderedBytes = 8 * 1_024 * 1_024
}

private final class LiteRTCStreamContext {
    let receive: (LiteRTNativeChunk) -> Void
    init(receive: @escaping (LiteRTNativeChunk) -> Void) { self.receive = receive }
}

private let liteRTCStreamCallback: LiteRtLmStreamCallback = { contextPointer, chunk in
    guard let contextPointer else { return }
    let context = Unmanaged<LiteRTCStreamContext>.fromOpaque(contextPointer).takeUnretainedValue()
    guard let chunk else {
        context.receive(LiteRTNativeChunk(isFinal: true, failure: .protocolViolation))
        return
    }
    do {
        var isFinal = false
        try checked(litert_lm_stream_chunk_is_final(chunk, &isFinal))
        var error: UnsafePointer<CChar>?
        try checked(litert_lm_stream_chunk_get_error(chunk, &error))
        guard error == nil else {
            // The chunk API has no canonical error code. Do not inspect or
            // forward its diagnostic string to guess a more specific category.
            context.receive(LiteRTNativeChunk(isFinal: isFinal, failure: .protocolViolation))
            return
        }
        var text: UnsafePointer<CChar>?
        try checked(litert_lm_stream_chunk_get_text(chunk, &text))
        let copied = try text.map { try copiedCString($0, maximumBytes: liteRTMaximumChunkBytes) }
        context.receive(LiteRTNativeChunk(json: copied, isFinal: isFinal))
    } catch {
        context.receive(LiteRTNativeChunk(isFinal: true, failure: liteRTFailureReason(error)))
    }
}

internal struct LiteRTRuntimeFailure: Error {
    let reason: FailureReason
    init(_ reason: FailureReason) { self.reason = reason }
}

internal func liteRTFailureReason(_ error: Error) -> FailureReason {
    if error is NativeConstraintFailure { return .invalidRequest }
    return (error as? LiteRTRuntimeFailure)?.reason ?? .protocolViolation
}

private func checked(_ status: LiteRtLmStatusCode) throws {
    guard status != kLiteRtLmStatusOk else { return }
    let reason: FailureReason
    switch status {
    case kLiteRtLmStatusInvalidArgument: reason = .invalidRequest
    case kLiteRtLmStatusOutOfRange: reason = .contextExceeded
    case kLiteRtLmStatusCancelled, kLiteRtLmStatusDeadlineExceeded,
         kLiteRtLmStatusNotFound, kLiteRtLmStatusResourceExhausted,
         kLiteRtLmStatusFailedPrecondition, kLiteRtLmStatusUnimplemented,
         kLiteRtLmStatusUnavailable: reason = .unavailable
    default: reason = .protocolViolation
    }
    throw LiteRTRuntimeFailure(reason)
}

private func copiedCString(_ pointer: UnsafePointer<CChar>, maximumBytes: Int) throws -> String {
    var count = 0
    while count <= maximumBytes, pointer[count] != 0 { count += 1 }
    guard count <= maximumBytes,
          let text = String(bytes: UnsafeBufferPointer(start: pointer, count: count).map { UInt8(bitPattern: $0) }, encoding: .utf8)
    else { throw LiteRTRuntimeFailure(.protocolViolation) }
    return text
}
