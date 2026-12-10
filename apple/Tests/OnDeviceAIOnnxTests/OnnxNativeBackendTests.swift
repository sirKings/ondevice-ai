import XCTest
import OnDeviceAI
import OnDeviceAILiteRT
@testable import OnDeviceAIOnnx

final class OnnxNativeBackendTests: XCTestCase {
    func testDownloadedTextAndEmbeddingLibrariesLinkAndCoexistInOneClient() {
        let text = LiteRTNativeBackend()
        let disposed = expectation(description: "text disposal")
        _ = text.unload(callback: TextCompletion { reason in
            XCTAssertNil(reason)
            disposed.fulfill()
        })
        wait(for: [disposed], timeout: 10)
        let backend = OnnxNativeBackend()
        // First native SDK initialization is a functional check, not a latency benchmark.
        XCTAssertNil(load(backend, model: model("tokens"), timeout: 30))
        XCTAssertNil(unload(backend))
    }

    func testMissingModelIsUnavailableAndCanBeRetriedWithAnInstalledArtifact() {
        let backend = OnnxNativeBackend()
        let missing = NSTemporaryDirectory() + "/missing-" + UUID().uuidString + ".onnx"
        XCTAssertEqual(load(backend, model: model("tokens", pathOverride: missing)), .unavailable)
        XCTAssertNil(unload(backend))
        XCTAssertNil(load(backend, model: model("tokens")))
        XCTAssertNil(unload(backend))
    }
    func testRealSDKTransfersIntegerInputsIntoBoundedFloatTensor() {
        let backend = OnnxNativeBackend()
        XCTAssertNil(load(backend, model: model("tokens")))
        let result = expectation(description: "native output")
        _ = backend.embed(input: input()) { values, sequence, dimensions, failure in
            XCTAssertNil(failure)
            XCTAssertEqual(sequence, 3)
            XCTAssertEqual(dimensions, 2)
            XCTAssertEqual(values, [2, 1, 4, 1, 3, 1])
            result.fulfill()
        }
        wait(for: [result], timeout: 10)
        XCTAssertNil(unload(backend))
        XCTAssertNil(unload(backend))
    }

    func testRealSDKSupportsAbsentTokenTypeInputOnlyWhenExplicitlyConfigured() {
        let backend = OnnxNativeBackend()
        XCTAssertEqual(load(backend, model: model("no-token-types")), .invalidRequest)
        XCTAssertNil(unload(backend))
        XCTAssertNil(load(backend, model: model("no-token-types", tokenTypes: false)))
        let result = expectation(description: "two-input output")
        _ = backend.embed(input: input()) { values, sequence, dimensions, failure in
            XCTAssertNil(failure)
            XCTAssertEqual(sequence, 3)
            XCTAssertEqual(dimensions, 2)
            XCTAssertEqual(values, [2, 1, 4, 1, 3, 1])
            result.fulfill()
        }
        wait(for: [result], timeout: 10)
        XCTAssertNil(unload(backend))
    }

    func testRealFixedModelRequiresExplicitPaddingAndPreservesAllRows() {
        let backend = OnnxNativeBackend()
        XCTAssertEqual(load(backend, model: model("fixed-tokens")), .invalidRequest)
        XCTAssertNil(unload(backend))
        XCTAssertNil(load(backend, model: model("fixed-tokens", padded: true)))
        let result = expectation(description: "padded output")
        _ = backend.embed(input: input(padded: true)) { values, sequence, dimensions, failure in
            XCTAssertNil(failure)
            XCTAssertEqual(sequence, 4)
            XCTAssertEqual(dimensions, 2)
            XCTAssertEqual(values, [2, 1, 4, 1, 3, 1, 0, 0])
            result.fulfill()
        }
        wait(for: [result], timeout: 10)
        XCTAssertNil(unload(backend))
    }

    func testRealSDKRejectsWrongInputOutputTypeAndDimensionsBeforeRunning() {
        let backend = OnnxNativeBackend()
        for name in ["float-input", "integer-output"] {
            XCTAssertEqual(load(backend, model: model(name)), .invalidRequest)
            XCTAssertNil(unload(backend))
        }
        XCTAssertEqual(load(backend, model: model("tokens", dimensions: 3)), .invalidRequest)
        XCTAssertNil(unload(backend))
        XCTAssertNil(load(backend, model: model("tokens")))
        XCTAssertNil(unload(backend))
    }

