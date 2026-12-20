import XCTest

/// A reusable driver to tap a labeled element in the launcher's UI (native UIKit/SwiftUI, or inside its
/// WKWebView) without a human touching the screen. Not a pass/fail regression test - it fails only to report
/// "didn't find it"; the useful result is the attached accessibility-tree dump and screenshot. Edit `kLabel` (and
/// rerun `testTap`) to drive a different control: a real device's test process does not inherit this host's
/// shell environment the way the app-under-test's own `launchEnvironment` would, so there is no env var to pass
/// instead. `print()` output is not reliably captured from a real device's test process - attach text/images to
/// the test record instead (`add(_:)`), retrievable afterward with `xcresulttool export`.
final class LauncherTapUITests: XCTestCase {
    /// A chain of labels to tap in sequence, in one app launch (state does not persist across launches, since
    /// setUp terminates the app each run). Edit this to drive a different flow.
    static let kLabelChain = ["Launch Project+", "Confirm code"]
    static let kSettleSeconds: TimeInterval = 15
    static let kFindTimeout: TimeInterval = 20

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    private func attachTree(_ app: XCUIApplication, name: String) {
        let attachment = XCTAttachment(string: app.debugDescription)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    private func attachScreenshot(_ app: XCUIApplication, name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    func testTap() throws {
        let app = XCUIApplication()
        app.launch()

        for label in Self.kLabelChain {
            let candidates: [XCUIElement] = [
                app.buttons[label], app.staticTexts[label], app.links[label], app.otherElements[label],
                app.cells[label],
            ]
            var target: XCUIElement?
            for c in candidates where c.waitForExistence(timeout: Self.kFindTimeout) {
                target = c
                break
            }
            guard let target else {
                attachTree(app, name: "tree-not-found-\(label)")
                attachScreenshot(app, name: "screenshot-not-found-\(label)")
                XCTFail("No element labeled '\(label)' appeared within \(Int(Self.kFindTimeout))s")
                return
            }
            // The connect-code field is pre-filled from the display name ("KITT"), which is very likely already
            // taken by another player (a 409 "already taken" conflict just reused it) - type something unique
            // first so "Confirm code" actually has a chance of succeeding.
            if label == "Confirm code" {
                let field = app.textFields.firstMatch
                if field.waitForExistence(timeout: 5) {
                    // A plain tap+delete-keys leaves the cursor position (hence what gets deleted) undefined in a
                    // WKWebView-hosted input; a long press to bring up Select All, then typing over the selection,
                    // reliably replaces the whole field regardless of cursor position.
                    field.press(forDuration: 1.2)
                    let selectAll = app.menuItems["Select All"]
                    if selectAll.waitForExistence(timeout: 2) { selectAll.tap() }
                    let letters = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
                    let unique = String((0..<4).map { _ in letters.randomElement()! })
                    field.typeText(unique)
                }
            }
            attachScreenshot(app, name: "before-tap-\(label)")
            target.tap()
            Thread.sleep(forTimeInterval: Self.kSettleSeconds)
            attachTree(app, name: "tree-after-tap-\(label)")
            attachScreenshot(app, name: "after-tap-\(label)")
        }
    }

    /// Dumps the accessibility tree (every visible element's type/label/value): run this first, before guessing
    /// at `kLabel`, since WKWebView content may expose different text than what's visible, or none at all.
    func testDumpTree() throws {
        let app = XCUIApplication()
        app.launch()
        Thread.sleep(forTimeInterval: 6)  // let the WKWebView finish loading and rendering
        attachTree(app, name: "tree")
        attachScreenshot(app, name: "screenshot")
    }

    

    private func shot(_ app: XCUIApplication, _ name: String) {
        let a = XCTAttachment(screenshot: app.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    private func tree(_ app: XCUIApplication, _ name: String) {
        let a = XCTAttachment(string: app.debugDescription)
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    /// Taps the first element whose label contains `text`.
    @discardableResult
    private func tapLabel(_ app: XCUIApplication, _ text: String, timeout: TimeInterval = 30) -> Bool {
        let p = NSPredicate(format: "label CONTAINS[c] %@", text)
        let el = app.descendants(matching: .any).matching(p).firstMatch
        guard el.waitForExistence(timeout: timeout) else { return false }
        el.tap()
        return true
    }

    /// Step 1: what the launcher offers, and a game started from it.
    func testStartGame() throws {
        let app = XCUIApplication()
        app.launch()
        Thread.sleep(forTimeInterval: 8)
        shot(app, "01-launcher")
        tree(app, "01-tree")
        if !tapLabel(app, "unranked") { XCTFail("no unranked button"); return }
        Thread.sleep(forTimeInterval: 45)
        shot(app, "02-in-game")
        tree(app, "02-tree")
    }
}