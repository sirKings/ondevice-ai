import XCTest

final class ChatUITests: XCTestCase {
    private var launchedApplication: XCUIApplication?

    override func setUpWithError() throws { continueAfterFailure = false }

    override func tearDown() {
        if let app = launchedApplication {
            if app.state != .notRunning { app.terminate() }
            XCTAssertTrue(app.wait(for: .notRunning, timeout: 15), "The owned sample process must stop before the next test")
        }
        launchedApplication = nil
        super.tearDown()
    }

    func testScriptedCompletionUsesGlobalSdkStream() {
        let app = launch(["--scripted"])
        XCTAssertTrue(app.staticTexts["provider-label"].label.contains("Scripted offline"))
        send("Explain a comet.", in: app)
        XCTAssertTrue(app.staticTexts["generation-status"].waitForExistence(timeout: 5))
        let complete = NSPredicate(format: "label == %@", "Complete")
        expectation(for: complete, evaluatedWith: app.staticTexts["generation-status"])
        waitForExpectations(timeout: 15)
        XCTAssertTrue(app.staticTexts["response-text"].label.contains("offline iOS example."))
        XCTAssertTrue(app.buttons["send-button"].isEnabled)
    }

    func testStopAllowsAnotherRequestOnlyAfterCancellationDrains() {
        let app = launch(["--scripted", "--scripted-slow"])
        send("Explain a comet.", in: app)
        app.buttons["stop-button"].tap()
        expectStatus("Stopped", in: app)
        XCTAssertTrue(app.buttons["send-button"].isEnabled)
        app.buttons["send-button"].tap()
        app.buttons["stop-button"].tap()
        expectStatus("Stopped", in: app)
    }

    func testLeavingForegroundCancelsGeneration() {
        let app = launch(["--scripted", "--scripted-slow"])
        send("Explain a comet.", in: app)
        XCUIDevice.shared.press(.home)
        app.activate()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 10))
        expectStatus("Stopped", in: app)
        XCTAssertTrue(app.buttons["send-button"].isEnabled)
    }

    func testUnavailableProviderShowsFailureWithoutScriptedFallback() {
        let app = launch(["--unavailable"])
        send("Explain a comet.", in: app)
        expectStatus("Could not complete", in: app)
        XCTAssertTrue(app.staticTexts["request-notice"].label.contains("Apple Intelligence is unavailable"))
        XCTAssertEqual(app.staticTexts["response-text"].label, "Your response will appear here.")
    }

    private func launch(_ arguments: [String]) -> XCUIApplication {
        let app = XCUIApplication()
        launchedApplication = app
        app.launchArguments = arguments
        app.launch()
        XCTAssertTrue(app.textViews["prompt-input"].waitForExistence(timeout: 10))
        return app
    }

    private func send(_ text: String, in app: XCUIApplication) {
        let prompt = app.textViews["prompt-input"]
        let editable = NSPredicate { _, _ in prompt.exists && prompt.isEnabled && prompt.isHittable }
        guard XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: editable, object: prompt)], timeout: 10) == .completed else {
            XCTFail("Prompt must be editable before acquiring keyboard focus")
            return
        }
        let focused = NSPredicate { _, _ in
            app.buttons["keyboard-done"].exists && app.keyboards.firstMatch.exists
        }
        var acquiredFocus = false
        let keyboardIntroduction = app.otherElements["UIContinuousPathIntroductionView"].buttons["Continue"]
        for _ in 0..<3 {
            prompt.tap()
            // Dismiss only iOS's first-use keyboard tutorial, as in the CMP tests.
            if keyboardIntroduction.waitForExistence(timeout: 2) { keyboardIntroduction.tap() }
            if XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: focused, object: app)], timeout: 5) == .completed {
                acquiredFocus = true
                break
            }
        }
        guard acquiredFocus else {
            XCTFail("Prompt must acquire keyboard focus before typing")
            return
        }
        prompt.typeText(text)
        XCTAssertEqual(prompt.value as? String, text)
        if app.buttons["keyboard-done"].exists { app.buttons["keyboard-done"].tap() }
        app.buttons["send-button"].tap()
    }

    private func expectStatus(_ value: String, in app: XCUIApplication) {
        expectation(for: NSPredicate(format: "label == %@", value), evaluatedWith: app.staticTexts["generation-status"])
        waitForExpectations(timeout: 10)
    }
}
