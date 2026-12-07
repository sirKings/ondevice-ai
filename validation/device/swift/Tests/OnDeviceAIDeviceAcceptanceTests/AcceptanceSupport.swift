import Foundation
import OnDeviceAI
import XCTest

enum AcceptanceIssue: String, Error {
    case callbackTimeout
    case modelUnavailable
    case statusFailure
    case invalidCapacity
    case tokenCountingFailure
    case invalidTokenCount
    case generationFailure
    case missingCompletion
    case missingVisibleOutput
    case duplicateOrLateCallback
    case outputBoundExceeded
    case schemaUnsupported
    case invalidStructuredOutput
    case contextOverflowNotRejected
    case cancellationNotObserved
    case unsupportedDeviceNotReported
    case missingEntitlementNotRejected
    case assetMissingOrInvalid
    case loadFailure
    case unloadFailure
    case unexpectedHarnessFailure
}

/// Only this allowlisted error name and scalar metrics enter the public receipt.
func acceptanceCase(
    _ identifier: String,
    body: () async throws -> [String: Any]
) async throws {
    let start = Date()
    do {
        var metrics = try await body()
        metrics["durationMillis"] = Int(Date().timeIntervalSince(start) * 1_000)
        emitAcceptance(identifier, status: "passed", metrics: metrics)
    } catch {
        let issue = error as? AcceptanceIssue ?? .unexpectedHarnessFailure
        emitAcceptance(identifier, status: "failed", metrics: [
            "durationMillis": Int(Date().timeIntervalSince(start) * 1_000),
        ], reason: issue.rawValue)
        // Never propagate an NSError description, model path, prompt or generated text.
        throw issue
    }
}

private func emitAcceptance(_ identifier: String, status: String, metrics: [String: Any], reason: String? = nil) {
    var report: [String: Any] = ["schemaVersion": 1, "caseId": identifier, "status": status, "metrics": metrics]
    if let reason { report["reason"] = reason }
    guard let data = try? JSONSerialization.data(withJSONObject: report, options: [.sortedKeys]),
          let text = String(data: data, encoding: .utf8) else { return }
    print("ONDEVICE_AI_ACCEPTANCE " + text)
}

func requireAcceptance(_ condition: Bool, _ issue: AcceptanceIssue) throws {
    if !condition { throw issue }
}

final class LockedValue<Value> {
    private let lock = NSLock()
    private var value: Value

    init(_ value: Value) { self.value = value }

    func read() -> Value {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    @discardableResult
    func update<Result>(_ operation: (inout Value) -> Result) -> Result {
        lock.lock()
        defer { lock.unlock() }
        return operation(&value)
    }
}

/// Cancellation can be requested by a callback before the API returns its operation handle.
final class CancellationSlot {
    private struct State {
        var cancel: (() -> Void)?
        var requested = false
    }
    private let state = LockedValue(State())

    func install(_ cancel: @escaping () -> Void) {
        let requested = state.update { state in state.cancel = cancel; return state.requested }
        if requested { cancel() }
    }

    func cancel() {
        let action = state.update { state in state.requested = true; return state.cancel }
        action?()
    }

    func clear() { state.update { $0.cancel = nil } }
}

struct StreamObservation {
    var text = ""
    var updates = 0
    var terminalCallbacks = 0
    var lateCallbacks = 0
    var completed = false
    var failure: FailureReason?
    var inputTokens: Int32 = -1
    var outputTokens: Int32 = -1
    var oversized = false
}

final class StreamProbe: NSObject, AppleStreamCallback, LiteRtStreamCallback {
    let state = LockedValue(StreamObservation())
    let terminal: XCTestExpectation
    private let firstVisible: (() -> Void)?

    init(terminal: XCTestExpectation, firstVisible: (() -> Void)? = nil) {
        self.terminal = terminal
        self.firstVisible = firstVisible
    }

    func onSnapshot(text: String) { accept(text, cumulative: true) }
    func onDelta(text: String) { accept(text, cumulative: false) }

    private func accept(_ text: String, cumulative: Bool) {
        let first = state.update { state -> Bool in
            if state.terminalCallbacks > 0 { state.lateCallbacks += 1; return false }
            let wasEmpty = state.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            let candidate = cumulative ? text : state.text + text
            if candidate.utf8.count > 65_536 { state.oversized = true; return false }
            state.text = candidate
            state.updates += 1
            return wasEmpty && !candidate.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }
        if first { firstVisible?() }
    }

