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
