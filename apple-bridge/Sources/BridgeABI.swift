import Foundation
import COnDeviceAIAppleBridge

internal enum AppleModelMode: Int32 { case onDevice = 1, privateCloudCompute = 2 }
internal enum AppleAvailability: Int32 {
    case available = 1, unsupportedDevice = 2, notReady = 3, notEnabled = 4
    case missingEntitlement = 5, quotaExhausted = 6
}
internal enum FailureReason: Int32 {
    case unavailable = 1, network = 2, rateLimited = 3, quotaExhausted = 4
    case authenticationFailed = 5, blocked = 6, invalidOutput = 7, contextExceeded = 8
    case invalidRequest = 9, protocolViolation = 10
}
internal enum BridgeRequestKind: Int32 {
    case status = 1, count = 2, stream = 3, checkSchema = 4, countStructured = 5, streamStructured = 6
}
internal enum BridgeEventKind: Int32 {
    case status = 1, count = 2, schemaSupported = 3, schemaUnsupported = 4
    case snapshot = 5, completed = 6, failure = 7, drained = 8
}

internal struct BridgeRequest {
    let mode: AppleModelMode
    let entitlementGranted: Bool
    let kind: BridgeRequestKind
    let prompt: String
    let schema: String
    let maxOutputTokens: Int32

    static func copy(
        mode: Int32, entitlement: Int32, kind: Int32,
        prompt: UnsafePointer<UInt8>?, promptLength: UInt64,
        schema: UnsafePointer<UInt8>?, schemaLength: UInt64,
        maxOutputTokens: Int32
    ) throws -> BridgeRequest {
        guard let mode = AppleModelMode(rawValue: mode),
              let kind = BridgeRequestKind(rawValue: kind),
              entitlement == 0 || entitlement == 1 else { throw NativeFailure(reason: .invalidRequest) }
        let prompt = try copyUTF8(prompt, length: promptLength, maximum: 1_048_576)
        let schema = try copyUTF8(schema, length: schemaLength, maximum: 131_072)
        if kind == .stream || kind == .streamStructured {
            guard maxOutputTokens > 0 else { throw NativeFailure(reason: .invalidRequest) }
        }
        return BridgeRequest(mode: mode, entitlementGranted: entitlement == 1, kind: kind,
                             prompt: prompt, schema: schema, maxOutputTokens: maxOutputTokens)
    }
}

private func copyUTF8(_ pointer: UnsafePointer<UInt8>?, length: UInt64, maximum: UInt64) throws -> String {
    // Bound length before dereferencing or allocating. The caller still owns the
    // ordinary C obligation to supply readable storage for a nonzero length.
    guard length <= maximum, length == 0 || pointer != nil else { throw NativeFailure(reason: .invalidRequest) }
    if length == 0 { return "" }
    guard let result = String(bytes: UnsafeBufferPointer(start: pointer!, count: Int(length)), encoding: .utf8) else {
        throw NativeFailure(reason: .invalidRequest)
    }
    return result
}

/// One ordered callback lane. Callback serialization is separate from state so
/// cancellation never waits for a callback to return. Recursive serialization
/// also permits synthetic reentry without locking the operation's state.
internal final class BridgeOperation: @unchecked Sendable {
    let id: UInt64
    private let callback: oda_apple_callback_t
    private let context: UnsafeMutableRawPointer?
    private let lock = NSLock()
    private let callbackLock = NSRecursiveLock()
    private var task: Task<Void, Never>?
    private var cancelled = false
    private var terminal = false
    private var drained = false

    init(id: UInt64, context: UnsafeMutableRawPointer?, callback: @escaping oda_apple_callback_t) {
        self.id = id
        self.context = context
        self.callback = callback
    }

    func install(_ task: Task<Void, Never>) {
        lock.lock()
        let shouldCancel = cancelled || drained
        if !drained { self.task = task }
        lock.unlock()
        if shouldCancel { task.cancel() }
    }

    func cancel() {
        lock.lock()
        if drained { lock.unlock(); return }
        cancelled = true
        let currentTask = task
        lock.unlock()
        currentTask?.cancel()
    }

