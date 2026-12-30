import XCTest

final class PairingUITests: XCTestCase {
    @MainActor
    func testCanDismissThePairingScannerOnTheSimulator() {
        let app = launch(language: "en")
        XCTAssertTrue(app.staticTexts["Link a phone or modem"].waitForExistence(timeout: 10))
        app.buttons["Scan QR Code"].tap()
        XCTAssertTrue(app.navigationBars["Scan QR Code"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Camera Unavailable"].exists)
        app.buttons["Cancel"].tap()
        XCTAssertTrue(app.buttons["Scan QR Code"].waitForExistence(timeout: 5))
        XCTAssertFalse(app.navigationBars["Scan QR Code"].exists)
    }

    @MainActor
    func testPairingScreenSupportsPersianAtAnAccessibilityTextSize() {
        let app = launch(language: "fa", accessibilityText: true)
        let caption = app.staticTexts["اتصال به گوشی یا مودم"]
        XCTAssertTrue(caption.waitForExistence(timeout: 10))
        let scan = app.buttons["اسکن کد QR"]
        XCTAssertTrue(scan.isHittable)
        scan.tap()
        XCTAssertTrue(app.buttons["لغو"].waitForExistence(timeout: 5))
        app.buttons["لغو"].tap()
        XCTAssertTrue(scan.waitForExistence(timeout: 5))
    }

    @MainActor
    private func launch(language: String, accessibilityText: Bool = false) -> XCUIApplication {
        let app = XCUIApplication()
        continueAfterFailure = false
        app.launchArguments = ["--ui-testing-offline", "-ezcall.language", language, "-ezcall.minimumSupportedBuild", "0"]
        if accessibilityText {
            app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"]
        }
        app.launch()
        return app
    }
}

final class SettingsPreviewTests: XCTestCase {
    @MainActor
    func testStoreScreenshots() {
        let app = launch(seed: true, store: true)
        for tab in ["Calls", "Messages", "Contacts"] {
            if tab != "Calls" {
                let button = app.buttons[tab].firstMatch
                guard button.waitForExistence(timeout: 5), button.isHittable else { continue }
                button.tap()
            }
            XCTAssertTrue(app.navigationBars[tab].waitForExistence(timeout: 10))
            let contact = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "Maya Chen")).firstMatch
            XCTAssertTrue(contact.waitForExistence(timeout: 5))
            capture("Store-\(tab)", in: app)
        }
    }

    @MainActor
    func testKeepDataInRegularTabsAfterRelaunch() {
        continueAfterFailure = false
        let app = launch(seed: true)
        verifyTabs(in: app)
        openSettings(in: app)
        capture("Settings-light", in: app)
        app.buttons["settings.android"].tap()
        XCTAssertTrue(app.navigationBars["Android"].waitForExistence(timeout: 5))
        capture("Android-settings", in: app)
        let forget = app.buttons["Forget Android"]
        revealSetting(forget, in: app)
        forget.tap()
        XCTAssertTrue(app.buttons["Forget and Keep Data"].waitForExistence(timeout: 5))
        app.buttons["Forget and Keep Data"].tap()

        verifyTabs(in: app)
        app.terminate()
        let relaunched = launch(seed: false)
        verifyTabs(in: relaunched)
        openSettings(in: relaunched)
        capture("Settings-after-keep", in: relaunched)
        relaunched.buttons["settings.android"].tap()
        XCTAssertTrue(relaunched.buttons["Scan QR Code"].waitForExistence(timeout: 5))
        XCTAssertFalse(relaunched.buttons["Saved Data"].exists)
    }

    @MainActor
    func testSettingsDarkModeAndPersianDynamicType() {
        continueAfterFailure = false
        let dark = launch(seed: true, appearance: "Dark")
        openSettings(in: dark)
        capture("Settings-dark", in: dark)
        dark.terminate()

        let persian = launch(seed: true, language: "fa", accessibilityText: true)
        let button = persian.buttons["تنظیمات"].firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 10))
        button.tap()
        XCTAssertTrue(persian.navigationBars["تنظیمات"].waitForExistence(timeout: 10))
        revealSetting(persian.buttons["settings.android"], in: persian)
        capture("Settings-persian-accessibility", in: persian)
    }

    // Form creates rows lazily. Check actual accessibility on compact simulators
    // and at larger text sizes, including actions farther down the screen.
    @MainActor
    private func revealSetting(_ button: XCUIElement, in app: XCUIApplication) {
        for _ in 0..<5 {
            if button.exists && button.isHittable { return }
            app.swipeUp()
        }
        XCTAssertTrue(button.waitForExistence(timeout: 5))
        XCTAssertTrue(button.isHittable)
    }

    @MainActor
    private func verifyTabs(in app: XCUIApplication) {
        let calls = app.navigationBars["Calls"]
        XCTAssertTrue(calls.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Dana Example"].exists)
        let contacts = app.tabBars.buttons["Contacts"]
        XCTAssertTrue(contacts.waitForExistence(timeout: 5))
        contacts.tap()
        XCTAssertTrue(app.navigationBars["Contacts"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["Dana Example"].exists)
        let messages = app.tabBars.buttons["Messages"]
        XCTAssertTrue(messages.isHittable)
        if #available(iOS 26, *) {
            XCTAssertGreaterThan(messages.frame.midX, app.tabBars.buttons["Search"].frame.midX)
        }
        messages.tap()
        XCTAssertTrue(app.navigationBars["Messages"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "A retained message")).firstMatch.exists)
        let search = app.textFields["Search messages"]
        XCTAssertTrue(search.isHittable)
        if #available(iOS 26, *) {
            let back = app.buttons["Back to Calls"]
            XCTAssertTrue(back.isHittable)
            XCTAssertGreaterThan(search.frame.midY, app.frame.height * 0.6)
            XCTAssertGreaterThan(back.frame.midX, search.frame.maxX)
            back.tap()
        } else {
            XCTAssertTrue(messages.isSelected)
            contacts.tap()
        }
        XCTAssertTrue(app.navigationBars["Contacts"].waitForExistence(timeout: 5))
        app.tabBars.buttons["Calls"].tap()
        XCTAssertTrue(calls.waitForExistence(timeout: 5))
    }

    @MainActor
    private func openSettings(in app: XCUIApplication) {
        let button = app.buttons["Settings"].firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 10))
        button.tap()
        XCTAssertTrue(app.navigationBars["Settings"].waitForExistence(timeout: 5))
    }

    @MainActor
    private func launch(seed: Bool, store: Bool = false, language: String = "en", appearance: String = "Light",
                        accessibilityText: Bool = false) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments = ["--ui-testing-offline", "-ezcall.language", language,
                               "-ezcall.appearance", appearance, "-ezcall.minimumSupportedBuild", "0",
                               "-setupComplete", "YES"]
        if store { app.launchArguments.append("--store-screenshots") }
        if seed { app.launchArguments.append("--ui-testing-seed-keep-data") }
        if accessibilityText {
            app.launchArguments += ["-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL"]
        }
        app.launch()
        return app
    }

    @MainActor
    private func capture(_ name: String, in app: XCUIApplication) {
        let screenshot = XCTAttachment(screenshot: app.screenshot())
        screenshot.name = name
        screenshot.lifetime = .keepAlways
        add(screenshot)
    }
}
