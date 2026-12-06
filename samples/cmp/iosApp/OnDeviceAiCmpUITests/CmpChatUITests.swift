import XCTest

final class CmpChatUITests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        super.setUp()
        continueAfterFailure = false
        app = XCUIApplication()
    }

    override func tearDown() {
        app.terminate()
        app = nil
        super.tearDown()
    }

    func testSharedComposeScreenCompletesAnExplicitScriptedResponse() {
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
        app.launchArguments = ["--sample-slow-stream"]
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
