import Foundation
import OnDeviceAI
import COnnxBridge

/// Serial CPU owner. Cancellation requests native termination, then waits for the worker to drain.
public final class OnnxNativeBackend: NSObject, OnnxEmbeddingBackend {
    private let runtime: OnnxCPURuntime
    private let worker: DispatchQueue
    private let lock = NSLock()
    private var busy = false
    private var session: OnnxCPUSession?
    private var model: OnnxEmbeddingModel?
    private var retiredRuns: [OnnxCPURun] = []

    public override convenience init() {
        self.init(runtime: OrtCPURuntime(), worker: DispatchQueue(label: "dev.ondevice.ai.onnx.cpu", qos: .utility))
    }

    init(runtime: OnnxCPURuntime, worker: DispatchQueue = DispatchQueue(label: "dev.ondevice.ai.onnx.test")) {
        self.runtime = runtime
        self.worker = worker
        super.init()
    }

    public func load(model: OnnxEmbeddingModel, completion callback: OnnxCompletionCallback) -> OnnxOperation {
        let operation = OnnxNativeOperation()
        guard claim() else { callback.onFailure(reason: .unavailable); return operation }
        worker.async {
            var failure: FailureReason?
            do {
                guard self.session == nil, self.retiredRuns.isEmpty, !operation.cancelled else { throw OnnxNativeFailure(.unavailable) }
                self.session = try self.runtime.open(model)
                self.model = model
                if operation.cancelled {
                    try self.cleanup()
                    throw OnnxNativeFailure(.unavailable)
                }
            } catch { failure = safeReason(error) }
            self.finish(operation)
            if let failure { callback.onFailure(reason: failure) } else { callback.onSuccess() }
        }
        return operation
    }

    public func unload(completion callback: OnnxCompletionCallback) -> OnnxOperation {
        let operation = OnnxNativeOperation()
        guard claim() else { callback.onFailure(reason: .unavailable); return operation }
        worker.async {
            var failure: FailureReason?
            do { try self.cleanup() } catch { failure = safeReason(error) }
            self.finish(operation)
            if let failure { callback.onFailure(reason: failure) } else { callback.onSuccess() }
        }
        return operation
    }

    public func embed(input: OnnxTokenInput, callback: OnnxEmbeddingCallback) -> OnnxOperation {
        let operation = OnnxNativeOperation()
        guard claim() else { callback.onFailure(reason: .unavailable); return operation }
        worker.async {
            var run: OnnxCPURun?
            var output: KotlinFloatArray?
            var failure: FailureReason?
            let configuration = self.model
            do {
                guard let session = self.session, let model = configuration,
                      self.retiredRuns.isEmpty, !operation.cancelled else { throw OnnxNativeFailure(.unavailable) }
                let ids = input.ids()
                guard input.sequenceLength <= model.maxSequenceTokens,
                      !model.padToMaximum || input.sequenceLength == model.maxSequenceTokens,
                      (0..<input.sequenceLength).allSatisfy({ ids.get(index: $0) < Int64(model.vocabularySize) })
                else { throw OnnxNativeFailure(.invalidRequest) }
                let active = try session.prepare(input)
                run = active
                operation.attach(active)
                output = try active.execute()
                if operation.cancelled { failure = .unavailable }
            } catch { failure = safeReason(error) }
            operation.retire()
            if let run {
                do { try run.close() }
                catch { self.retiredRuns.append(run); failure = .protocolViolation }
            }
            self.finish(operation)
            if let failure { callback.onFailure(reason: failure) }
            else if let output, let configuration {
                callback.onOutput(values: output, sequenceLength: input.sequenceLength, dimensions: configuration.dimensions)
            } else { callback.onFailure(reason: .protocolViolation) }
        }
        return operation
    }

    private func cleanup() throws {
        var pending: [OnnxCPURun] = []
        for run in retiredRuns {
            do { try run.close() } catch { pending.append(run) }
        }
        retiredRuns = pending
        guard retiredRuns.isEmpty else { throw OnnxNativeFailure(.unavailable) }
        try session?.close()
        session = nil
        model = nil
    }

    private func claim() -> Bool {
        lock.lock(); defer { lock.unlock() }
        if busy { return false }
        busy = true
        return true
    }
    private func finish(_ operation: OnnxNativeOperation) {
        operation.finish()
        lock.lock(); busy = false; lock.unlock()
    }
}

protocol OnnxCPURuntime { func open(_ model: OnnxEmbeddingModel) throws -> OnnxCPUSession }
protocol OnnxCPUSession: AnyObject {
    func prepare(_ input: OnnxTokenInput) throws -> OnnxCPURun
    func close() throws
}
protocol OnnxCPURun: AnyObject {
    func execute() throws -> KotlinFloatArray
    func terminate() throws
    func close() throws
}

