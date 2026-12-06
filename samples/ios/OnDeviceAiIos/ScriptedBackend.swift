import Foundation
import OnDeviceAI

/// Explicit offline UI fixture, selected only by a debug launch argument. Never a fallback.
final class ScriptedBackend: NSObject, AppleBackend {
    let mode: AppleModelMode = .onDevice
    private let unavailable: Bool

    init(unavailable: Bool) { self.unavailable = unavailable; super.init() }

    func status(callback: AppleStatusCallback) -> AppleOperation {
        callback.onStatus(availability: unavailable ? .unsupportedDevice : .available, contextWindowTokens: 4_096)
        return ScriptedOperation()
    }

    func countTokens(prompt: String, callback: AppleTokenCountCallback) -> AppleOperation {
        callback.onCount(tokens: Int32(prompt.utf8.count), exact: false)
        return ScriptedOperation()
    }

    func stream(prompt: String, maxOutputTokens: Int32, callback: AppleStreamCallback) -> AppleOperation {
        let slow = ProcessInfo.processInfo.arguments.contains("--scripted-slow")
        let task = Task { @MainActor in
            let words = "This is an explicitly scripted response from the offline iOS example.".split(separator: " ")
            var text = ""
            do {
                for word in words {
                    try Task.checkCancellation()
                    try await Task.sleep(nanoseconds: slow ? 400_000_000 : 70_000_000)
                    text += text.isEmpty ? String(word) : " \(word)"
                    callback.onSnapshot(text: text)
                }
                try Task.checkCancellation()
                callback.onCompleted(inputTokens: -1, outputTokens: -1)
            } catch {
                // Cancelled operations do not emit more native callbacks.
            }
        }
        return ScriptedOperation(task: task)
    }
}

private final class ScriptedOperation: NSObject, AppleOperation {
    private let task: Task<Void, Never>?
    init(task: Task<Void, Never>? = nil) { self.task = task; super.init() }
    func cancel() { task?.cancel() }
}
