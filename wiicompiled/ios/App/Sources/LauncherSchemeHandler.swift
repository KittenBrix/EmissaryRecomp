import Foundation
import WebKit

/// Serves the launcher's web bundle (brawlonline.net launcher/, `npm run build:ios`, copied into this app's bundle
/// at Resources/launcher/ by tools/ios/build.sh) to the WKWebView over a custom scheme, and answers the page's
/// bridge calls (launcher/src/mobile/electron_shim.ts's `IOSLauncherBridge`) under the same scheme at /__bridge/*.
///
/// `invoke`/`send`/`shell` are ordinary (async) requests. `sendSync` would need real synchronous semantics (the
/// page's preload calls `ipcRenderer.sendSync` at startup and blocks on the answer, same as Android's
/// `@JavascriptInterface` does) - a synchronous XHR against a WKURLSchemeHandler scheme looked like the standard
/// hybrid-WebView trick for that, but WebKit actually refuses it outright (logged as
/// `WebLoaderStrategy::loadResourceSynchronously: failed calling tryLoadingSynchronouslyUsingURLSchemeHandler`).
/// See `bridgeScript`'s doc comment for how `sendSync` is actually answered (precomputed values, not a live call).
final class LauncherSchemeHandler: NSObject, WKURLSchemeHandler {
    static let scheme = "brawlonline"
    static let origin = "\(scheme)://launcher"

    private let bridge: LauncherBridge
    private let bundleRoot: URL

    init(bridge: LauncherBridge, bundleRoot: URL) {
        self.bridge = bridge
        self.bundleRoot = bundleRoot
    }

    func webView(_ webView: WKWebView, start task: WKURLSchemeTask) {
        guard let url = task.request.url else { task.didFailWithError(URLError(.badURL)); return }
        let path = url.path
        if path.hasPrefix("/__bridge/") {
            handleBridge(task: task, name: String(path.dropFirst("/__bridge/".count)))
            return
        }
        serveAsset(task: task, path: path)
    }

    func webView(_ webView: WKWebView, stop task: WKURLSchemeTask) {
        // Bridge calls answer synchronously below; nothing to cancel for asset reads.
    }

    // MARK: - Bridge calls (electron_shim.ts's native()/invoke/send/sendSync/shell, routed here by BRIDGE_SCRIPT)

    private func handleBridge(task: WKURLSchemeTask, name: String) {
        let body = task.request.httpBody ?? readBody(task.request)
        let payload = (try? JSONValue.parse(String(data: body ?? Data(), encoding: .utf8) ?? "{}")) ?? .object([:])
        let endpoint = payload.optString("name")
        let args = payload["payload"] ?? .null

        switch name {
        case "invoke", "sendSync":
            DispatchQueue.global(qos: .userInitiated).async { [bridge] in
                let resultJSON: String
                do {
                    let result = try bridge.dispatch(endpoint, args)
                    resultJSON = JSONValue.object(["ok": .bool(true), "result": result]).toJSON()
                } catch {
                    resultJSON = JSONValue.object(["ok": .bool(false), "error": .string(String(describing: error))]).toJSON()
                }
                self.respond(task, json: resultJSON)
            }
        case "send":
            DispatchQueue.global(qos: .utility).async { [bridge] in _ = try? bridge.dispatch(endpoint, args) }
            respond(task, json: "{\"ok\":true}")
        case "shell":
            handleShell(endpoint: payload.optString("action"), argument: payload.optString("argument"))
            respond(task, json: "{\"ok\":true}")
        default:
            respond(task, json: "{\"ok\":false,\"error\":\"unknown bridge call\"}")
        }
    }

    private func handleShell(endpoint action: String, argument: String) {
        DispatchQueue.main.async {
            switch action {
            case "openExternal":
                if let url = URL(string: argument) { UIApplication.shared.open(url) }
            case "openPath", "showItemInFolder":
                // The Files app at the app's own folder (docs/ios.md's shareddocuments:// URL), like Android's
                // AppFilesProvider; a specific file/folder path is not addressable the same way as Android's intent.
                if let url = URL(string: "shareddocuments://\(argument)") ?? URL(string: "shareddocuments://") {
                    UIApplication.shared.open(url)
                }
            default:
                break
            }
        }
    }

    private func readBody(_ request: URLRequest) -> Data? {
        guard let stream = request.httpBodyStream else { return nil }
        stream.open()
        defer { stream.close() }
        var data = Data()
        let bufferSize = 4096
        var buffer = [UInt8](repeating: 0, count: bufferSize)
        while stream.hasBytesAvailable {
            let read = stream.read(&buffer, maxLength: bufferSize)
            if read <= 0 { break }
            data.append(buffer, count: read)
        }
        return data
    }

