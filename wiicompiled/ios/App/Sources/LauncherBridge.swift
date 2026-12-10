import Foundation
import WebKit

/// The launcher's main process on iOS (brawlonline.net launcher/docs/ios.md), the iOS twin of Android's
/// LauncherBridge.java: what the page's preload asks through `IOSLauncherBridge`
/// (launcher/src/mobile/electron_shim.ts). IPC main endpoints (launcher/src/utils/ipc.ts) are handlers keyed by
/// name, each answering the endpoint's result; an endpoint with no handler is rejected and logged, so the ones a
/// screen needs show up as it is used. Endpoint names stay "android:*" - the same handler contract serves both
/// platforms, so the launcher's TypeScript needed no renaming (docs/ios.md).
final class LauncherBridge {
    typealias Handler = (JSONValue) throws -> JSONValue

    private var handlers: [String: Handler] = [:]
    private(set) var settings: LauncherSettings
    weak var webView: WKWebView?
    private let unhandledLog: URL

    init(filesDir: URL) {
        settings = LauncherSettings(file: filesDir.appendingPathComponent("launcher-settings.json"))
        unhandledLog = filesDir.appendingPathComponent("launcher-unhandled.txt")
        LauncherEndpoints.register(self)
    }

    func handle(_ name: String, _ handler: @escaping Handler) {
        handlers[name] = handler
    }

    /// A request from the page (the JS shim's `invoke`/`sendSync`/`send`): the endpoint's result, or throws.
    func dispatch(_ name: String, _ payload: JSONValue) throws -> JSONValue {
        guard let handler = handlers[name] else {
            logUnhandled(name, payload)
            throw LauncherBridgeError.notAvailable(name)
        }
        return try handler(payload)
    }

    /// A main-to-renderer event (Electron's webContents.send): `window.__androidBridge.emit`/`__appBridge.emit`
    /// (electron_shim.ts aliases both names to the same object).
    func emit(_ name: String, _ payload: JSONValue) {
        let json = (try? JSONSerialization.data(withJSONObject: payload.jsonObject, options: [])) ?? Data("null".utf8)
        let payloadJson = String(data: json, encoding: .utf8) ?? "null"
        let script = "window.__androidBridge&&window.__androidBridge.emit(\(LauncherBridge.jsString(name)),\(LauncherBridge.jsString(payloadJson)))"
        DispatchQueue.main.async { [weak webView] in
            webView?.evaluateJavaScript(script, completionHandler: nil)
        }
    }

    static func jsString(_ s: String) -> String {
        let data = try? JSONSerialization.data(withJSONObject: [s])
        let encoded = data.flatMap { String(data: $0, encoding: .utf8) } ?? "[\"\"]"
        return String(encoded.dropFirst().dropLast())
    }

    private func logUnhandled(_ name: String, _ payload: JSONValue) {
        NSLog("[BrawlOnlineLauncher] UNHANDLED %@", name)
        guard let line = (name + "\n").data(using: .utf8) else { return }
        if let handle = try? FileHandle(forWritingTo: unhandledLog) {
            defer { try? handle.close() }
            handle.seekToEndOfFile()
            handle.write(line)
        } else {
            try? line.write(to: unhandledLog)
        }
    }
}

enum LauncherBridgeError: Error, CustomStringConvertible {
    case notAvailable(String)
    case failed(String, String)  // code, message - launcher/src/mobile/modules/fs.ts reads `err.code`

    var description: String {
        switch self {
        case .notAvailable(let name): return "Not available on iOS yet (\(name))"
        case .failed(_, let message): return message
        }
    }
}
