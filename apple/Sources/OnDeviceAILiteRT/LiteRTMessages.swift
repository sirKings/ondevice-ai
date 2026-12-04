import Foundation
import OnDeviceAI

internal let liteRTMaximumChunkBytes = 1_024 * 1_024
private let liteRTMaximumPromptBytes = 4 * 1_024 * 1_024

internal func liteRTUserMessage(_ prompt: String) throws -> String {
    guard !prompt.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
          !prompt.utf8.contains(0), prompt.utf8.count <= liteRTMaximumPromptBytes else {
        throw LiteRTRuntimeFailure(.invalidRequest)
    }
    let message: [String: Any] = [
        "role": "user",
        "content": [["type": "text", "text": prompt]],
    ]
    let bytes = try JSONSerialization.data(withJSONObject: message)
    guard let text = String(data: bytes, encoding: .utf8) else { throw LiteRTRuntimeFailure(.invalidRequest) }
    return text
}

/// Native conversation chunks contain JSON messages with incremental content.
/// Reasoning channels stay private, and unsupported modalities/tool calls fail
/// closed instead of being silently interpreted as plain assistant text.
internal func liteRTTextDelta(_ json: String) throws -> String {
    guard json.utf8.count <= liteRTMaximumChunkBytes,
          let data = json.data(using: .utf8),
          let object = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
        throw LiteRTRuntimeFailure(.protocolViolation)
    }
    if let role = object["role"] {
        guard let value = role as? String, value == "assistant" || value == "model" else {
            throw LiteRTRuntimeFailure(.protocolViolation)
        }
    }
    if let calls = object["tool_calls"] {
        guard let array = calls as? [Any], array.isEmpty else { throw LiteRTRuntimeFailure(.protocolViolation) }
    }
    if let channels = object["channels"] {
        guard let dictionary = channels as? [String: Any], dictionary.values.allSatisfy({ $0 is String }) else {
            throw LiteRTRuntimeFailure(.protocolViolation)
        }
    }
    guard let rawContent = object["content"] else {
        guard object["channels"] != nil else { throw LiteRTRuntimeFailure(.protocolViolation) }
        return ""
    }
    guard let content = rawContent as? [[String: Any]] else { throw LiteRTRuntimeFailure(.protocolViolation) }
    var text = ""
    for item in content {
        guard item["type"] as? String == "text", let value = item["text"] as? String else {
            throw LiteRTRuntimeFailure(.protocolViolation)
        }
        text += value
    }
    return text
}