    private func respond(_ task: WKURLSchemeTask, json: String) {
        let data = Data(json.utf8)
        // An HTTPURLResponse, not a plain URLResponse: fetch()'s `response.ok`/`status` (i18next-http-backend,
        // the page's own fetch calls) read `status` off the Fetch Response; a non-HTTP URLResponse synthesizes
        // that as 0/opaque, which libraries checking `response.ok` silently treat as a failed load.
        let response = HTTPURLResponse(
            url: task.request.url!, statusCode: 200, httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": "application/json; charset=utf-8", "Content-Length": String(data.count)])!
        task.didReceive(response)
        task.didReceive(data)
        task.didFinish()
    }

    // MARK: - Static assets (release/ios/: index.html, renderer.js, style.css, i18n/, assets)

    private func serveAsset(task: WKURLSchemeTask, path: String) {
        var relative = path
        if relative.isEmpty || relative == "/" { relative = "/index.html" }
        let file = bundleRoot.appendingPathComponent(String(relative.dropFirst()))
        guard FileManager.default.fileExists(atPath: file.path), let data = try? Data(contentsOf: file) else {
            NSLog("[scheme] missing asset: %@ -> %@", path, file.path)
            task.didFailWithError(URLError(.fileDoesNotExist))
            return
        }
        let mime = LauncherSchemeHandler.mimeType(for: file.pathExtension)
        let response = HTTPURLResponse(
            url: task.request.url!, statusCode: 200, httpVersion: "HTTP/1.1",
            headerFields: ["Content-Type": mime, "Content-Length": String(data.count)])!
        task.didReceive(response)
        task.didReceive(data)
        task.didFinish()
    }

    private static func mimeType(for ext: String) -> String {
        switch ext.lowercased() {
        case "html": return "text/html"
        case "js": return "application/javascript"
        case "css": return "text/css"
        case "json": return "application/json"
        case "png": return "image/png"
        case "svg": return "image/svg+xml"
        case "woff2": return "font/woff2"
        case "woff": return "font/woff"
        case "ttf": return "font/ttf"
        default: return "application/octet-stream"
        }
    }

    /// Injected before the page's own scripts (`.atDocumentStart`): `window.IOSLauncherBridge`, the same four-method
    /// shape as Android's `AndroidLauncherBridge` (electron_shim.ts's `native()` picks whichever is present).
    ///
    /// `sendSync` cannot be a real synchronous native call the way `invoke` is answered: WebKit flatly refuses a
    /// synchronous XHR (`open(..., false)`) against a `WKURLSchemeHandler`-registered scheme (logged as
    /// `WebLoaderStrategy::loadResourceSynchronously: failed calling tryLoadingSynchronouslyUsingURLSchemeHandler`),
    /// unlike Android's real `@JavascriptInterface`. It accepts one against an ordinary HTTP server, though - even
    /// a loopback one nothing outside this device can reach (`LauncherSyncServer`) - so most `sendSync` calls go
    /// there and really do block the page's JS thread for a live native answer, same as Android.
    /// `precomputedJSON` still answers the handful of names the launcher calls before the page can even construct
    /// that request (getAppBootstrapSync, getAppSettingsSync, takeLegacyLocalStorage, android:paths,
    /// android:gameRunning - see launcher/src/mobile's startup sendSync call sites): those are computed natively
    /// up front and embedded as a JS literal, cheaper than a loopback round trip for values known at launch anyway.
    static func bridgeScript(precomputedJSON: String, syncPort: UInt16) -> String {
        """
    (function () {
      var precomputed = \(precomputedJSON);
      var syncPort = \(syncPort);
      function postAsync(path, body, onDone) {
        var xhr = new XMLHttpRequest();
        xhr.open('POST', '\(origin)/__bridge/' + path, true);
        xhr.onload = function () {
          var answer;
          try {
            answer = JSON.parse(xhr.responseText || '{"ok":false,"error":"no answer"}');
          } catch (e) {
            answer = { ok: false, error: String(e) };
          }
          if (onDone) onDone(answer);
        };
        xhr.onerror = function () {
          if (onDone) onDone({ ok: false, error: 'bridge request failed' });
        };
        xhr.send(JSON.stringify(body));
      }
      window.IOSLauncherBridge = {
        invoke: function (callId, name, payloadJson) {
          postAsync('invoke', { name: name, payload: JSON.parse(payloadJson || 'null') }, function (answer) {
            if (answer.ok) window.__androidBridge.resolve(callId, JSON.stringify({ result: answer.result === undefined ? null : answer.result }));
            else window.__androidBridge.reject(callId, String(answer.error || 'invoke failed'));
          });
        },
        send: function (name, payloadJson) { postAsync('send', { name: name, payload: JSON.parse(payloadJson || 'null') }); },
        sendSync: function (name, payloadJson) {
          if (Object.prototype.hasOwnProperty.call(precomputed, name)) return JSON.stringify(precomputed[name]);
          var xhr = new XMLHttpRequest();
          xhr.open('POST', 'http://127.0.0.1:' + syncPort + '/sync', false);
          xhr.send(JSON.stringify({ name: name, payload: JSON.parse(payloadJson || 'null') }));
          if (xhr.status !== 200) throw new Error('sendSync(' + name + ') failed: HTTP ' + xhr.status);
          return xhr.responseText || 'null';
        },
        shell: function (action, argument) { postAsync('shell', { action: action, argument: argument }); },
      };
    })();
    """
    }
}
