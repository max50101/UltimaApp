import XCTest

@MainActor
final class UltimaTests: XCTestCase {
    let app = XCUIApplication()

    private func capture(_ name: String, fullScreen: Bool = false) {
        let shot = XCTAttachment(screenshot: fullScreen ? XCUIScreen.main.screenshot() : app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    func testAccountIDForm() throws {
        continueAfterFailure = false
        app.launch()
        app.buttons["Pair device"].tap()
        if app.buttons["Check identity"].waitForExistence(timeout: 1) { throw XCTSkip("Already enrolled") }
        app.buttons["Use Account ID"].tap()
        let number = app.textFields["Nine-digit Account ID"]
        XCTAssertTrue(number.waitForExistence(timeout: 4))
        XCTAssertFalse(app.buttons["Join my account"].isEnabled)
        number.tap()
        number.typeText("012345678")
        let server = app.textFields["HTTPS server address"]
        server.tap()
        server.typeText("https://example.com")
        XCTAssertTrue(app.buttons["Join my account"].isEnabled)
        app.buttons["Cancel"].tap()
    }

    func testListedComputer() throws {
        continueAfterFailure = false
        app.launch()
        let verify = app.buttons.matching(identifier: "verifyComputer").firstMatch
        guard verify.waitForExistence(timeout: 12) else { throw XCTSkip("No unverified computer") }
        verify.tap()
        XCTAssertTrue(app.buttons["Compare numbers"].waitForExistence(timeout: 4))
        app.buttons["Cancel"].tap()
        XCTAssertTrue(app.buttons.matching(identifier: "verifiedDevice").firstMatch.waitForExistence(timeout: 12))
    }

    func testPairingReview() throws {
        continueAfterFailure = false
        app.launch()
        app.buttons["Pair device"].tap()
        let input = app.secureTextFields.firstMatch
        if app.buttons["Check identity"].waitForExistence(timeout: 1) {
            throw XCTSkip("This simulator is already enrolled")
        }
        XCTAssertTrue(input.waitForExistence(timeout: 5))
        input.tap()
        input.typeText("invalid")
        app.buttons["Review link"].tap()
        XCTAssertTrue(app.staticTexts["Invalid link. Copy a new Ultima link from your computer."].exists)
        XCTAssertFalse(app.buttons["Join or check approval"].exists)
    }

    func testResume() {
        continueAfterFailure = false
        app.launch()
        capture("Home")
        app.buttons["Workstation"].tap()
        XCTAssertTrue(app.buttons["shell"].waitForExistence(timeout: 5))
        capture("Remote")
        app.buttons["shell"].tap()
        XCTAssertTrue(app.textFields.firstMatch.waitForExistence(timeout: 5))
        XCTAssertTrue(app.navigationBars["UltimaApp"].buttons.firstMatch.isHittable)
        capture("Terminal")
        let input = app.textFields.firstMatch
        input.tap()
        input.typeText("sample")
        if app.keyboards.firstMatch.exists {
            XCTAssertLessThanOrEqual(app.buttons["Esc"].frame.maxY, app.keyboards.firstMatch.frame.minY + 1)
        }
        app.buttons["Send demo input"].tap()
        app.navigationBars.buttons.firstMatch.tap()
        app.tabBars.buttons["Home"].tap()
        app.buttons["resume"].tap()
        XCTAssertTrue(app.staticTexts["$ sample"].exists)
        app.navigationBars.buttons.firstMatch.tap()
        app.buttons["MacBook Air"].tap()
        app.buttons["shell"].tap()
        XCTAssertFalse(app.staticTexts["$ sample"].exists)
    }

    func testShares() {
        continueAfterFailure = false
        app.launch()
        app.tabBars.buttons["Remote"].tap()
        app.buttons["Demo controls"].tap()
        app.buttons["Withdraw Telegram"].tap()
        XCTAssertFalse(app.staticTexts["Shared apps"].exists)
        XCTAssertTrue(app.staticTexts["Pixel 8"].exists)
        XCTAssertTrue(app.staticTexts["Pixel 9"].exists)
        app.buttons["Demo controls"].tap()
        app.buttons["Share Telegram"].tap()
        XCTAssertTrue(app.staticTexts["Telegram"].exists)
    }

    func testOfflineAndEmpty() {
        continueAfterFailure = false
        app.launch()
        app.buttons["Workstation"].tap()
        app.buttons["Demo controls"].tap()
        app.buttons["Take Workstation offline"].tap()
        XCTAssertTrue(app.staticTexts["Computer offline"].waitForExistence(timeout: 4))
        XCTAssertFalse(app.buttons["shell"].exists)
        app.buttons["Demo controls"].tap()
        app.buttons["Hide devices"].tap()
        XCTAssertTrue(app.staticTexts["No devices"].exists)
        app.tabBars.buttons["Home"].tap()
        XCTAssertFalse(app.buttons["resume"].exists)
        app.buttons["Demo controls"].tap()
        app.buttons["Restore devices"].tap()
        XCTAssertTrue(app.buttons["MacBook Air"].exists)
    }

    func testLargeTextLandscape() {
        continueAfterFailure = false
        app.launchArguments = ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityL"]
        app.launch()
        defer { XCUIDevice.shared.orientation = .portrait }
        XCUIDevice.shared.orientation = .landscapeLeft
        XCTAssertTrue(app.buttons["resume"].waitForExistence(timeout: 5))
        capture("Landscape", fullScreen: true)
        app.buttons["resume"].tap()
        XCTAssertTrue(app.buttons["resume"].waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.buttons["Send demo input"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.textFields.firstMatch.isHittable)
        capture("Large terminal", fullScreen: true)
    }
}