private final class OnnxNativeOperation: NSObject, OnnxOperation {
    private let lock = NSLock()
    private var stopped = false
    private var finished = false
    private var run: OnnxCPURun?
    var cancelled: Bool { lock.lock(); defer { lock.unlock() }; return stopped }
    func cancel() {
        lock.lock(); defer { lock.unlock() }
        if !finished { stopped = true; try? run?.terminate() }
    }
    func attach(_ value: OnnxCPURun) {
        lock.lock(); defer { lock.unlock() }
        run = value
        if stopped { try? value.terminate() }
    }
    func retire() { lock.lock(); run = nil; lock.unlock() }
    func finish() { lock.lock(); finished = true; run = nil; lock.unlock() }
}

struct OnnxNativeFailure: Error {
    let reason: FailureReason
    init(_ reason: FailureReason) { self.reason = reason }
}
private func safeReason(_ error: Error) -> FailureReason { (error as? OnnxNativeFailure)?.reason ?? .protocolViolation }

private func check(_ status: Int32) throws {
    if status == 0 { return }
    if status == 1 { throw OnnxNativeFailure(.invalidRequest) }
    if status == 3 { throw OnnxNativeFailure(.protocolViolation) }
    throw OnnxNativeFailure(.unavailable)
}

private struct OrtCPURuntime: OnnxCPURuntime {
    func open(_ model: OnnxEmbeddingModel) throws -> OnnxCPUSession {
        let strings = [model.path, model.runtimeVersion, model.inputIdsName, model.attentionMaskName, model.outputName]
        let names = strings.map { strdup($0) }
        let typeName = model.tokenTypeIdsName.flatMap { strdup($0) }
        defer { names.forEach { free($0) }; free(typeName) }
        guard names.allSatisfy({ $0 != nil }), model.tokenTypeIdsName == nil || typeName != nil else { throw OnnxNativeFailure(.unavailable) }
        var handle: OpaquePointer?
        try check(OAIOnnxLoad(names[0], names[1], model.dimensions, model.vocabularySize, model.maxSequenceTokens,
                              model.padToMaximum ? 1 : 0, model.intraOpThreads, names[2], names[3], typeName, names[4], &handle))
        guard let handle else { throw OnnxNativeFailure(.protocolViolation) }
        return OrtCPUSession(handle: handle, dimensions: model.dimensions)
    }
}

private final class OrtCPUSession: OnnxCPUSession {
    private var handle: OpaquePointer?
    private let dimensions: Int32
    init(handle: OpaquePointer, dimensions: Int32) { self.handle = handle; self.dimensions = dimensions }
    func prepare(_ input: OnnxTokenInput) throws -> OnnxCPURun {
        guard let handle else { throw OnnxNativeFailure(.unavailable) }
        let ids = input.ids(), mask = input.mask(), types = input.types()
        let a = (0..<input.sequenceLength).map { ids.get(index: $0) }
        let b = (0..<input.sequenceLength).map { mask.get(index: $0) }
        let c = (0..<input.sequenceLength).map { types.get(index: $0) }
        var run: OpaquePointer?
        let status = a.withUnsafeBufferPointer { ap in b.withUnsafeBufferPointer { bp in c.withUnsafeBufferPointer { cp in
            OAIOnnxPrepare(handle, ap.baseAddress, bp.baseAddress, cp.baseAddress, input.sequenceLength, &run)
        } } }
        try check(status)
        guard let run else { throw OnnxNativeFailure(.protocolViolation) }
        return OrtCPURun(owner: self, handle: run, count: input.sequenceLength * dimensions)
    }
    func close() { if let handle { OAIOnnxDeleteSession(handle); self.handle = nil } }
    deinit { close() }
}

private final class OrtCPURun: OnnxCPURun {
    private let owner: OrtCPUSession
    private var handle: OpaquePointer?
    private let count: Int32
    init(owner: OrtCPUSession, handle: OpaquePointer, count: Int32) { self.owner = owner; self.handle = handle; self.count = count }
    func execute() throws -> KotlinFloatArray {
        guard let handle else { throw OnnxNativeFailure(.unavailable) }
        try check(OAIOnnxExecute(handle))
        guard let pointer = OAIOnnxOutput(handle) else { throw OnnxNativeFailure(.protocolViolation) }
        let result = KotlinFloatArray(size: count)
        for index in 0..<count { result.set(index: index, value: pointer[Int(index)]) }
        return result
    }
    func terminate() throws { if let handle { try check(OAIOnnxCancel(handle)) } }
    func close() { if let handle { OAIOnnxDeleteRun(handle); self.handle = nil }; _ = owner }
    deinit { close() }
}
