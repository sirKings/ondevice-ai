import XCTest

final class CmpChatUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
        app = XCUIApplication()
    }

    override func tearDown() {
        if let app, app.state != .notRunning {
            app.terminate()
            XCTAssertTrue(app.wait(for: .notRunning, timeout: 15), "CMP application did not finish termination")
        }
        app = nil
        super.tearDown()
    }

    func testSharedComposeScreenCompletesAnExplicitScriptedResponse() {
        app.launchArguments = ["--sample-scripted"]
        app.launch()
        enterPrompt("Show the shared example.")
        element("cmp_send").tap()
        let reply = element("cmp_reply")
        XCTAssertTrue(reply.waitForExistence(timeout: 20))
        let text = app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "This is a scripted response shared by Android and iOS.")).firstMatch
        XCTAssertTrue(text.waitForExistence(timeout: 5))
        XCTAssertFalse(element("cmp_stop").isEnabled)
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = "Compose Multiplatform completed response"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testStopDiscardsThePreviewAndAllowsAnotherMessage() {
        app.launchArguments = ["--sample-scripted", "--sample-slow-stream"]
        app.launch()
        enterPrompt("Stop while streaming.")
        element("cmp_send").tap()
        XCTAssertTrue(element("cmp_preview").waitForExistence(timeout: 10))
        XCTAssertTrue(element("cmp_stop").isEnabled)
        element("cmp_stop").tap()
        let stopped = element("cmp_notice")
        XCTAssertTrue(stopped.waitForExistence(timeout: 10))
        XCTAssertEqual(stopped.label, "Stopped. Partial text was discarded.")
        XCTAssertFalse(element("cmp_preview").exists)
        XCTAssertFalse(element("cmp_reply").exists)
        XCTAssertTrue(element("cmp_prompt").isEnabled)
    }

    func testDefaultIosAppUsesTheGradleLinkedAppleBackend() {
        app.launch()
        XCTAssertTrue(app.staticTexts["Apple on-device model"].waitForExistence(timeout: 20))
        let status = element("cmp_provider_status")
        XCTAssertTrue(status.waitForExistence(timeout: 10))
        let completed = NSPredicate(format: "label == %@ OR label BEGINSWITH %@", "Apple model ready.", "Apple model unavailable.")
        expectation(for: completed, evaluatedWith: status)
        waitForExpectations(timeout: 15)
        XCTAssertFalse(app.staticTexts["Scripted offline demo"].exists)
    }

    func testNativeAppleGenerationWhenModelIsAvailable() throws {
        app.launch()
        let status = element("cmp_provider_status")
        XCTAssertTrue(status.waitForExistence(timeout: 20))
        let checked = NSPredicate(format: "label == %@ OR label BEGINSWITH %@", "Apple model ready.", "Apple model unavailable.")
        expectation(for: checked, evaluatedWith: status)
        waitForExpectations(timeout: 15)
        guard status.label == "Apple model ready." else {
            throw XCTSkip("Apple's native model is unavailable in this simulator environment")
        }
        enterPrompt("Name one colour in one short sentence.")
        element("cmp_send").tap()
        XCTAssertTrue(element("cmp_reply").waitForExistence(timeout: 90))
        XCTAssertEqual(element("cmp_notice").label, "On-device response complete.")
        XCTAssertFalse(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "This is a scripted response shared by Android and iOS.")).firstMatch.exists)
    }

    private func enterPrompt(_ text: String) {
        let prompt = element("cmp_prompt")
        XCTAssertTrue(prompt.waitForExistence(timeout: 20))
        prompt.tap()
        dismissKeyboardIntroductionIfPresent()
        prompt.typeText(text)
        dismissKeyboardIntroductionIfPresent()
        XCTAssertTrue((prompt.value as? String)?.contains(text) == true)
    }

    private func dismissKeyboardIntroductionIfPresent() {
        // A fresh simulator can show iOS's visible QuickPath tutorial over the app.
        let introduction = app.otherElements["UIContinuousPathIntroductionView"]
        let continueButton = introduction.buttons["Continue"]
        if continueButton.waitForExistence(timeout: 2) { continueButton.tap() }
    }

    private func element(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }
}