    func onCompleted(inputTokens: Int32, outputTokens: Int32) {
        let first = state.update { state -> Bool in
            state.terminalCallbacks += 1
            state.completed = true
            state.inputTokens = inputTokens
            state.outputTokens = outputTokens
            return state.terminalCallbacks == 1
        }
        if first { terminal.fulfill() }
    }

    func onFailure(reason: FailureReason) {
        let first = state.update { state -> Bool in
            state.terminalCallbacks += 1
            state.failure = reason
            return state.terminalCallbacks == 1
        }
        if first { terminal.fulfill() }
    }
}

struct StatusObservation {
    var received = false
    var availability: AppleAvailability?
    var capacity: Int32 = 0
    var failure: FailureReason?
}

final class StatusProbe: NSObject, AppleStatusCallback {
    let state = LockedValue(StatusObservation())
    let done: XCTestExpectation
    init(_ done: XCTestExpectation) { self.done = done }
    func onStatus(availability: AppleAvailability, contextWindowTokens: Int32) {
        state.update { $0.received = true; $0.availability = availability; $0.capacity = contextWindowTokens }
        done.fulfill()
    }
    func onFailure(reason: FailureReason) {
        state.update { $0.received = true; $0.failure = reason }
        done.fulfill()
    }
}

struct CountObservation {
    var received = false
    var tokens: Int32 = -1
    var exact = false
    var failure: FailureReason?
}

final class TokenProbe: NSObject, AppleTokenCountCallback, LiteRtTokenCountCallback {
    let state = LockedValue(CountObservation())
    let done: XCTestExpectation
    init(_ done: XCTestExpectation) { self.done = done }
    func onCount(tokens: Int32, exact: Bool) {
        state.update { $0.received = true; $0.tokens = tokens; $0.exact = exact }
        done.fulfill()
    }
    func onFailure(reason: FailureReason) {
        state.update { $0.received = true; $0.failure = reason }
        done.fulfill()
    }
}

struct SchemaObservation {
    var received = false
    var supported = false
}

final class SchemaProbe: NSObject, AppleSchemaCallback {
    let state = LockedValue(SchemaObservation())
    let done: XCTestExpectation
    init(_ done: XCTestExpectation) { self.done = done }
    func onSupported() { state.update { $0.received = true; $0.supported = true }; done.fulfill() }
    func onUnsupported(reason: ConstraintUnsupportedReason) { state.update { $0.received = true }; done.fulfill() }
    func onFailure(reason: FailureReason) { state.update { $0.received = true }; done.fulfill() }
}

struct CompletionObservation {
    var received = false
    var succeeded = false
}

final class CompletionProbe: NSObject, LiteRtCompletionCallback {
    let state = LockedValue(CompletionObservation())
    let done: XCTestExpectation
    init(_ done: XCTestExpectation) { self.done = done }
    func onSuccess() { state.update { $0.received = true; $0.succeeded = true }; done.fulfill() }
    func onFailure(reason: FailureReason) { state.update { $0.received = true }; done.fulfill() }
}

let acceptancePrompt = "Explain why leaves look green in one short sentence."
let acceptanceSchema = #"{"type":"object","properties":{"ready":{"type":"boolean"}},"required":["ready"],"additionalProperties":false}"#
let acceptanceStructuredPrompt = "Return an object with a boolean field named ready."

func validateCompletedStream(_ result: StreamObservation) throws {
    try requireAcceptance(result.terminalCallbacks == 1 && result.lateCallbacks == 0, .duplicateOrLateCallback)
    try requireAcceptance(result.failure == nil, .generationFailure)
    try requireAcceptance(result.completed, .missingCompletion)
    try requireAcceptance(!result.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, .missingVisibleOutput)
    try requireAcceptance(!result.oversized, .outputBoundExceeded)
    if result.outputTokens >= 0 { try requireAcceptance(result.outputTokens <= 64, .outputBoundExceeded) }
}

func validateBooleanObject(_ text: String) throws {
    // This closed lexical check rejects extra/duplicate fields, markdown and incomplete JSON.
    let expression = try NSRegularExpression(pattern: #"^\s*\{\s*"ready"\s*:\s*(?:true|false)\s*\}\s*$"#)
    let range = NSRange(text.startIndex..<text.endIndex, in: text)
    try requireAcceptance(expression.firstMatch(in: text, range: range)?.range == range, .invalidStructuredOutput)
}
