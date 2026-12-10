import CryptoKit
import Foundation
import OnDeviceAI
import OnDeviceAIApple
import OnDeviceAILiteRT
import OnDeviceAIOnnx
import OnDeviceAINotices
import XCTest

/// Artifact compatibility only: all text is scripted, with no model or network.
/// Keep these tests serial: the public application runtime is a singleton.
@MainActor
final class ArtifactConsumerTests: XCTestCase {
    func testGlobalRuntimeNormalizesSnapshotsAndDrainsCompletion() async {
        let backend = ScriptedBackend()
        initialize(backend)
        XCTAssertTrue(OnDeviceAi.shared.isInitialized)
        XCTAssertEqual(backend.statusCalls, 0, "Initialization must only register the borrowed provider")
        let bridge = AppleAiStream()
        let finished = expectation(description: "completed after collection drained")
        let observer = StreamObserver(finished: finished)
        let operation = bridge.stream(prompt: "synthetic input", observer: observer)
        _ = operation
        await fulfillment(of: [finished], timeout: 5)
        XCTAssertEqual(observer.outcome, .completed)
        XCTAssertEqual(observer.terminalCount, 1)
        XCTAssertEqual(observer.textUpdates, ["fixture", "fixture response"])
        XCTAssertEqual(observer.completedText, "fixture response")
        XCTAssertEqual(observer.failureCount, 0)
        XCTAssertTrue(observer.callbacksWereOnMainThread)
        XCTAssertEqual(backend.streamCalls, 1)
        bridge.close()
        OnDeviceAi.shared.shutdown()
        XCTAssertFalse(OnDeviceAi.shared.isInitialized)
    }

    func testCancellationFinishesBeforeGlobalRuntimeCanBeReleased() async {
        let backend = ScriptedBackend(holdAfterFirstSnapshot: true)
        initialize(backend)
        let bridge = AppleAiStream()
        let firstText = expectation(description: "first normalized text")
        let finished = expectation(description: "cancelled after collection drained")
        let observer = StreamObserver(finished: finished, firstText: firstText)
        let operation = bridge.stream(prompt: "synthetic cancellation", observer: observer)
        await fulfillment(of: [firstText], timeout: 5)
        operation.cancel()
        operation.cancel()
        await fulfillment(of: [finished], timeout: 5)
        XCTAssertEqual(observer.outcome, .cancelled)
        XCTAssertEqual(observer.terminalCount, 1)
        XCTAssertNil(observer.completedText)
        XCTAssertEqual(backend.cancelCalls, 1)
        bridge.close()
        // onFinished is the public drain signal; shutdown is valid here.
        OnDeviceAi.shared.shutdown()
        XCTAssertFalse(OnDeviceAi.shared.isInitialized)
    }

    func testUnavailableLocalProviderFailsWithoutStartingInference() async {
        let backend = ScriptedBackend(unavailable: true)
        initialize(backend)
        let bridge = AppleAiStream()
        let finished = expectation(description: "unavailable provider terminal")
        let observer = StreamObserver(finished: finished)
        _ = bridge.stream(prompt: "synthetic unavailable", observer: observer)
        await fulfillment(of: [finished], timeout: 5)
        XCTAssertEqual(observer.outcome, .failed)
        XCTAssertEqual(observer.terminalCount, 1)
        XCTAssertEqual(observer.failureCount, 1)
        XCTAssertEqual(backend.streamCalls, 0)
        XCTAssertTrue(observer.textUpdates.isEmpty)
        bridge.close()
        OnDeviceAi.shared.shutdown()
    }

