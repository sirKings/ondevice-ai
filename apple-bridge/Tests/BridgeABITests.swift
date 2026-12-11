import Foundation
import XCTest
import COnDeviceAIAppleBridge
@testable import OnDeviceAIAppleBridge

final class BridgeABITests: XCTestCase {
    func testCAbiVersionAndExplicitNumericValues() {
        XCTAssertEqual(COnDeviceAIAppleBridge.oda_apple_abi_version(), UInt32(ODA_APPLE_ABI_VERSION))
        XCTAssertEqual(AppleModelMode.privateCloudCompute.rawValue, Int32(ODA_APPLE_MODE_PRIVATE_CLOUD_COMPUTE))
        XCTAssertEqual(AppleAvailability.missingEntitlement.rawValue, Int32(ODA_APPLE_MISSING_ENTITLEMENT))
        XCTAssertEqual(FailureReason.protocolViolation.rawValue, Int32(ODA_APPLE_FAILURE_PROTOCOL_VIOLATION))
        XCTAssertEqual(ConstraintUnsupportedReason.unavailableBackend.rawValue, Int32(ODA_APPLE_SCHEMA_UNAVAILABLE_BACKEND))
    }

    func testMissingEntitlementStatusAndDrainThroughCEntryPoint() async {
        let recorder = Recorder()
        let id = start(recorder, kind: ODA_APPLE_REQUEST_STATUS)
        XCTAssertNotEqual(id, 0)
        await fulfillment(of: [recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [ODA_APPLE_EVENT_STATUS, ODA_APPLE_EVENT_DRAINED])
        XCTAssertEqual(recorder.events.first?.code, ODA_APPLE_MISSING_ENTITLEMENT)
        XCTAssertEqual(recorder.events.first?.value1, 32_768)
        XCTAssertTrue(recorder.events.allSatisfy { $0.id == id })
        COnDeviceAIAppleBridge.oda_apple_cancel(id)
        COnDeviceAIAppleBridge.oda_apple_cancel(0)
    }

    func testCountCannotBypassMissingEntitlement() async {
        let recorder = Recorder()
        _ = start(recorder, kind: ODA_APPLE_REQUEST_COUNT, prompt: "private synthetic input")
        await fulfillment(of: [recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [ODA_APPLE_EVENT_FAILURE, ODA_APPLE_EVENT_DRAINED])
        XCTAssertEqual(recorder.events.first?.code, ODA_APPLE_FAILURE_AUTHENTICATION_FAILED)
        XCTAssertTrue(recorder.events.allSatisfy { $0.text == nil })
    }

    func testSchemaCheckCannotBypassMissingEntitlement() async {
        let recorder = Recorder()
        _ = start(recorder, kind: ODA_APPLE_REQUEST_CHECK_SCHEMA, schema: #"{"type":"string"}"#)
        await fulfillment(of: [recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [ODA_APPLE_EVENT_SCHEMA_UNSUPPORTED, ODA_APPLE_EVENT_DRAINED])
        XCTAssertEqual(recorder.events.first?.code, ODA_APPLE_SCHEMA_UNAVAILABLE_BACKEND)
    }

    func testMalformedUtf8IsNotRepairedOrSentToAProvider() async {
        let recorder = Recorder()
        let invalid: [UInt8] = [0xC3, 0x28]
        let id = invalid.withUnsafeBufferPointer {
            COnDeviceAIAppleBridge.oda_apple_start(2, 0, 2, $0.baseAddress, UInt64($0.count), nil, 0, 4,
                                                  recorder.context, recordEvent)
        }
        XCTAssertNotEqual(id, 0)
        await fulfillment(of: [recorder.drained], timeout: 2)
        assertInvalidRequest(recorder)
    }

    func testMalformedSchemaUtf8CannotBecomeAConstraintRequest() async {
        let recorder = Recorder()
        let invalid: [UInt8] = [0xED, 0xA0, 0x80]
        _ = invalid.withUnsafeBufferPointer {
            COnDeviceAIAppleBridge.oda_apple_start(1, 0, 4, nil, 0, $0.baseAddress, UInt64($0.count),
                                                  4, recorder.context, recordEvent)
        }
        await fulfillment(of: [recorder.drained], timeout: 2)
        assertInvalidRequest(recorder)
    }

    func testUnsupportedDirectStructuredCallsFailBeforeModelAccess() async {
        for kind: Int32 in [5, 6] {
            let recorder = Recorder()
            let schema = Array(#"{"type":"string","pattern":"private"}"#.utf8)
            _ = schema.withUnsafeBufferPointer {
                COnDeviceAIAppleBridge.oda_apple_start(1, 0, kind, nil, 0, $0.baseAddress,
                                                      UInt64($0.count), 4, recorder.context, recordEvent)
            }
            await fulfillment(of: [recorder.drained], timeout: 2)
            assertInvalidRequest(recorder)
        }
    }

    func testOversizedLengthIsRejectedBeforeReadingPointer() async {
        let recorder = Recorder()
        _ = COnDeviceAIAppleBridge.oda_apple_start(2, 0, 2, UnsafePointer<UInt8>(bitPattern: 1),
                                                   1_048_577, nil, 0, 4, recorder.context, recordEvent)
        await fulfillment(of: [recorder.drained], timeout: 2)
        assertInvalidRequest(recorder)
    }

    func testInvalidFlagsAndNullInputStillDrainExactlyOnce() async {
        for (mode, entitlement, kind, pointer, length, maximum): (Int32, Int32, Int32, UnsafePointer<UInt8>?, UInt64, Int32) in [
            (0, 0, 1, nil, 0, 1), (1, -1, 1, nil, 0, 1),
            (1, 0, 0, nil, 0, 1), (1, 0, 2, nil, 1, 1), (1, 0, 3, nil, 0, 0)
        ] {
            let recorder = Recorder()
            let id = COnDeviceAIAppleBridge.oda_apple_start(mode, entitlement, kind, pointer, length,
                                                           nil, 0, maximum, recorder.context, recordEvent)
            XCTAssertNotEqual(id, 0)
            await fulfillment(of: [recorder.drained], timeout: 2)
            assertInvalidRequest(recorder)
        }
        XCTAssertEqual(COnDeviceAIAppleBridge.oda_apple_start(1, 0, 1, nil, 0, nil, 0, 0, nil, nil), 0)
    }

    func testRequestCopiesUtf8AndPreservesEmbeddedNul() throws {
        var bytes: [UInt8] = [0xE7, 0x8C, 0xAB, 0, 0x61]
        let copied = try bytes.withUnsafeBufferPointer {
            try BridgeRequest.copy(mode: 1, entitlement: 0, kind: 2, prompt: $0.baseAddress,
                                   promptLength: UInt64($0.count), schema: nil, schemaLength: 0, maxOutputTokens: 1)
        }
        bytes = Array(repeating: 0x7A, count: bytes.count)
        XCTAssertEqual(Array(copied.prompt.utf8), [0xE7, 0x8C, 0xAB, 0, 0x61])
    }

    func testSnapshotIsBorrowedUtf8AndCompletionIsUnique() async {
        let recorder = Recorder()
        _ = BridgeRegistry.shared.start(context: recorder.context, callback: recordEvent) { operation in
            operation.emit(.snapshot, text: "猫\u{0}é")
            operation.emit(.completed, value1: -1, value2: -1)
            operation.emit(.failure, code: 10)
            operation.emit(.snapshot, text: "late")
        }
        await fulfillment(of: [recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [5, 6, 8])
        XCTAssertEqual(recorder.events.first?.text, "猫\u{0}é")
        XCTAssertEqual(recorder.events[1].value1, -1)
    }

    func testReentrantCancelBeforeTaskInstallationStillCancelsInstalledTask() async {
        let recorder = Recorder()
        let gate = AsyncGate()
        let observedCancelled = expectation(description: "installed task observes earlier cancellation")
        let operation = BridgeOperation(id: 73, context: recorder.context, callback: recordEvent)
        recorder.hook = { event in
            if event.kind == ODA_APPLE_EVENT_SNAPSHOT { operation.cancel() }
        }
        operation.emit(.snapshot, text: "first")
        let task = Task {
            await gate.wait()
            if Task.isCancelled { observedCancelled.fulfill() }
            XCTAssertFalse(operation.emit(.completed))
            operation.finish()
        }
        operation.install(task)
        gate.open()
        await fulfillment(of: [observedCancelled, recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [5, 8])
        XCTAssertEqual(recorder.events.last?.code, ODA_APPLE_DRAIN_CANCELLED)
        XCTAssertFalse(operation.emit(.snapshot, text: "after drain"))
        operation.finish()
        XCTAssertEqual(recorder.events.count, 2)
    }

    func testCancellationDoesNotDrainUntilNativeCleanupReturns() async {
        let recorder = Recorder()
        let entered = expectation(description: "native body entered")
        let cancelled = expectation(description: "native body cancelling")
        let cleanup = AsyncGate()
        let id = BridgeRegistry.shared.start(context: recorder.context, callback: recordEvent) { operation in
            operation.emit(.snapshot, text: "first")
            entered.fulfill()
            do { try await Task.sleep(nanoseconds: 60_000_000_000) }
            catch { cancelled.fulfill() }
            // A cancelled native API can still have asynchronous cleanup to await.
            await cleanup.wait()
            XCTAssertFalse(operation.emit(.completed))
        }
        await fulfillment(of: [entered], timeout: 2)
        DispatchQueue.concurrentPerform(iterations: 64) { _ in COnDeviceAIAppleBridge.oda_apple_cancel(id) }
        await fulfillment(of: [cancelled], timeout: 2)
        XCTAssertFalse(recorder.events.contains { $0.kind == ODA_APPLE_EVENT_DRAINED })
        cleanup.open()
        await fulfillment(of: [recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [5, 8])
        XCTAssertEqual(recorder.events.last?.code, ODA_APPLE_DRAIN_CANCELLED)
        DispatchQueue.concurrentPerform(iterations: 64) { _ in COnDeviceAIAppleBridge.oda_apple_cancel(id) }
        XCTAssertEqual(recorder.events.count, 2)
    }

    func testCallbackCanStartAnotherOperationAndCancelItself() async {
        let first = Recorder()
        let nested = Recorder()
        first.hook = { event in
            if event.kind == ODA_APPLE_EVENT_SNAPSHOT {
                _ = start(nested, kind: ODA_APPLE_REQUEST_STATUS)
                COnDeviceAIAppleBridge.oda_apple_cancel(event.id)
            }
        }
        _ = BridgeRegistry.shared.start(context: first.context, callback: recordEvent) { operation in
            operation.emit(.snapshot, text: "first")
            operation.emit(.completed)
        }
        await fulfillment(of: [first.drained, nested.drained], timeout: 2)
        XCTAssertEqual(first.events.map(\.kind), [5, 8])
        XCTAssertEqual(nested.events.map(\.kind), [1, 8])
    }

    func testCrossThreadCancellationDoesNotWaitForActiveCallback() async {
        let recorder = Recorder()
        let callbackEntered = expectation(description: "callback entered")
        let cancelReturned = expectation(description: "cancel returned while callback active")
        let releaseCallback = DispatchSemaphore(value: 0)
        recorder.hook = { event in
            if event.kind == ODA_APPLE_EVENT_SNAPSHOT {
                callbackEntered.fulfill()
                _ = releaseCallback.wait(timeout: .now() + 3)
            }
        }
        let id = BridgeRegistry.shared.start(context: recorder.context, callback: recordEvent) { operation in
            operation.emit(.snapshot, text: "first")
            operation.emit(.completed)
        }
        await fulfillment(of: [callbackEntered], timeout: 2)
        DispatchQueue.global().async {
            COnDeviceAIAppleBridge.oda_apple_cancel(id)
            cancelReturned.fulfill()
        }
        await fulfillment(of: [cancelReturned], timeout: 1)
        releaseCallback.signal()
        await fulfillment(of: [recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [5, 8])
        XCTAssertEqual(recorder.events.last?.code, ODA_APPLE_DRAIN_CANCELLED)
    }

    func testResponseBoundsUseUtf16UnitsAndNeverForwardOversizedText() async {
        let recorder = Recorder()
        _ = BridgeRegistry.shared.start(context: recorder.context, callback: recordEvent) { operation in
            XCTAssertFalse(operation.emit(.snapshot, text: String(repeating: "😀", count: 131_073)))
            operation.emit(.completed)
        }
        await fulfillment(of: [recorder.drained], timeout: 2)
        XCTAssertEqual(recorder.events.map(\.kind), [7, 8])
        XCTAssertEqual(recorder.events.first?.code, ODA_APPLE_FAILURE_INVALID_OUTPUT)
        XCTAssertTrue(recorder.events.allSatisfy { $0.text == nil })
    }

    func testUnknownErrorsNeverForwardPrivateDiagnostics() {
        let error = NSError(domain: "private", code: 1, userInfo: [NSLocalizedDescriptionKey: "private prompt"])
        XCTAssertEqual(safeFailureReason(error), .protocolViolation)
        XCTAssertEqual(safeFailureReason(URLError(.notConnectedToInternet)), .network)
    }

    func testUnavailableStatusDoesNotReadUninitializedCapacity() async throws {
        for availability: AppleAvailability in [.notReady, .notEnabled, .unsupportedDevice] {
            let status = try await onDeviceModelStatus(
                availability: { availability }, contextSize: { XCTFail("must not read capacity"); return 0 },
                prepare: { XCTFail("must not prepare unavailable model"); return NSObject() }
            )
            XCTAssertEqual(status.availability, availability)
            XCTAssertEqual(status.capacity, 4_096)
        }
        var capacity = 0
        let prepared = try await onDeviceModelStatus(
            availability: { .available }, contextSize: { capacity },
            prepare: { capacity = 8_192; return NSObject() }
        )
        XCTAssertEqual(prepared.availability, .available)
        XCTAssertEqual(prepared.capacity, 8_192)
        let ready = try await onDeviceModelStatus(
            availability: { .available }, contextSize: { 12_288 },
            prepare: { XCTFail("must not prepare initialized metadata"); return NSObject() }
        )
        XCTAssertEqual(ready.capacity, 12_288)
        do {
            _ = try await onDeviceModelStatus(
                availability: { .available }, contextSize: { Int.max },
                prepare: { XCTFail("overflow must fail before preparation"); return NSObject() }
            )
            XCTFail("Overflow must fail closed")
        } catch {
            XCTAssertEqual((error as? NativeFailure)?.reason, .protocolViolation)
        }
    }

    private func assertInvalidRequest(_ recorder: Recorder, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(recorder.events.map(\.kind), [7, 8], file: file, line: line)
        XCTAssertEqual(recorder.events.first?.code, ODA_APPLE_FAILURE_INVALID_REQUEST, file: file, line: line)
        XCTAssertEqual(recorder.events.last?.code, ODA_APPLE_DRAIN_FINISHED, file: file, line: line)
    }
}

private struct Event {
    let id: UInt64
    let kind: Int
    let code: Int
    let value1: Int64
    let value2: Int64
    let text: String?
}

private final class Recorder: @unchecked Sendable {
    let drained = XCTestExpectation(description: "operation drained")
    private let lock = NSLock()
    private var storage: [Event] = []
    var hook: ((Event) -> Void)?
    var context: UnsafeMutableRawPointer { Unmanaged.passUnretained(self).toOpaque() }
    var events: [Event] { lock.lock(); defer { lock.unlock() }; return storage }
    func receive(_ event: Event) {
        lock.lock()
        storage.append(event)
        lock.unlock()
        hook?(event)
        if event.kind == ODA_APPLE_EVENT_DRAINED { drained.fulfill() }
    }
}

private func recordEvent(_ context: UnsafeMutableRawPointer?, _ id: UInt64, _ kind: Int32, _ code: Int32,
                         _ value1: Int64, _ value2: Int64, _ bytes: UnsafePointer<UInt8>?, _ length: UInt64) {
    let recorder = Unmanaged<Recorder>.fromOpaque(context!).takeUnretainedValue()
    let text = bytes.map { String(decoding: UnsafeBufferPointer(start: $0, count: Int(length)), as: UTF8.self) }
    recorder.receive(Event(id: id, kind: Int(kind), code: Int(code), value1: value1, value2: value2, text: text))
}

private func start(_ recorder: Recorder, kind: Int, prompt: String = "", schema: String = "") -> UInt64 {
    let prompt = Array(prompt.utf8)
    let schema = Array(schema.utf8)
    return prompt.withUnsafeBufferPointer { prompt in
        schema.withUnsafeBufferPointer { schema in
            COnDeviceAIAppleBridge.oda_apple_start(2, 0, Int32(kind), prompt.baseAddress, UInt64(prompt.count),
                                                  schema.baseAddress, UInt64(schema.count), 8,
                                                  recorder.context, recordEvent)
        }
    }
}

private final class AsyncGate: @unchecked Sendable {
    private let lock = NSLock()
    private var isOpen = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    func wait() async {
        await withCheckedContinuation { continuation in
            lock.lock()
            if isOpen { lock.unlock(); continuation.resume() }
            else { waiters.append(continuation); lock.unlock() }
        }
    }
    func open() {
        lock.lock()
        isOpen = true
        let current = waiters
        waiters.removeAll()
        lock.unlock()
        current.forEach { $0.resume() }
    }
}