    @discardableResult
    func emit(_ kind: BridgeEventKind, code: Int32 = 0, value1: Int64 = 0, value2: Int64 = 0, text: String? = nil) -> Bool {
        callbackLock.lock()
        defer { callbackLock.unlock() }
        lock.lock()
        guard !cancelled, !drained, !terminal, kind != .drained else { lock.unlock(); return false }
        if kind == .snapshot, let text, text.utf16.count > 262_144 {
            terminal = true
            lock.unlock()
            callback(context, id, BridgeEventKind.failure.rawValue, FailureReason.invalidOutput.rawValue, 0, 0, nil, 0)
            return false
        }
        if kind != .snapshot { terminal = true }
        lock.unlock()
        if let text {
            // Preserve embedded NUL and exact UTF-8 identity. Storage is borrowed
            // for precisely this synchronous callback invocation.
            let bytes = Array(text.utf8)
            bytes.withUnsafeBufferPointer {
                callback(context, id, kind.rawValue, code, value1, value2, $0.baseAddress, UInt64($0.count))
            }
        } else {
            callback(context, id, kind.rawValue, code, value1, value2, nil, 0)
        }
        return true
    }

    /// Called only after the awaited native operation body has returned. By this
    /// point its session/stream scope has exited; cancel itself never drains.
    func finish() {
        callbackLock.lock()
        defer { callbackLock.unlock() }
        lock.lock()
        guard !drained else { lock.unlock(); return }
        drained = true
        task = nil
        let code: Int32 = cancelled ? 2 : 1
        lock.unlock()
        callback(context, id, BridgeEventKind.drained.rawValue, code, 0, 0, nil, 0)
    }
}

internal final class BridgeRegistry: @unchecked Sendable {
    static let shared = BridgeRegistry()
    private let lock = NSLock()
    private var nextID: UInt64 = 1
    private var operations: [UInt64: BridgeOperation] = [:]

    func start(context: UnsafeMutableRawPointer?, callback: @escaping oda_apple_callback_t,
               body: @escaping @Sendable (BridgeOperation) async -> Void) -> UInt64 {
        lock.lock()
        guard nextID != 0 else { lock.unlock(); return 0 }
        let operation = BridgeOperation(id: nextID, context: context, callback: callback)
        nextID = nextID == UInt64.max ? 0 : nextID + 1
        operations[operation.id] = operation
        lock.unlock()
        let task = Task {
            await body(operation)
            // Remove first, so reentrant cancellation during DRAINED is a no-op.
            self.remove(operation.id)
            operation.finish()
        }
        operation.install(task)
        return operation.id
    }

    func cancel(_ id: UInt64) {
        guard id != 0 else { return }
        lock.lock()
        let operation = operations[id]
        lock.unlock()
        operation?.cancel()
    }

    private func remove(_ id: UInt64) {
        lock.lock()
        operations.removeValue(forKey: id)
        lock.unlock()
    }
}

@c @implementation
public func oda_apple_abi_version() -> UInt32 { 1 }

@c @implementation
public func oda_apple_cancel(_ operation_id: UInt64) { BridgeRegistry.shared.cancel(operation_id) }

@c @implementation
public func oda_apple_start(
    _ mode: Int32, _ entitlement_configured: Int32, _ request_kind: Int32,
    _ prompt: UnsafePointer<UInt8>?, _ prompt_length: UInt64,
    _ schema: UnsafePointer<UInt8>?, _ schema_length: UInt64,
    _ maximum_output_tokens: Int32, _ context: UnsafeMutableRawPointer?,
    _ callback: oda_apple_callback_t?
) -> UInt64 {
    guard let callback else { return 0 }
    // All C memory is consumed synchronously, including error-path validation.
    // The asynchronous task receives owned Swift strings or a content-free error.
    let copied: Result<BridgeRequest, Error> = Result {
        try BridgeRequest.copy(mode: mode, entitlement: entitlement_configured, kind: request_kind,
                               prompt: prompt, promptLength: prompt_length, schema: schema,
                               schemaLength: schema_length, maxOutputTokens: maximum_output_tokens)
    }
    return BridgeRegistry.shared.start(context: context, callback: callback) { operation in
        do {
            try Task.checkCancellation()
            let request = try copied.get()
            try await FoundationModelsEngine(request: request).run(operation)
        } catch let failure as NativeConstraintFailure {
            if case .success(let request) = copied, request.kind == .checkSchema {
                operation.emit(.schemaUnsupported, code: failure.reason.rawValue)
            } else {
                operation.emit(.failure, code: FailureReason.invalidRequest.rawValue)
            }
        } catch {
            if !Task.isCancelled { operation.emit(.failure, code: safeFailureReason(error).rawValue) }
        }
    }
}
