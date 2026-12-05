import Foundation
import OnDeviceAI
import OnDeviceAIConstraints

/// CPU inference for an app-installed `.litertlm` model using LiteRT-LM 0.20.0.
///
/// Give each provider its own backend. Operations run on a serial worker, and
/// cancellation drains native work before the shared provider can release memory.
/// This backend performs no model downloads and makes no network requests.
public final class LiteRTNativeBackend: NSObject, LiteRtStructuredBackend {
    private let runtime: LiteRTNativeAPI
    private let worker: DispatchQueue
    private var engine: LiteRTEngineHandle?
    private var loadedModel: LiteRtModel?
    private var quarantined: [LiteRTConversationHandle] = []

    public convenience override init() {
        self.init(runtime: LiteRTCAPIRuntime())
    }

    internal init(runtime: LiteRTNativeAPI) {
        self.runtime = runtime
        self.worker = DispatchQueue(label: "dev.ondevice.ai.litert.cpu", qos: .userInitiated)
        super.init()
    }

    deinit {
        // Queued operations retain the backend. No regular operation can still
        // be running here. A failed native drain must never lead to use-after-free.
        if let engine {
            if quarantined.isEmpty {
                runtime.deleteEngine(engine)
            } else {
                LiteRTQuarantine.retain(engine: engine, conversations: quarantined, runtime: runtime)
            }
        }
    }

    public func load(model: LiteRtModel, callback: LiteRtCompletionCallback) -> LiteRtOperation {
        let operation = LiteRTNativeOperation()
        worker.async {
            var candidate: LiteRTEngineHandle?
            var failure: FailureReason?
            do {
                guard !operation.isCancelled else { throw LiteRTRuntimeFailure(.unavailable) }
                guard self.engine == nil else { throw LiteRTRuntimeFailure(.invalidRequest) }
                candidate = try self.runtime.createEngine(model: model)
            } catch {
                failure = liteRTFailureReason(error)
            }
            let cancelled = operation.retireCancellation()
            if let candidate {
                if cancelled || failure != nil {
                    self.runtime.deleteEngine(candidate)
                } else {
                    self.engine = candidate
                    self.loadedModel = model
                }
            }
            if let failure { callback.onFailure(reason: failure) }
            else if cancelled { callback.onFailure(reason: .unavailable) }
            else { callback.onSuccess() }
        }
        return operation
    }

    public func unload(callback: LiteRtCompletionCallback) -> LiteRtOperation {
        let operation = LiteRTNativeOperation()
        worker.async {
            var failure: FailureReason?
            // A previous unexpected drain failure transfers ownership to this
            // backend. Retry the drain before touching its parent engine.
            while let conversation = self.quarantined.first {
                do {
                    try self.runtime.waitUntilDone(conversation)
                    self.runtime.deleteConversation(conversation)
                    self.quarantined.removeFirst()
                } catch {
                    failure = liteRTFailureReason(error)
                    break
                }
            }
            if failure == nil {
                if let engine = self.engine { self.runtime.deleteEngine(engine) }
                self.engine = nil
                self.loadedModel = nil
            }
            _ = operation.retireCancellation()
            // Unload remains a cleanup operation even when its caller cancels.
            if let failure { callback.onFailure(reason: failure) }
            else { callback.onSuccess() }
        }
        return operation
    }

    public func countTokens(prompt: String, callback: LiteRtTokenCountCallback) -> LiteRtOperation {
        countTokens(prompt: prompt, callback_: callback)
    }

    // Kotlin's aggregate Objective-C export disambiguates this parameter from
    // AppleBackend's callback selector. Keep that spelling at the SPI boundary.
    public func countTokens(prompt: String, callback_ callback: LiteRtTokenCountCallback) -> LiteRtOperation {
        count(prompt: prompt, schemaJson: nil, callback: callback)
    }

    public func countStructuredTokens(prompt: String, schemaJson: String, callback: LiteRtTokenCountCallback) -> LiteRtOperation {
        countStructuredTokens(prompt: prompt, schemaJson: schemaJson, callback_: callback)
    }

    public func countStructuredTokens(prompt: String, schemaJson: String, callback_ callback: LiteRtTokenCountCallback) -> LiteRtOperation {
        count(prompt: prompt, schemaJson: schemaJson, callback: callback)
    }