    func testStructuredSessionAndRetrievalPublicContracts() {
        let constraint = JsonOutputConstraint(root: JsonSchemaValueObject(properties: [
            JsonSchemaProperty(name: "label", value: JsonSchemaValueString(enumValues: ["fixture"]), required: true),
        ]))
        let request = GenerationRequest(
            prompt: "synthetic structured input", outputConstraint: constraint,
            maxOutputTokens: 16, requiredCapabilities: []
        )
        XCTAssertEqual(request.outputConstraint?.schemaJson, constraint.schemaJson)
        XCTAssertTrue(constraint.schemaJson.contains("label"))
        let options = StructuredGenerationOptions()
        XCTAssertGreaterThan(options.maxOutputTokens, 0)
        XCTAssertEqual(options.mode, .validatedPrompt)

        let session = SessionSnapshot(
            id: SessionId(value: "swift-fixture"),
            version: SessionVersion(generation: "synthetic-v1", revision: 0),
            instructions: "Use synthetic data only.", turns: [], summary: nil
        )
        let updated = session.withSummary(replacement: nil)
        XCTAssertEqual(updated.version.revision, 1)
        XCTAssertEqual(updated.id.value, "swift-fixture")
        XCTAssertTrue(updated.turns.isEmpty)
        XCTAssertEqual(session.version.revision, 0)

        let document = SourceDocument(
            id: DocumentId(value: "synthetic-document"), revision: "v1", text: "alpha beta gamma"
        )
        let chunker = CharacterTextChunker(profile: ChunkingProfile(maxCodePoints: 8, overlapCodePoints: 0))
        let chunks = chunker.chunk(document: document)
        XCTAssertFalse(chunks.isEmpty)
        XCTAssertEqual(chunks.map(\.text).joined(), document.text)
        XCTAssertEqual(document.digest.count, 64)
        let profile = EmbeddingProfile(
            modelId: "synthetic-no-model", modelRevision: "v1", dimensions: 2,
            preprocessingVersion: "v1", documentFormatVersion: "v1", queryFormatVersion: "v1"
        )
        XCTAssertEqual(profile.dimensions, 2)
    }

    func testAllThreeProductsLinkWithoutWeightsOrNativeGeneration() async {
        // Construction does not probe Apple Intelligence or load a model.
        let apple = AppleProviders.onDevice()
        _ = apple
        let liteRT = LiteRTNativeBackend()
        let onnx = OnnxNativeBackend()
        let textDisposed = expectation(description: "unloaded LiteRT backend disposed")
        let embeddingDisposed = expectation(description: "unloaded ONNX backend disposed")
        _ = liteRT.unload(callback: TextCompletion(finished: textDisposed))
        _ = onnx.unload(completion: EmbeddingCompletion(finished: embeddingDisposed))
        await fulfillment(of: [textDisposed, embeddingDisposed], timeout: 5)
    }

    func testDistributedNoticeResourcesAreAvailableToTheSwiftHost() throws {
        let notices = OnDeviceAINotices.directoryURL
        let firstParty = try Data(contentsOf: notices.appendingPathComponent("FirstPartyLICENSE"))
        XCTAssertFalse(firstParty.isEmpty)
        let native = notices.appendingPathComponent("Native")
        let manifest = try Data(contentsOf: native.appendingPathComponent("manifest.json"))
        _ = try JSONSerialization.jsonObject(with: manifest)
        XCTAssertFalse(try Data(contentsOf: native.appendingPathComponent("index.md")).isEmpty)
        let sourceInformation = try Data(contentsOf: native.appendingPathComponent("source-information.md"))
        XCTAssertEqual(
            SHA256.hash(data: sourceInformation).map { String(format: "%02x", $0) }.joined(),
            "013f7fed24d29f45532091c8e4c3a2dee1d5abc162665b4240014e08814597d2"
        )
        let objects = try FileManager.default.contentsOfDirectory(
            at: native.appendingPathComponent("objects"), includingPropertiesForKeys: nil
        )
        XCTAssertFalse(objects.isEmpty)
        let runtime = notices.appendingPathComponent("Kotlin")
        let runtimeManifest = try Data(contentsOf: runtime.appendingPathComponent("manifest.json"))
        let runtimeMetadata = try XCTUnwrap(JSONSerialization.jsonObject(with: runtimeManifest) as? [String: Any])
        XCTAssertEqual(runtimeMetadata["schemaVersion"] as? Int, 1)
        XCTAssertFalse(try Data(contentsOf: runtime.appendingPathComponent("index.md")).isEmpty)
        let runtimeObjects = try FileManager.default.contentsOfDirectory(
            at: runtime.appendingPathComponent("objects"), includingPropertiesForKeys: nil
        )
        XCTAssertFalse(runtimeObjects.isEmpty)
        for object in runtimeObjects {
            let original = try Data(contentsOf: object)
            XCTAssertFalse(original.isEmpty)
            let digest = SHA256.hash(data: original).map { String(format: "%02x", $0) }.joined()
            XCTAssertEqual(digest, object.deletingPathExtension().lastPathComponent)
        }
    }

    private func initialize(_ backend: ScriptedBackend) {
        XCTAssertFalse(OnDeviceAi.shared.isInitialized)
        let provider = AppleProvider(backend: backend, bufferCapacity: 8, maximumResponseCharacters: 1_024)
        OnDeviceAi.shared.initialize(
            provider: provider, maxOutputTokens: 32,
            policy: RoutingPolicyKt.localOnly(maxAttempts: 1, safetyMarginTokens: 8)
        )
    }
}

