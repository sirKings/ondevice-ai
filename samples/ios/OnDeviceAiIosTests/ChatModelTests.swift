import OnDeviceAI
@testable import OnDeviceAiIos
import XCTest

@MainActor
final class ChatModelTests: XCTestCase {
    func testBlankOrOversizedPromptNeverStartsARequest() {
        var starts = 0
        let model = ChatModel { _, _ in starts += 1; return TestOperation() }
        model.prompt = " \n "
        model.send()
        model.prompt = String(repeating: "a", count: 2_001)
        model.send()
        XCTAssertEqual(starts, 0)
        XCTAssertFalse(model.isRunning)
    }

    func testSendTrimsPromptAndPreventsOverlappingRequests() {
        var prompts: [String] = []
        let model = ChatModel { prompt, _ in prompts.append(prompt); return TestOperation() }
        model.prompt = "  Explain a comet. \n"
        model.send()
        model.send()
        XCTAssertEqual(prompts, ["Explain a comet."])
        XCTAssertTrue(model.isRunning)
        XCTAssertFalse(model.canSend)
    }

    func testCancellationWaitsForDrainBeforeAllowingAnotherRequest() {
        let operation = TestOperation()
        let model = ChatModel { _, _ in operation }
        model.prompt = "Explain a comet."
        model.send()
        model.stop()
        XCTAssertEqual(operation.cancellations, 1)
        XCTAssertEqual(model.status, "Stopping…")
        XCTAssertTrue(model.isRunning)
        XCTAssertFalse(model.canSend)
        model.onFinished(outcome: .cancelled)
        XCTAssertEqual(model.status, "Stopped")
        XCTAssertFalse(model.isRunning)
        XCTAssertTrue(model.canSend)
    }

    func testUnexpectedFailureUsesStaticNoticeAndReleasesRequest() {
        let model = ChatModel { _, _ in TestOperation() }
        model.prompt = "Explain a comet."
        model.send()
        model.onFinished(outcome: .failed)
        XCTAssertEqual(model.notice, "The request could not complete. Please try again.")
        XCTAssertTrue(model.canSend)
    }

    func testPartialOutputIsClearedWhenCancelledOrFailed() {
        let attempt = InferenceAttempt(
            requestId: "fixture", number: 1,
            provider: ProviderDescriptor(id: ProviderId(value: "fixture"), location: .onDevice)
        )
        for outcome in [AppleStreamOutcome.cancelled, .failed] {
            let model = ChatModel { _, _ in TestOperation() }
            model.prompt = "Explain a comet."
            model.send()
            model.onEvent(event: InferenceEventTextUpdated(attempt: attempt, text: "incomplete draft"))
            XCTAssertEqual(model.response, "incomplete draft")
            model.onFinished(outcome: outcome)
            XCTAssertEqual(model.response, "")
        }
    }

    func testProviderFailureNoticeDoesNotExposeProviderIdentifiers() {
        let error = InferenceFailureProvider(failure: ProviderFailure(
            providerId: ProviderId(value: "private-diagnostic-fixture"), reason: .protocolViolation
        ))
        XCTAssertEqual(ChatModel.message(for: error), "The request could not complete. Please try again.")
    }

    func testContextRejectionOffersShorterPromptWithoutDeviceDiagnosis() {
        let error = InferenceFailureNoEligibleProvider(rejections: [
            ProviderRejection(providerId: ProviderId(value: "fixture"), reason: .contextExceeded)
        ])
        XCTAssertEqual(ChatModel.message(for: error), "Try a shorter prompt so it fits the model's context window.")
    }

    func testNativeProviderIsDefaultAndFixturesRequireExplicitArguments() {
        XCTAssertEqual(SampleMode(arguments: []), .apple)
        XCTAssertEqual(SampleMode(arguments: ["--scripted"]), .scripted)
        XCTAssertEqual(SampleMode(arguments: ["--unavailable"]), .unavailable)
    }
}

private final class TestOperation: NSObject, AppleStreamOperation {
    private(set) var cancellations = 0
    func cancel() { cancellations += 1 }
}