    private func count(prompt: String, schemaJson: String?, callback: LiteRtTokenCountCallback) -> LiteRtOperation {
        let operation = LiteRTNativeOperation()
        worker.async {
            var tokens: Int32 = 0
            var failure: FailureReason?
            do {
                if let schemaJson { _ = try NativeConstraintSchema(json: schemaJson) }
                guard !operation.isCancelled else { throw LiteRTRuntimeFailure(.unavailable) }
                guard let engine = self.engine, self.quarantined.isEmpty else {
                    throw LiteRTRuntimeFailure(.unavailable)
                }
                let message = try liteRTUserMessage(prompt)
                let conversation = try self.runtime.createConversation(engine: engine, schemaJson: schemaJson)
                defer { self.runtime.deleteConversation(conversation) }
                let rendered = try self.runtime.renderInput(conversation: conversation, message: message)
                tokens = try self.runtime.tokenize(engine: engine, text: rendered)
                if let schemaJson {
                    let estimated = Int64(tokens) + Int64(schemaJson.utf8.count) + 64
                    guard let bounded = Int32(exactly: estimated) else { throw LiteRTRuntimeFailure(.invalidRequest) }
                    tokens = bounded
                }
            } catch {
                failure = liteRTFailureReason(error)
            }
            let cancelled = operation.retireCancellation()
            if let failure { callback.onFailure(reason: failure) }
            else if cancelled { callback.onFailure(reason: .unavailable) }
            else {
                // The C API exposes rendering and tokenization separately. It
                // does not expose Conversation::CountTokens' full preprocessing.
                callback.onCount(tokens: tokens, exact: false)
            }
        }
        return operation
    }

    public func stream(prompt: String, maxOutputTokens: Int32, callback: LiteRtStreamCallback) -> LiteRtOperation {
        stream(prompt: prompt, maxOutputTokens: maxOutputTokens, callback_: callback)
    }

    public func stream(prompt: String, maxOutputTokens: Int32, callback_ callback: LiteRtStreamCallback) -> LiteRtOperation {
        generate(prompt: prompt, schemaJson: nil, maxOutputTokens: maxOutputTokens, callback: callback)
    }

    public func streamStructured(prompt: String, schemaJson: String, maxOutputTokens: Int32, callback: LiteRtStreamCallback) -> LiteRtOperation {
        streamStructured(prompt: prompt, schemaJson: schemaJson, maxOutputTokens: maxOutputTokens, callback_: callback)
    }

    public func streamStructured(prompt: String, schemaJson: String, maxOutputTokens: Int32, callback_ callback: LiteRtStreamCallback) -> LiteRtOperation {
        generate(prompt: prompt, schemaJson: schemaJson, maxOutputTokens: maxOutputTokens, callback: callback)
    }

    private func generate(prompt: String, schemaJson: String?, maxOutputTokens: Int32, callback: LiteRtStreamCallback) -> LiteRtOperation {
        let operation = LiteRTNativeOperation()
        worker.async {
            var conversation: LiteRTConversationHandle?
            var state: LiteRTStreamState?
            var failure: FailureReason?
            var startAttempted = false
            do {
                if let schemaJson { _ = try NativeConstraintSchema(json: schemaJson) }
                guard !operation.isCancelled else { throw LiteRTRuntimeFailure(.unavailable) }
                guard let engine = self.engine, let model = self.loadedModel, self.quarantined.isEmpty else {
                    throw LiteRTRuntimeFailure(.unavailable)
                }
                guard maxOutputTokens > 0, maxOutputTokens <= model.maxOutputTokens else {
                    throw LiteRTRuntimeFailure(.invalidRequest)
                }
                let message = try liteRTUserMessage(prompt)
                let created = try self.runtime.createConversation(engine: engine, schemaJson: schemaJson)
                conversation = created
                let streamState = LiteRTStreamState(operation: operation, callback: callback)
                state = streamState
                operation.setWakeUp { [weak streamState] in streamState?.wakeForCancellation() }
                guard !operation.isCancelled else { throw LiteRTRuntimeFailure(.unavailable) }
                startAttempted = true
                try self.runtime.startStream(
                    conversation: created,
                    message: message,
                    maxOutputTokens: maxOutputTokens,
                    schemaJson: schemaJson,
                    receive: { streamState.receive($0) }
                )
                // Never overlap cancel with send_message_stream. Cancellation
                // requested during startup is dispatched as soon as it returns.
                operation.installNativeCancellation { self.runtime.cancel(created) }
                streamState.wait()
                failure = streamState.failure
            } catch {
                failure = liteRTFailureReason(error)
            }

            let cancelled = operation.retireCancellation()
            state?.close()
            if let conversation {
                do {
                    if startAttempted { try self.runtime.waitUntilDone(conversation) }
                    self.runtime.deleteConversation(conversation)
                } catch {
                    // Keep the callback context and engine alive if a native
                    // drain cannot certify safety. Unload will retry it and the
                    // common provider keeps its memory lease on unload failure.
                    self.quarantined.append(conversation)
                    failure = liteRTFailureReason(error)
                }
            }
            if let failure { callback.onFailure(reason: failure) }
            else if cancelled { callback.onFailure(reason: .unavailable) }
            else { callback.onCompleted(inputTokens: -1, outputTokens: -1) }
        }
        return operation
    }
}