    func testRealSDKDoesNotHideNonfiniteOrZeroValuesFromSharedValidation() {
        let backend = OnnxNativeBackend()
        for name in ["nan", "zero"] {
            XCTAssertNil(load(backend, model: model(name)))
            let result = expectation(description: name)
            _ = backend.embed(input: input()) { values, _, _, failure in
                XCTAssertNil(failure)
                if name == "nan" { XCTAssertTrue(values.allSatisfy { $0.isNaN }) }
                else { XCTAssertEqual(values, [Float](repeating: 0, count: 6)) }
                result.fulfill()
            }
            wait(for: [result], timeout: 10)
            XCTAssertNil(unload(backend))
        }
    }

    func testCancellationDrainsBlockingRunBeforeCleanupAndAnotherOperation() {
        let runtime = FakeRuntime()
        runtime.run.blockExecute = true
        let backend = OnnxNativeBackend(runtime: runtime)
        XCTAssertNil(load(backend, model: model("tokens")))
        let done = expectation(description: "drained")
        let operation = backend.embed(input: input()) { _, _, _, failure in
            XCTAssertEqual(failure, .unavailable)
            XCTAssertTrue(runtime.run.closed)
            done.fulfill()
        }
        XCTAssertEqual(runtime.run.started.wait(timeout: .now() + 5), .success)
        operation.cancel()
        XCTAssertEqual(runtime.run.stops, 1)
        XCTAssertFalse(runtime.run.closed)
        XCTAssertEqual(unload(backend), .unavailable)
        runtime.run.release.signal()
        wait(for: [done], timeout: 10)
        operation.cancel()
        XCTAssertEqual(runtime.run.stops, 1)
        XCTAssertNil(unload(backend))
        XCTAssertTrue(runtime.closed)
    }

    func testCancellationDoesNotCallRetiredRunOptionsDuringTeardown() {
        let runtime = FakeRuntime()
        runtime.run.blockClose = true
        let backend = OnnxNativeBackend(runtime: runtime)
        XCTAssertNil(load(backend, model: model("tokens")))
        let done = expectation(description: "closed")
        let operation = backend.embed(input: input()) { _, _, _, _ in done.fulfill() }
        XCTAssertEqual(runtime.run.closing.wait(timeout: .now() + 5), .success)
        operation.cancel()
        XCTAssertEqual(runtime.run.stops, 0)
        runtime.run.release.signal()
        wait(for: [done], timeout: 10)
        XCTAssertNil(unload(backend))
    }

    func testFailedCleanupRetainsRunAndSessionUntilUnloadRetry() {
        let runtime = FakeRuntime()
        runtime.run.failClose = true
        let backend = OnnxNativeBackend(runtime: runtime)
        XCTAssertNil(load(backend, model: model("tokens")))
        let done = expectation(description: "quarantined")
        _ = backend.embed(input: input()) { _, _, _, failure in
            XCTAssertEqual(failure, .protocolViolation)
            done.fulfill()
        }
        wait(for: [done], timeout: 10)
        XCTAssertEqual(unload(backend), .unavailable)
        XCTAssertFalse(runtime.closed)
        runtime.run.failClose = false
        XCTAssertNil(unload(backend))
        XCTAssertTrue(runtime.run.closed)
        XCTAssertTrue(runtime.closed)
    }

    func testCancelledInitializationDisposesNewSessionBeforeCompletion() {
        let runtime = FakeRuntime()
        runtime.blockOpen = true
        let backend = OnnxNativeBackend(runtime: runtime)
        let done = expectation(description: "load cancelled")
        let operation = backend.load(model: model("tokens"), completion: Completion(success: {
            XCTFail("Cancelled load published ready state"); done.fulfill()
        }, failure: { reason in
            XCTAssertEqual(reason, .unavailable)
            XCTAssertTrue(runtime.closed)
            done.fulfill()
        }))
        XCTAssertEqual(runtime.opening.wait(timeout: .now() + 5), .success)
        operation.cancel()
        runtime.openRelease.signal()
        wait(for: [done], timeout: 10)
        XCTAssertNil(unload(backend))
    }

    private func load(_ backend: OnnxNativeBackend, model: OnnxEmbeddingModel, timeout: TimeInterval = 10) -> FailureReason? {
        let done = expectation(description: "load")
        var error: FailureReason?
        _ = backend.load(model: model, completion: Completion(success: { done.fulfill() }, failure: { error = $0; done.fulfill() }))
        wait(for: [done], timeout: timeout)
        return error
    }
    private func unload(_ backend: OnnxNativeBackend) -> FailureReason? {
        let done = expectation(description: "unload")
        var error: FailureReason?
        _ = backend.unload(completion: Completion(success: { done.fulfill() }, failure: { error = $0; done.fulfill() }))
        wait(for: [done], timeout: 10)
        return error
    }
}

