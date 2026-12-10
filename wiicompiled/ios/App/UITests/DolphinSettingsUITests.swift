import XCTest

/// Not a real regression test - a throwaway harness to drive the Dolphin settings screen on the Simulator and
/// capture screenshots for review while iterating, without a human tapping the screen each time. Delete once a
/// real UI testing strategy is in place (or keep and expand it into one).
///
/// Needs the host Mac to have granted Accessibility permission to Xcode's testmanagerd/Simulator automation
/// helper (System Settings > Privacy & Security > Accessibility) - without it this fails with
/// `kAXErrorServerNotFound` while querying the accessibility hierarchy, and the app never visibly comes to the
/// foreground over SpringBoard in a `simctl io screenshot` either, even though the process is genuinely running.
final class DolphinSettingsUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testOpenDolphinSettings() throws {
        let app = XCUIApplication()
        app.launch()
        Thread.sleep(forTimeInterval: 3)  // let an external `simctl io screenshot` catch the launcher page

        let settingsButton = app.buttons["DolphinSettingsButton"]
        XCTAssertTrue(settingsButton.waitForExistence(timeout: 10), "Dolphin Settings button never appeared")
        settingsButton.tap()

        let navTitle = app.navigationBars["Dolphin Settings"]
        XCTAssertTrue(navTitle.waitForExistence(timeout: 5), "Dolphin Settings sheet never appeared")
        Thread.sleep(forTimeInterval: 3)  // catch the settings sheet right after it opens

        // Flip every toggle once, to prove each one actually reaches the bridge (crash or hang here would fail
        // the test).
        for label in ["Enable Cheats", "Dual Core", "Show FPS", "VSync"] {
            let toggle = app.switches[label]
            XCTAssertTrue(toggle.exists, "Missing toggle: \(label)")
            toggle.tap()
        }
        Thread.sleep(forTimeInterval: 3)  // catch the toggled state

        app.navigationBars["Dolphin Settings"].buttons["Done"].tap()
        Thread.sleep(forTimeInterval: 3)  // catch the dismissed state
    }
}