/// Cancellation returns promptly; its native action runs independently of the
/// worker that is waiting for the stream. Retirement drains that action before
/// the worker waits on, or deletes, its native conversation.
internal final class LiteRTNativeOperation: NSObject, LiteRtOperation {
    private static let cancellationQueue = DispatchQueue(
        label: "dev.ondevice.ai.litert.cancel", qos: .userInitiated, attributes: .concurrent
    )
    private let condition = NSCondition()
    private var cancelled = false
    private var stopRequested = false
    private var finished = false
    private var action: (() -> Void)?
    private var wakeUp: (() -> Void)?
    private var dispatched = false
    private var pendingActions = 0

    var isCancelled: Bool {
        condition.lock()
        defer { condition.unlock() }
        return cancelled
    }

    func cancel() {
        condition.lock()
        if !finished { cancelled = true }
        condition.unlock()
        requestNativeStop()
    }

    func requestNativeStop() {
        condition.lock()
        guard !finished else { condition.unlock(); return }
        stopRequested = true
        let wake = wakeUp
        scheduleLocked()
        condition.unlock()
        wake?()
    }

    func setWakeUp(_ wake: @escaping () -> Void) {
        condition.lock()
        wakeUp = wake
        let shouldWake = stopRequested
        condition.unlock()
        if shouldWake { wake() }
    }

    func installNativeCancellation(_ action: @escaping () -> Void) {
        condition.lock()
        self.action = action
        scheduleLocked()
        condition.unlock()
    }

    // Must be called with condition locked. Never call the native API under it.
    private func scheduleLocked() {
        guard stopRequested, !finished, !dispatched, let action else { return }
        dispatched = true
        pendingActions += 1
        Self.cancellationQueue.async {
            action()
            self.condition.lock()
            self.pendingActions -= 1
            self.condition.broadcast()
            self.condition.unlock()
        }
    }

    @discardableResult
    func retireCancellation() -> Bool {
        condition.lock()
        finished = true
        action = nil
        wakeUp = nil
        while pendingActions > 0 { condition.wait() }
        let result = cancelled
        condition.unlock()
        return result
    }
}

internal final class LiteRTStreamState {
    private let lock = NSRecursiveLock()
    private let done = DispatchSemaphore(value: 0)
    private let operation: LiteRTNativeOperation
    private let callback: LiteRtStreamCallback
    private var ended = false
    private var storedFailure: FailureReason?

    init(operation: LiteRTNativeOperation, callback: LiteRtStreamCallback) {
        self.operation = operation
        self.callback = callback
    }

    var failure: FailureReason? {
        lock.lock()
        defer { lock.unlock() }
        return storedFailure
    }

    func receive(_ chunk: LiteRTNativeChunk) {
        lock.lock()
        defer { lock.unlock() }
        guard !ended else { return }
        if let failure = chunk.failure {
            storedFailure = failure
            operation.requestNativeStop()
            finishLocked()
            return
        }
        do {
            if let json = chunk.json, !operation.isCancelled {
                let delta = try liteRTTextDelta(json)
                if !delta.isEmpty { callback.onDelta(text: delta) }
            }
        } catch {
            storedFailure = liteRTFailureReason(error)
            operation.requestNativeStop()
            finishLocked()
            return
        }
        if chunk.isFinal { finishLocked() }
    }

    func wakeForCancellation() {
        lock.lock()
        finishLocked()
        lock.unlock()
    }

    func wait() { done.wait() }

    func close() {
        lock.lock()
        finishLocked()
        lock.unlock()
    }

    private func finishLocked() {
        if !ended { ended = true; done.signal() }
    }
}

private enum LiteRTQuarantine {
    private static let lock = NSLock()
    private static var retained: [(LiteRTEngineHandle, [LiteRTConversationHandle], LiteRTNativeAPI)] = []

    static func retain(engine: LiteRTEngineHandle, conversations: [LiteRTConversationHandle], runtime: LiteRTNativeAPI) {
        lock.lock()
        retained.append((engine, conversations, runtime))
        lock.unlock()
    }
}