private final class StreamObserver: NSObject, AppleStreamObserver {
    let finished: XCTestExpectation
    let firstText: XCTestExpectation?
    var textUpdates: [String] = []
    var completedText: String?
    var failureCount = 0
    var terminalCount = 0
    var outcome: AppleStreamOutcome?
    var callbacksWereOnMainThread = true

    init(finished: XCTestExpectation, firstText: XCTestExpectation? = nil) {
        self.finished = finished
        self.firstText = firstText
    }

    func onEvent(event: InferenceEvent) {
        callbacksWereOnMainThread = callbacksWereOnMainThread && Thread.isMainThread
        if let update = event as? InferenceEventTextUpdated {
            textUpdates.append(update.text)
            if textUpdates.count == 1 { firstText?.fulfill() }
        }
        if let completed = event as? InferenceEventCompleted { completedText = completed.response.text }
        if event is InferenceEventFailed { failureCount += 1 }
    }

    func onFinished(outcome: AppleStreamOutcome) {
        callbacksWereOnMainThread = callbacksWereOnMainThread && Thread.isMainThread
        self.outcome = outcome
        terminalCount += 1
        finished.fulfill()
    }
}

private final class ScriptedBackend: NSObject, AppleBackend {
    let mode: AppleModelMode = .onDevice
    let unavailable: Bool
    let holdAfterFirstSnapshot: Bool
    private let lock = NSLock()
    private var statuses = 0
    private var streams = 0
    private var cancellations = 0
    var statusCalls: Int { lock.lock(); defer { lock.unlock() }; return statuses }
    var streamCalls: Int { lock.lock(); defer { lock.unlock() }; return streams }
    var cancelCalls: Int { lock.lock(); defer { lock.unlock() }; return cancellations }

    init(unavailable: Bool = false, holdAfterFirstSnapshot: Bool = false) {
        self.unavailable = unavailable
        self.holdAfterFirstSnapshot = holdAfterFirstSnapshot
    }

    func status(callback: AppleStatusCallback) -> AppleOperation {
        lock.lock(); statuses += 1; lock.unlock()
        callback.onStatus(availability: unavailable ? .unsupportedDevice : .available, contextWindowTokens: 4_096)
        return ScriptedOperation()
    }

    func countTokens(prompt: String, callback: AppleTokenCountCallback) -> AppleOperation {
        callback.onCount(tokens: Int32(prompt.utf8.count), exact: true)
        return ScriptedOperation()
    }

    func stream(prompt: String, maxOutputTokens: Int32, callback: AppleStreamCallback) -> AppleOperation {
        lock.lock(); streams += 1; lock.unlock()
        let task = Task { @MainActor in
            do {
                try Task.checkCancellation()
                callback.onSnapshot(text: "fixture")
                try await Task.sleep(nanoseconds: holdAfterFirstSnapshot ? 60_000_000_000 : 20_000_000)
                try Task.checkCancellation()
                callback.onSnapshot(text: "fixture response")
                callback.onCompleted(inputTokens: 4, outputTokens: 2)
            } catch { /* cancelled scripted operations emit no further callbacks */ }
        }
        return ScriptedOperation(task: task, onCancel: { [self] in
            lock.lock(); cancellations += 1; lock.unlock()
        })
    }
}

private final class ScriptedOperation: NSObject, AppleOperation {
    let task: Task<Void, Never>?
    let onCancel: () -> Void
    private let lock = NSLock()
    private var cancelled = false
    init(task: Task<Void, Never>? = nil, onCancel: @escaping () -> Void = {}) {
        self.task = task
        self.onCancel = onCancel
    }
    func cancel() {
        lock.lock()
        let first = !cancelled
        cancelled = true
        lock.unlock()
        if first { task?.cancel(); onCancel() }
    }
}

private final class TextCompletion: NSObject, LiteRtCompletionCallback {
    let finished: XCTestExpectation
    init(finished: XCTestExpectation) { self.finished = finished }
    func onSuccess() { finished.fulfill() }
    func onFailure(reason: FailureReason) { XCTFail("Unexpected unloaded LiteRT cleanup failure: \(reason)"); finished.fulfill() }
}

private final class EmbeddingCompletion: NSObject, OnnxCompletionCallback {
    let finished: XCTestExpectation
    init(finished: XCTestExpectation) { self.finished = finished }
    func onSuccess() { finished.fulfill() }
    func onFailure(reason: FailureReason) { XCTFail("Unexpected unloaded ONNX cleanup failure: \(reason)"); finished.fulfill() }
}
