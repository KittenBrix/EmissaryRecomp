import Foundation

/// The launcher page's requests to Brawl Online's servers (launcher/src/mobile/electron_shim.ts's fetch override):
/// the accounts server sends no CORS headers, so the page's requests go through here, the iOS twin of Android's
/// LauncherHttp.java. Only https://*.brawlonline.net.
final class LauncherHttp: NSObject {
    static let shared = LauncherHttp()

    private var tasks: [Int: URLSessionDataTask] = [:]
    private var delegates: [Int: StreamDelegate] = [:]
    private let lock = NSLock()
    private var nextId = 1

    /// Sends the request and answers {id, status, headers} once the answer's headers are in; its body follows as
    /// `__androidStream` events {id, chunk} (base64), then {id, end: true} or {id, error} (electron_shim.ts reads
    /// the same event name on both platforms).
    func stream(_ bridge: LauncherBridge, _ req: JSONValue, completion: @escaping (Result<JSONValue, Error>) -> Void) {
        guard let urlString = req["url"]?.stringValue, let url = URL(string: urlString), url.scheme == "https",
              let host = url.host?.lowercased(), host == "brawlonline.net" || host.hasSuffix(".brawlonline.net") else {
            completion(.failure(LauncherBridgeError.failed("EPERM", "not a Brawl Online server")))
            return
        }
        var request = URLRequest(url: url)
        request.httpMethod = req.optString("method", "GET").uppercased()
        if let headers = req["headers"]?.objectValue {
            for (k, v) in headers { request.setValue(v.stringValue, forHTTPHeaderField: k) }
        }
        if let b64 = req["bodyBase64"]?.stringValue, let data = Data(base64Encoded: b64) {
            request.httpBody = data
        } else if let body = req["body"]?.stringValue {
            request.httpBody = Data(body.utf8)
        }

        lock.lock()
        let id = nextId; nextId += 1
        lock.unlock()

        let delegate = StreamDelegate(id: id, bridge: bridge, onHeaders: { answer in
            completion(.success(answer))
        })
        lock.lock(); delegates[id] = delegate; lock.unlock()
        let localSession = URLSession(configuration: .default, delegate: delegate, delegateQueue: nil)
        let task = localSession.dataTask(with: request)
        lock.lock(); tasks[id] = task; lock.unlock()
        task.resume()
    }

    /// fetch's AbortSignal: the request or its body's stream stops.
    func abort(_ req: JSONValue) -> JSONValue {
        let id = req.optInt("id", -1)
        lock.lock()
        let task = tasks.removeValue(forKey: id)
        delegates.removeValue(forKey: id)
        lock.unlock()
        task?.cancel()
        return .object(["success": .bool(true)])
    }

    private final class StreamDelegate: NSObject, URLSessionDataDelegate {
        let id: Int
        weak var bridge: LauncherBridge?
        var onHeaders: ((JSONValue) -> Void)?
        var headersSent = false

        init(id: Int, bridge: LauncherBridge, onHeaders: @escaping (JSONValue) -> Void) {
            self.id = id
            self.bridge = bridge
            self.onHeaders = onHeaders
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
            guard !headersSent else { completionHandler(.allow); return }
            headersSent = true
            let http = response as? HTTPURLResponse
            var headers: [String: JSONValue] = [:]
            if let fields = http?.allHeaderFields {
                for (k, v) in fields {
                    let key = String(describing: k).lowercased()
                    if key == "content-encoding" || key == "transfer-encoding" || key == "content-length" { continue }
                    headers[key] = .string(String(describing: v))
                }
            }
            let answer = JSONValue.object(["id": .int(id), "status": .int(http?.statusCode ?? 0), "headers": .object(headers)])
            onHeaders?(answer)
            onHeaders = nil
            completionHandler(.allow)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            bridge?.emit("__androidStream", .object(["id": .int(id), "chunk": .string(data.base64EncodedString())]))
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            if let error = error {
                bridge?.emit("__androidStream", .object(["id": .int(id), "error": .string(error.localizedDescription)]))
            } else {
                bridge?.emit("__androidStream", .object(["id": .int(id), "end": .bool(true)]))
            }
        }
    }
}
