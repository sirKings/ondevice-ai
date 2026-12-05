import Foundation
import CLiteRTLM
import OnDeviceAI
@testable import OnDeviceAILiteRT
import XCTest

final class LiteRTNativeBackendTests: XCTestCase {
    func testStructuredCPathPreservesCanonicalEquivalentJsonWireNames() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        let schema = #"{"type":"object","properties":{"é":{"type":"string","enum":["é","e\u0301"]},"e\u0301":{"type":"boolean"}},"required":["é"],"additionalProperties":false}"#
        await load(backend)
        let finished = expectation(description: "distinct wire names accepted")
        _ = backend.countStructuredTokens(prompt: "input", schemaJson: schema, callback: TokenCountSpy(count: { _, exact in
            XCTAssertFalse(exact)
            XCTAssertEqual(runtime.conversationSchema.map { Array($0.utf8) }, Array(schema.utf8))
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testPinnedCAPIConstructsConstrainedConfigurationAndPerRequestSchemaWithoutWeights() throws {
        let schema = #"{"type":"string"}"#
        let config = try LiteRTCAPIRuntime.conversationConfig(schemaJson: schema)
        defer { litert_lm_conversation_config_delete(config) }
        let args = try LiteRTCAPIRuntime.conversationArgs(maxOutputTokens: 17, schemaJson: schema)
        defer { litert_lm_conversation_optional_args_delete(args) }
        XCTAssertThrowsError(try LiteRTCAPIRuntime.conversationConfig(schemaJson: #"{"type":"string","pattern":".*"}"#))
        XCTAssertThrowsError(try LiteRTCAPIRuntime.conversationArgs(maxOutputTokens: 0, schemaJson: schema))
    }

    func testStructuredCountingIncludesSchemaAndUsesConstrainedConversation() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        let schema = #"{"type":"string"}"#
        await load(backend)
        let finished = expectation(description: "structured count")
        _ = backend.countStructuredTokens(prompt: "input", schemaJson: schema, callback: TokenCountSpy(count: { tokens, exact in
            XCTAssertEqual(tokens, Int32(1 + schema.utf8.count + 64))
            XCTAssertFalse(exact)
            XCTAssertEqual(runtime.conversationSchema, schema)
            XCTAssertEqual(runtime.events.last, "deleteConversation")
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testStructuredStreamConfiguresSchemaAtConversationAndRequestBoundaries() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        let schema = #"{"type":"string"}"#
        runtime.chunks = [text("\"Ada\"", final: true)]
        await load(backend)
        let finished = expectation(description: "structured stream")
        var deltas: [String] = []
        _ = backend.streamStructured(prompt: "input", schemaJson: schema, maxOutputTokens: 17, callback: StreamSpy(delta: { deltas.append($0) }, completed: { _, _ in
            XCTAssertEqual(deltas, ["\"Ada\""])
            XCTAssertEqual(runtime.conversationSchema, schema)
            XCTAssertEqual(runtime.requestSchema, schema)
            XCTAssertEqual(Array(runtime.events.suffix(2)), ["wait", "deleteConversation"])
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testUnsupportedStructuredSchemasNeverReachNativeRuntimeOrTextPath() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let counted = expectation(description: "count rejected")
        let streamed = expectation(description: "stream rejected")
        let schema = #"{"type":"integer","minimum":-9223372036854775808,"maximum":9223372036854775807}"#
        _ = backend.countStructuredTokens(prompt: "private", schemaJson: schema, callback: TokenCountSpy(failure: { reason in
            XCTAssertEqual(reason, .invalidRequest)
            counted.fulfill()
        }))
        _ = backend.streamStructured(prompt: "private", schemaJson: schema, maxOutputTokens: 17, callback: StreamSpy(failure: { reason in
            XCTAssertEqual(reason, .invalidRequest)
            streamed.fulfill()
        }))
        await fulfillment(of: [counted, streamed], timeout: 2)
        XCTAssertEqual(runtime.events, ["createEngine"])
        await unload(backend)
    }

    func testStructuredCancellationDrainsBeforeTerminalAndDeletion() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        let started = expectation(description: "structured start")
        runtime.onStart = { started.fulfill() }
        await load(backend)
        let finished = expectation(description: "structured cancellation")
        let operation = backend.streamStructured(prompt: "input", schemaJson: #"{"type":"boolean"}"#, maxOutputTokens: 17, callback: StreamSpy(failure: { reason in
            XCTAssertEqual(reason, .unavailable)
            XCTAssertEqual(Array(runtime.events.suffix(3)), ["cancel", "wait", "deleteConversation"])
            finished.fulfill()
        }))
        await fulfillment(of: [started], timeout: 2)
        operation.cancel()
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testPinnedNativeBinaryImportsAndLinksWithoutModelWeights() throws {
        try LiteRTCAPIRuntime.requireSupportedAPI()
    }

    func testLoadAndIdempotentUnloadDeleteEngineBeforeTerminal() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let finished = expectation(description: "unloaded")
        _ = backend.unload(callback: CompletionSpy(success: {
            runtime.record("terminal")
            XCTAssertEqual(runtime.events, ["createEngine", "deleteEngine", "terminal"])
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
        XCTAssertEqual(runtime.events.filter { $0 == "deleteEngine" }.count, 1)
    }

    func testCancelledLoadFinishesInitializationThenDeletesEngineBeforeTerminal() async {
        let runtime = FakeRuntime()
        let entered = expectation(description: "initialization entered")
        let release = DispatchSemaphore(value: 0)
        runtime.onCreateEngine = { entered.fulfill(); release.wait() }
        let backend = LiteRTNativeBackend(runtime: runtime)
        let finished = expectation(description: "cancelled load cleaned")
        let operation = backend.load(model: model(), callback: CompletionSpy(failure: { reason in
            XCTAssertEqual(reason, .unavailable)
            XCTAssertEqual(runtime.events, ["createEngine", "deleteEngine"])
            finished.fulfill()
        }))
        await fulfillment(of: [entered], timeout: 2)
        operation.cancel()
        operation.cancel()
        release.signal()
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
        XCTAssertEqual(runtime.events.filter { $0 == "deleteEngine" }.count, 1)
    }

    func testFailedLoadDoesNotPublishAnEngineAndHasSafeFailure() async {
        let runtime = FakeRuntime()
        runtime.createError = NSError(domain: "private model path", code: 1)
        let backend = LiteRTNativeBackend(runtime: runtime)
        let finished = expectation(description: "load failed")
        _ = backend.load(model: model(), callback: CompletionSpy(failure: { reason in
            XCTAssertEqual(reason, .protocolViolation)
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
        XCTAssertEqual(runtime.events, ["createEngine"])
    }

    func testTokenCountUsesRenderedInputAndCleansConversationBeforeCallback() async {
        let runtime = FakeRuntime()
        runtime.tokenCount = 37
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let finished = expectation(description: "counted")
        _ = backend.countTokens(prompt: "猫", callback: TokenCountSpy(count: { tokens, exact in
            XCTAssertEqual(tokens, 37)
            XCTAssertFalse(exact)
            XCTAssertEqual(runtime.tokenizedText, "<preface><user>猫</user><assistant>")
            XCTAssertEqual(runtime.events.last, "deleteConversation")
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testTokenCountFailureCleansConversation() async {
        let runtime = FakeRuntime()
        runtime.tokenizeError = LiteRTRuntimeFailure(.contextExceeded)
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let finished = expectation(description: "count failed")
        _ = backend.countTokens(prompt: "input", callback: TokenCountSpy(failure: { reason in
            XCTAssertEqual(reason, .contextExceeded)
            XCTAssertEqual(runtime.events.last, "deleteConversation")
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testOutputCapAndInvalidPromptRejectBeforeCreatingConversation() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        for (prompt, cap): (String, Int32) in [("input", 129), ("input", 0), ("a\0b", 1), ("  ", 1)] {
            let finished = expectation(description: "invalid request")
            _ = backend.stream(prompt: prompt, maxOutputTokens: cap, callback: StreamSpy(failure: { reason in
                XCTAssertEqual(reason, .invalidRequest)
                finished.fulfill()
            }))
            await fulfillment(of: [finished], timeout: 2)
        }
        XCTAssertEqual(runtime.events, ["createEngine"])
        await unload(backend)
    }

    func testEachStreamUsesFreshConversationAndForwardsOrderedDeltasAndNativeCap() async {
        let runtime = FakeRuntime()
        runtime.chunks = [text("猫"), text("🙂", final: true)]
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        for _ in 0..<2 {
            let finished = expectation(description: "stream completed")
            var deltas: [String] = []
            _ = backend.stream(prompt: "input", maxOutputTokens: 17, callback: StreamSpy(delta: { deltas.append($0) }, completed: { input, output in
                XCTAssertEqual(deltas, ["猫", "🙂"])
                XCTAssertEqual(input, -1)
                XCTAssertEqual(output, -1)
                XCTAssertEqual(runtime.events.last, "deleteConversation")
                finished.fulfill()
            }))
            await fulfillment(of: [finished], timeout: 2)
        }
        XCTAssertEqual(runtime.events.filter { $0 == "createConversation" }.count, 2)
        XCTAssertEqual(runtime.events.filter { $0 == "start:17" }.count, 2)
        XCTAssertEqual(runtime.events.filter { $0 == "wait" }.count, 2)
        await unload(backend)
    }

    func testCancellationWithoutFinalCallbackCancelsDrainsDeletesThenCompletes() async {
        let runtime = FakeRuntime()
        let entered = expectation(description: "stream started")
        runtime.onStart = { entered.fulfill() }
        runtime.onWait = { runtime.emit(self.text("late", final: true)) }
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let finished = expectation(description: "cancelled stream cleaned")
        let operation = backend.stream(prompt: "input", maxOutputTokens: 2, callback: StreamSpy(failure: { reason in
            XCTAssertEqual(reason, .unavailable)
            XCTAssertEqual(Array(runtime.events.suffix(3)), ["cancel", "wait", "deleteConversation"])
            finished.fulfill()
        }))
        await fulfillment(of: [entered], timeout: 2)
        operation.cancel()
        operation.cancel()
        await fulfillment(of: [finished], timeout: 2)
        XCTAssertEqual(runtime.events.filter { $0 == "cancel" }.count, 1)
        await unload(backend)
    }

    func testCancelDuringNativeStartWaitsUntilStartReturns() async {
        let runtime = FakeRuntime()
        let entered = expectation(description: "native start entered")
        let release = DispatchSemaphore(value: 0)
        runtime.onStart = {
            entered.fulfill()
            release.wait()
            runtime.record("startReturned")
        }
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let finished = expectation(description: "cancelled stream cleaned")
        let operation = backend.stream(prompt: "input", maxOutputTokens: 2, callback: StreamSpy(failure: { reason in
            XCTAssertEqual(reason, .unavailable)
            XCTAssertEqual(Array(runtime.events.suffix(4)), ["startReturned", "cancel", "wait", "deleteConversation"])
            finished.fulfill()
        }))
        await fulfillment(of: [entered], timeout: 2)
        operation.cancel()
        XCTAssertFalse(runtime.events.contains("cancel"))
        release.signal()
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testMalformedChunkStopsNativeStreamAndIgnoresLateAndDuplicateCallbacks() async {
        let runtime = FakeRuntime()
        runtime.chunks = [LiteRTNativeChunk(json: "{bad", isFinal: false), text("late"), text("late", final: true)]
        runtime.onWait = { runtime.emit(self.text("later", final: true)) }
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let finished = expectation(description: "protocol failure after cleanup")
        _ = backend.stream(prompt: "input", maxOutputTokens: 5, callback: StreamSpy(failure: { reason in
            XCTAssertEqual(reason, .protocolViolation)
            XCTAssertEqual(Array(runtime.events.suffix(3)), ["cancel", "wait", "deleteConversation"])
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testNativeStartFailureStillDrainsAndDeletesConversation() async {
        let runtime = FakeRuntime()
        runtime.startError = LiteRTRuntimeFailure(.contextExceeded)
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let finished = expectation(description: "start failed")
        _ = backend.stream(prompt: "input", maxOutputTokens: 5, callback: StreamSpy(failure: { reason in
            XCTAssertEqual(reason, .contextExceeded)
            XCTAssertEqual(Array(runtime.events.suffix(2)), ["wait", "deleteConversation"])
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        await unload(backend)
    }

    func testUnexpectedDrainFailureRetainsEngineUntilUnloadCanCertifyCleanup() async {
        let runtime = FakeRuntime()
        runtime.chunks = [text("ok", final: true)]
        runtime.waitFailures = 2
        let backend = LiteRTNativeBackend(runtime: runtime)
        await load(backend)
        let failed = expectation(description: "drain failed")
        _ = backend.stream(prompt: "input", maxOutputTokens: 5, callback: StreamSpy(delta: { _ in }, failure: { reason in
            XCTAssertEqual(reason, .protocolViolation)
            XCTAssertFalse(runtime.events.contains("deleteConversation"))
            failed.fulfill()
        }))
        await fulfillment(of: [failed], timeout: 2)
        let retained = expectation(description: "unload retained engine")
        _ = backend.unload(callback: CompletionSpy(failure: { reason in
            XCTAssertEqual(reason, .protocolViolation)
            XCTAssertFalse(runtime.events.contains("deleteEngine"))
            retained.fulfill()
        }))
        await fulfillment(of: [retained], timeout: 2)
        await unload(backend)
        XCTAssertEqual(Array(runtime.events.suffix(3)), ["wait", "deleteConversation", "deleteEngine"])
    }

    func testRequestsWithoutLoadedEngineFailWithoutNativeCalls() async {
        let runtime = FakeRuntime()
        let backend = LiteRTNativeBackend(runtime: runtime)
        let finished = expectation(description: "not loaded")
        _ = backend.stream(prompt: "input", maxOutputTokens: 1, callback: StreamSpy(failure: { reason in
            XCTAssertEqual(reason, .unavailable)
            finished.fulfill()
        }))
        await fulfillment(of: [finished], timeout: 2)
        XCTAssertTrue(runtime.events.isEmpty)
    }

    func testUserMessageEscapesInputWithoutChangingContent() throws {
        let prompt = "quote \" slash \\ newline\n猫🙂"
        let json = try liteRTUserMessage(prompt)
        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        let content = try XCTUnwrap(object["content"] as? [[String: Any]])
        XCTAssertEqual(content.first?["text"] as? String, prompt)
        XCTAssertEqual(object["role"] as? String, "user")
    }

    func testTextParserKeepsReasoningPrivateAndRejectsUnsupportedPayloads() throws {
        XCTAssertEqual(try liteRTTextDelta(#"{"channels":{"analysis":"private reasoning"}}"#), "")
        XCTAssertEqual(try liteRTTextDelta(#"{"role":"assistant","content":[{"type":"text","text":"猫"}],"channels":{"analysis":"private"}}"#), "猫")
        for payload in [
            "[]", "{}", "{bad", #"{"content":"text"}"#,
            #"{"content":[{"type":"image","path":"private"}]}"#,
            #"{"content":[{"type":"text","text":4}]}"#,
            #"{"role":"user","content":[]}"#,
            #"{"tool_calls":[{"function":{"name":"ignored"}}],"content":[]}"#,
            #"{"channels":{"analysis":4}}"#,
            String(repeating: " ", count: liteRTMaximumChunkBytes + 1),
        ] {
            XCTAssertThrowsError(try liteRTTextDelta(payload))
        }
    }

    private func model() -> LiteRtModel {
        LiteRtModel(path: "/synthetic/model.litertlm", contextWindowTokens: 1_024, maxOutputTokens: 128, estimatedResidentBytes: 1_024)
    }

    private func load(_ backend: LiteRTNativeBackend) async {
        let finished = expectation(description: "loaded")
        _ = backend.load(model: model(), callback: CompletionSpy(success: { finished.fulfill() }))
        await fulfillment(of: [finished], timeout: 2)
    }

    private func unload(_ backend: LiteRTNativeBackend) async {
        let finished = expectation(description: "unloaded")
        _ = backend.unload(callback: CompletionSpy(success: { finished.fulfill() }))
        await fulfillment(of: [finished], timeout: 2)
    }

    private func text(_ text: String, final: Bool = false) -> LiteRTNativeChunk {
        let json = try! JSONSerialization.data(withJSONObject: ["role": "assistant", "content": [["type": "text", "text": text]]])
        return LiteRTNativeChunk(json: String(decoding: json, as: UTF8.self), isFinal: final)
    }
}

private final class FakeRuntime: LiteRTNativeAPI {
    private let lock = NSLock()
    private var storedEvents: [String] = []
    var events: [String] { lock.lock(); defer { lock.unlock() }; return storedEvents }
    var chunks: [LiteRTNativeChunk] = []
    var tokenCount: Int32 = 1
    var tokenizedText = ""
    var createError: Error?
    var tokenizeError: Error?
    var startError: Error?
    var waitFailures = 0
    var onCreateEngine: (() -> Void)?
    var onStart: (() -> Void)?
    var onWait: (() -> Void)?
    var conversationSchema: String?
    var requestSchema: String?
    private var receive: ((LiteRTNativeChunk) -> Void)?

    func record(_ value: String) { lock.lock(); storedEvents.append(value); lock.unlock() }

    func createEngine(model: LiteRtModel) throws -> LiteRTEngineHandle {
        record("createEngine")
        onCreateEngine?()
        if let createError { throw createError }
        return LiteRTEngineHandle(OpaquePointer(bitPattern: 1)!)
    }

    func deleteEngine(_ engine: LiteRTEngineHandle) { record("deleteEngine") }

    func createConversation(engine: LiteRTEngineHandle, schemaJson: String?) throws -> LiteRTConversationHandle {
        record("createConversation")
        conversationSchema = schemaJson
        return LiteRTConversationHandle(OpaquePointer(bitPattern: 2)!)
    }

    func deleteConversation(_ conversation: LiteRTConversationHandle) { record("deleteConversation") }

    func renderInput(conversation: LiteRTConversationHandle, message: String) throws -> String {
        record("renderInput")
        let object = try JSONSerialization.jsonObject(with: Data(message.utf8)) as! [String: Any]
        let content = object["content"] as! [[String: String]]
        return "<preface><user>" + content[0]["text"]! + "</user><assistant>"
    }

    func tokenize(engine: LiteRTEngineHandle, text: String) throws -> Int32 {
        record("tokenize")
        tokenizedText = text
        if let tokenizeError { throw tokenizeError }
        return tokenCount
    }

    func startStream(conversation: LiteRTConversationHandle, message: String, maxOutputTokens: Int32, schemaJson: String?, receive: @escaping (LiteRTNativeChunk) -> Void) throws {
        record("start:\(maxOutputTokens)")
        requestSchema = schemaJson
        self.receive = receive
        onStart?()
        if let startError { throw startError }
        chunks.forEach(receive)
    }

    func emit(_ chunk: LiteRTNativeChunk) { receive?(chunk) }
    func cancel(_ conversation: LiteRTConversationHandle) { record("cancel") }

    func waitUntilDone(_ conversation: LiteRTConversationHandle) throws {
        record("wait")
        onWait?()
        if waitFailures > 0 { waitFailures -= 1; throw LiteRTRuntimeFailure(.protocolViolation) }
    }
}

private final class CompletionSpy: NSObject, LiteRtCompletionCallback {
    let success: () -> Void
    let failure: (FailureReason) -> Void
    init(success: @escaping () -> Void = { XCTFail("Unexpected completion") }, failure: @escaping (FailureReason) -> Void = { _ in XCTFail("Unexpected failure") }) {
        self.success = success
        self.failure = failure
    }
    func onSuccess() { success() }
    func onFailure(reason: FailureReason) { failure(reason) }
}

private final class TokenCountSpy: NSObject, LiteRtTokenCountCallback {
    let count: (Int32, Bool) -> Void
    let failure: (FailureReason) -> Void
    init(count: @escaping (Int32, Bool) -> Void = { _, _ in XCTFail("Unexpected token count") }, failure: @escaping (FailureReason) -> Void = { _ in XCTFail("Unexpected failure") }) {
        self.count = count
        self.failure = failure
    }
    func onCount(tokens: Int32, exact: Bool) { count(tokens, exact) }
    func onFailure(reason: FailureReason) { failure(reason) }
}

private final class StreamSpy: NSObject, LiteRtStreamCallback {
    let delta: (String) -> Void
    let completed: (Int32, Int32) -> Void
    let failure: (FailureReason) -> Void
    init(delta: @escaping (String) -> Void = { _ in XCTFail("Unexpected delta") }, completed: @escaping (Int32, Int32) -> Void = { _, _ in XCTFail("Unexpected completion") }, failure: @escaping (FailureReason) -> Void = { _ in XCTFail("Unexpected failure") }) {
        self.delta = delta
        self.completed = completed
        self.failure = failure
    }
    func onDelta(text: String) { delta(text) }
    func onCompleted(inputTokens: Int32, outputTokens: Int32) { completed(inputTokens, outputTokens) }
    func onFailure(reason: FailureReason) { failure(reason) }
}
