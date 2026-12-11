import Foundation
import OnDeviceAI
@testable import OnDeviceAIApple
import XCTest

final class FoundationModelsBackendTests: XCTestCase {
    func testPccRequiresExplicitHostEntitlementConfiguration() async {
        let finished = expectation(description: "availability callback")
        let callback = StatusSpy { availability, capacity in
            XCTAssertEqual(availability, .missingEntitlement)
            XCTAssertGreaterThan(capacity, 0)
            finished.fulfill()
        }
        let backend = FoundationModelsBackend(mode: .privateCloudCompute)
        let operation = backend.status(callback: callback)
        await fulfillment(of: [finished], timeout: 2)
        operation.cancel()
        operation.cancel()
    }

    func testPccCountingDoesNotBypassMissingEntitlement() async {
        let finished = expectation(description: "failure callback")
        let callback = CountSpy { reason in
            XCTAssertEqual(reason, .authenticationFailed)
            finished.fulfill()
        }
        let operation = FoundationModelsBackend(mode: .privateCloudCompute)
            .countTokens(prompt: "synthetic input", callback: callback)
        await fulfillment(of: [finished], timeout: 2)
        operation.cancel()
    }

    func testFactoryClassifiesPccAsRemoteAndLocalAsOnDevice() {
        XCTAssertEqual(AppleProviders.privateCloudCompute(entitlementGranted: false).descriptor.location, .remote)
        XCTAssertEqual(AppleProviders.onDevice().descriptor.location, .onDevice)
    }

    func testUtf8EstimatesHandleMultibyteText() {
        XCTAssertEqual(estimatedInputTokens("abc"), 3)
        XCTAssertEqual(estimatedInputTokens("猫"), 3)
        XCTAssertEqual(estimatedInputTokens(""), 0)
    }

    func testUnknownErrorsFailClosedWithoutForwardingDiagnostics() {
        let failure = NSError(domain: "synthetic", code: 1, userInfo: [NSLocalizedDescriptionKey: "private input"])
        XCTAssertEqual(safeFailureReason(failure), .protocolViolation)
        XCTAssertEqual(safeFailureReason(URLError(.notConnectedToInternet)), .network)
    }

    func testUnavailableOnDeviceStatesPreserveReasonWithoutReadingCapacity() async throws {
        let states: [AppleAvailability] = [.notReady, .notEnabled, .unsupportedDevice]
        for availability in states {
            var reads = 0
            let result = try await onDeviceModelStatus(availability: { availability }, contextSize: {
                reads += 1
                return Int.max
            }, prepare: {
                XCTFail("Unavailable models must not be prepared")
                return NSObject()
            })
            XCTAssertEqual(result.availability, availability)
            XCTAssertGreaterThan(result.capacity, 0)
            XCTAssertEqual(reads, 0)
        }
    }

    func testAvailableModelWithUninitializedCapacityPreparesAndUsesActualMetadata() async throws {
        for initial in [0, -1] {
            var reads = 0
            var capacity = initial
            var preparations = 0
            let result = try await onDeviceModelStatus(availability: { .available }, contextSize: {
                reads += 1
                return capacity
            }, prepare: {
                preparations += 1
                capacity = 8_192
                return NSObject()
            })
            XCTAssertEqual(result.availability, .available)
            XCTAssertEqual(result.capacity, 8_192)
            XCTAssertEqual(preparations, 1)
            XCTAssertEqual(reads, 2)
        }
    }

    func testAvailableModelPreservesItsActualCapacity() async throws {
        for capacity in [1, 4_096, 8_192, Int(Int32.max)] {
            var reads = 0
            let result = try await onDeviceModelStatus(availability: { .available }, contextSize: {
                reads += 1
                return capacity
            }, prepare: {
                XCTFail("Initialized models must not be prepared")
                return NSObject()
            })
            XCTAssertEqual(result.availability, .available)
            XCTAssertEqual(result.capacity, Int32(capacity))
            XCTAssertEqual(reads, 1)
        }
    }

    func testAvailableCapacityAboveBridgeRangeStillFailsClosed() async {
        do {
            _ = try await onDeviceModelStatus(availability: { .available }, contextSize: {
                Int(Int32.max) + 1
            }, prepare: {
                XCTFail("Invalid capacity must fail before preparation")
                return NSObject()
            })
            XCTFail("Overflow must fail closed")
        } catch {
            XCTAssertEqual((error as? NativeFailure)?.reason, .protocolViolation)
        }
    }
}

private final class StatusSpy: NSObject, AppleStatusCallback {
    let received: (AppleAvailability, Int32) -> Void

    init(received: @escaping (AppleAvailability, Int32) -> Void) { self.received = received }

    func onStatus(availability: AppleAvailability, contextWindowTokens: Int32) {
        received(availability, contextWindowTokens)
    }

    func onFailure(reason: FailureReason) { XCTFail("Unexpected status failure: \(reason)") }
}

private final class CountSpy: NSObject, AppleTokenCountCallback {
    let failed: (FailureReason) -> Void

    init(failed: @escaping (FailureReason) -> Void) { self.failed = failed }

    func onCount(tokens: Int32, exact: Bool) { XCTFail("Unauthorized counting completed") }

    func onFailure(reason: FailureReason) { failed(reason) }
}
