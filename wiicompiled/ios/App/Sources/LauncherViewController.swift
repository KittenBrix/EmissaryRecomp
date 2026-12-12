import SwiftUI
import UIKit
import UniformTypeIdentifiers
import WebKit

/// Brawl Online's launcher, the desktop one's own UI (brawlonline.net launcher/, built with `npm run build:ios`
/// into this app's Resources/launcher by tools/ios/build.sh), in a WKWebView - the iOS twin of Android's
/// LauncherActivity.java. Unlike Android there is no separate native setup screen yet (docs/ios.md's disc-import
/// flow, Fat32Image/WiiDisc, is not ported): the launcher always loads, and its own quick-start screens (no disc,
/// no sign-in) are what a fresh install shows first.
final class LauncherViewController: UIViewController, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler,
                                     UIDocumentPickerDelegate {
    private var webView: WKWebView!
    private var bridge: LauncherBridge!
    /// So `showOpenDialog` (LauncherGame), which only has the bridge, can reach a view controller to present the
    /// document picker from - the iOS twin of Android's `bridge.activity()`.
    static weak var current: LauncherViewController?
    private var pendingPick: ((URL?) -> Void)?

    override func viewDidLoad() {
        super.viewDidLoad()
        LauncherViewController.current = self
        view.backgroundColor = .black

        let filesDir = LauncherPaths.filesDir()
        bridge = LauncherBridge(filesDir: filesDir)

        guard let bundleRoot = LauncherViewController.launcherBundleRoot() else {
            showMissingBundleNotice(message: "No launcher bundle.\nRun tools/ios/build.sh with -LauncherBundle pointing at\nbrawlonline.net launcher/release/ios.")
            return
        }

        let configuration = WKWebViewConfiguration()
        let schemeHandler = LauncherSchemeHandler(bridge: bridge, bundleRoot: bundleRoot)
        configuration.setURLSchemeHandler(schemeHandler, forURLScheme: LauncherSchemeHandler.scheme)
        configuration.userContentController.addUserScript(WKUserScript(
            source: LauncherSchemeHandler.bridgeScript(precomputedJSON: LauncherViewController.precomputedSyncAnswers(bridge).toJSON()),
            injectionTime: .atDocumentStart, forMainFrameOnly: true))
        // Debug-only: console.* -> NSLog, visible with `xcrun simctl spawn <udid> log stream` (no Safari Web
        // Inspector attach needed). Safe to drop once the launcher boots reliably; isInspectable covers it then.
        configuration.userContentController.add(self, name: "nativeConsole")
        configuration.userContentController.addUserScript(WKUserScript(source: """
        (function () {
          ['log', 'warn', 'error', 'info'].forEach(function (level) {
            var orig = console[level];
            console[level] = function () {
              try {
                window.webkit.messageHandlers.nativeConsole.postMessage(level + ': ' + Array.prototype.slice.call(arguments).map(String).join(' '));
              } catch (e) {}
              orig.apply(console, arguments);
            };
          });
          window.onerror = function (message, source, lineno, colno) {
            window.webkit.messageHandlers.nativeConsole.postMessage('onerror: ' + message + ' @ ' + source + ':' + lineno + ':' + colno);
          };
        })();
        """, injectionTime: .atDocumentStart, forMainFrameOnly: true))
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        configuration.mediaTypesRequiringUserActionForPlayback = []

        let webView = WKWebView(frame: view.bounds, configuration: configuration)
        webView.translatesAutoresizingMaskIntoConstraints = false
        webView.backgroundColor = .black
        webView.scrollView.bounces = false
        webView.navigationDelegate = self
        webView.uiDelegate = self
        if #available(iOS 16.4, *) { webView.isInspectable = true }  // Safari > Develop > Simulator (docs/ios.md)
        self.webView = webView
        bridge.webView = webView

        view.addSubview(webView)
        NSLayoutConstraint.activate([
            webView.topAnchor.constraint(equalTo: view.topAnchor),
            webView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            webView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            webView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
        ])

        let url = URL(string: "\(LauncherSchemeHandler.origin)/index.html")!
        webView.load(URLRequest(url: url))

        view.addSubview(dolphinSettingsButton)
        NSLayoutConstraint.activate([
            dolphinSettingsButton.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -16),
            dolphinSettingsButton.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -16),
        ])

        // Debug-only: lets `xcrun simctl launch <udid> net.brawlonline.emissary -AutoShowDolphinSettings` open
        // the sheet without a tap - the Simulator here has no Accessibility permission granted for XCUITest/
        // System Events to drive real touches, so this is the only way to screenshot it without a human.
        if ProcessInfo.processInfo.arguments.contains("-AutoShowDolphinSettings") {
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [weak self] in
                self?.presentDolphinSettings()
            }
        }
    }

    /// Opens DolphinSettingsView (docs/ios.md: config screens read/write through the bridge, not through
    /// Dolphin's own DolphinQt, which isn't built for iOS). A floating button over the launcher page rather than
    /// something the page itself can reach yet - there's no JS bridge call wired up for it.
    private lazy var dolphinSettingsButton: UIButton = {
        var config = UIButton.Configuration.filled()
        config.title = "Dolphin Settings"
        config.image = UIImage(systemName: "gearshape.fill")
        config.imagePadding = 6
        config.cornerStyle = .capsule
        let button = UIButton(configuration: config, primaryAction: UIAction { [weak self] _ in
            self?.presentDolphinSettings()
        })
        button.translatesAutoresizingMaskIntoConstraints = false
        button.accessibilityIdentifier = "DolphinSettingsButton"
        return button
    }()

    private func presentDolphinSettings() {
        let hosting = UIHostingController(rootView: DolphinSettingsView())
        present(hosting, animated: true)
    }

    /// The Brawl disc image picker (showOpenDialog, LauncherGame): open in place (not a copy - a disc image is
    /// multi-GB), so the URL back is security-scoped (DiscImport.run calls startAccessingSecurityScopedResource on
    /// it). Blocks the calling (bridge) thread until the player picks or backs out, as Android's pickFile does.
    func pickFile() -> URL? {
        let sem = DispatchSemaphore(value: 0)
        var result: URL?
        DispatchQueue.main.async { [weak self] in
            guard let self else { sem.signal(); return }
            self.pendingPick?(nil)  // a picker already open for an older request: it answered nothing, now never will
            let picker = UIDocumentPickerViewController(forOpeningContentTypes: [.data], asCopy: false)
            picker.delegate = self
            self.pendingPick = { url in result = url; sem.signal() }
            self.present(picker, animated: true)
        }
        sem.wait()
        return result
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        pendingPick?(urls.first)
        pendingPick = nil
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) {
        pendingPick?(nil)
        pendingPick = nil
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.name == "nativeConsole" else { return }
        NSLog("[page] %@", String(describing: message.body))
    }

    /// `sendSync`'s real bridge (LauncherSchemeHandler.bridgeScript's doc comment): `window.prompt` is the one
    /// call that genuinely blocks the page's JS until this answers, so a `sendSync` request rides inside one,
    /// tagged with a prefix the page itself never sends - no dialog ever shows, this just answers immediately.
    func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?,
                 initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (String?) -> Void) {
        guard prompt.hasPrefix(LauncherSchemeHandler.syncPromptPrefix) else {
            completionHandler(nil)  // a real window.prompt from the page: there is no UI for it, so behave as cancelled
            return
        }
        let requestJSON = String(prompt.dropFirst(LauncherSchemeHandler.syncPromptPrefix.count))
        let request = (try? JSONValue.parse(requestJSON)) ?? .object([:])
        let name = request.optString("name")
        let payload = request["payload"] ?? .null
        let resultJSON = (try? bridge.dispatch(name, payload).toJSON()) ?? "null"
        completionHandler(resultJSON)
    }

    /// Links out of the launcher open in Safari, as the desktop's open in the system's (LauncherActivity.java).
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url else { decisionHandler(.allow); return }
        if url.scheme == LauncherSchemeHandler.scheme {
            decisionHandler(.allow)
            return
        }
        if navigationAction.navigationType == .linkActivated {
            UIApplication.shared.open(url)
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }

    /// Every `ipcRenderer.sendSync` name the launcher's startup path actually calls (launcher/src/mobile: entry.ts,
    /// main/preload.ts, game_settings.ts, game.ts, highlights.ts, settings/api.ts) - each a synchronous, cheap
    /// Swift call, so these can be computed once up front and handed to the page as a JS literal (see
    /// `LauncherSchemeHandler.bridgeScript`'s doc comment for why `sendSync` cannot be a live call on iOS).
    private static func precomputedSyncAnswers(_ bridge: LauncherBridge) -> JSONValue {
        var answers: [String: JSONValue] = [:]
        for name in ["getAppBootstrapSync", "getAppSettingsSync", "takeLegacyLocalStorage", "android:paths", "android:gameRunning"] {
            answers[name] = (try? bridge.dispatch(name, .null)) ?? .null
        }
        return .object(answers)
    }

    private static func launcherBundleRoot() -> URL? {
        guard let resourceURL = Bundle.main.resourceURL else { return nil }
        let root = resourceURL.appendingPathComponent("launcher")
        return FileManager.default.fileExists(atPath: root.appendingPathComponent("index.html").path) ? root : nil
    }

    private func showMissingBundleNotice(message: String) {
        let label = UILabel()
        label.text = message
        label.textColor = .white
        label.textAlignment = .center
        label.numberOfLines = 0
        label.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(label)
        NSLayoutConstraint.activate([
            label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            label.centerYAnchor.constraint(equalTo: view.centerYAnchor),
            label.leadingAnchor.constraint(greaterThanOrEqualTo: view.leadingAnchor, constant: 24),
            label.trailingAnchor.constraint(lessThanOrEqualTo: view.trailingAnchor, constant: -24),
        ])
    }
}