private func model(_ name: String, padded: Bool = false, dimensions: Int32 = 2, pathOverride: String? = nil, tokenTypes: Bool = true) -> OnnxEmbeddingModel {
    let path = pathOverride ?? Bundle.module.url(forResource: name, withExtension: "onnx", subdirectory: "Fixtures")!.path
    return OnnxEmbeddingModel(path: path, id: "authored", revision: "fixture-v1", dimensions: dimensions,
        vocabularySize: 6, estimatedResidentBytes: 1_024, maxSequenceTokens: 4, padToMaximum: padded,
        maxInputCodePoints: 8_192, documentPrefix: "", queryPrefix: "", inputIdsName: "input_ids",
        attentionMaskName: "attention_mask", tokenTypeIdsName: tokenTypes ? "token_type_ids" : nil, outputName: "last_hidden_state", intraOpThreads: 1)
}
private func longs(_ values: [Int64]) -> KotlinLongArray {
    let result = KotlinLongArray(size: Int32(values.count))
    for (index, value) in values.enumerated() { result.set(index: Int32(index), value: value) }
    return result
}
private func floats(_ values: [Float]) -> KotlinFloatArray {
    let result = KotlinFloatArray(size: Int32(values.count))
    for (index, value) in values.enumerated() { result.set(index: Int32(index), value: value) }
    return result
}
private func input(padded: Bool = false) -> OnnxTokenInput {
    OnnxTokenInput(ids: longs(padded ? [2, 4, 3, 0] : [2, 4, 3]),
                   mask: longs(padded ? [1, 1, 1, 0] : [1, 1, 1]), types: longs(padded ? [0, 0, 0, 0] : [0, 0, 0]))
}
private final class Completion: NSObject, OnnxCompletionCallback {
    let success: () -> Void
    let failure: (FailureReason) -> Void
    init(success: @escaping () -> Void, failure: @escaping (FailureReason) -> Void) { self.success = success; self.failure = failure }
    func onSuccess() { success() }
    func onFailure(reason: FailureReason) { failure(reason) }
}
private final class TextCompletion: NSObject, LiteRtCompletionCallback {
    let body: (FailureReason?) -> Void
    init(_ body: @escaping (FailureReason?) -> Void) { self.body = body }
    func onSuccess() { body(nil) }
    func onFailure(reason: FailureReason) { body(reason) }
}
private final class Output: NSObject, OnnxEmbeddingCallback {
    let body: ([Float], Int32, Int32, FailureReason?) -> Void
    init(_ body: @escaping ([Float], Int32, Int32, FailureReason?) -> Void) { self.body = body }
    func onOutput(values: KotlinFloatArray, sequenceLength: Int32, dimensions: Int32) {
        body((0..<values.size).map { values.get(index: $0) }, sequenceLength, dimensions, nil)
    }
    func onFailure(reason: FailureReason) { body([], 0, 0, reason) }
}
private extension OnnxNativeBackend {
    func embed(input: OnnxTokenInput, body: @escaping ([Float], Int32, Int32, FailureReason?) -> Void) -> OnnxOperation {
        embed(input: input, callback: Output(body))
    }
}
private final class FakeRuntime: OnnxCPURuntime, OnnxCPUSession {
    let run = FakeRun()
    let opening = DispatchSemaphore(value: 0)
    let openRelease = DispatchSemaphore(value: 0)
    var blockOpen = false
    var closed = false
    func open(_ model: OnnxEmbeddingModel) throws -> OnnxCPUSession {
        opening.signal()
        if blockOpen { guard openRelease.wait(timeout: .now() + 5) == .success else { throw OnnxNativeFailure(.unavailable) } }
        return self
    }
    func prepare(_ input: OnnxTokenInput) throws -> OnnxCPURun { run }
    func close() { closed = true }
}
private final class FakeRun: OnnxCPURun {
    let started = DispatchSemaphore(value: 0)
    let closing = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    var blockExecute = false
    var blockClose = false
    var failClose = false
    var closed = false
    var stops = 0
    func execute() throws -> KotlinFloatArray {
        started.signal()
        if blockExecute { guard release.wait(timeout: .now() + 5) == .success else { throw OnnxNativeFailure(.unavailable) } }
        return floats([1, 1, 1, 1, 1, 1])
    }
    func terminate() { stops += 1 }
    func close() throws {
        closing.signal()
        if blockClose { guard release.wait(timeout: .now() + 5) == .success else { throw OnnxNativeFailure(.unavailable) } }
        if failClose { throw OnnxNativeFailure(.unavailable) }
        closed = true
    }
}
