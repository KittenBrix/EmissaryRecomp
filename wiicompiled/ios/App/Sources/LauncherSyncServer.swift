import Foundation

/// A real synchronous answer for `sendSync` on iOS (LauncherSchemeHandler's `bridgeScript` doc comment: WebKit
/// refuses a synchronous XHR against a `WKURLSchemeHandler`-registered scheme, but it allows one against a normal
/// HTTP server - including a loopback one nothing outside this device can reach). One POST, blocking, per call:
/// `bridge.dispatch` runs on this server's own accept-loop thread, and the synchronous XHR on the page's JS thread
/// blocks until the response lands - the same shape `ipcRenderer.sendSync` has on Android's real `@JavascriptInterface`.
final class LauncherSyncServer {
    private let bridge: LauncherBridge
    private let listenFD: Int32
    private(set) var port: UInt16 = 0

    init?(bridge: LauncherBridge) {
        self.bridge = bridge
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }
        var reuse: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0  // an ephemeral port: this is loopback-only, nothing external ever needs to know it in advance
        inet_pton(AF_INET, "127.0.0.1", &addr.sin_addr)
        let bound = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                bind(fd, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0, listen(fd, 8) == 0 else { close(fd); return nil }

        var bound_addr = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &bound_addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                _ = getsockname(fd, sa, &len)
            }
        }
        listenFD = fd
        port = bound_addr.sin_port.byteSwapped

        let thread = Thread { [weak self] in self?.acceptLoop() }
        thread.name = "LauncherSyncServer"
        thread.start()
    }

    private func acceptLoop() {
        while true {
            let client = accept(listenFD, nil, nil)
            if client < 0 { continue }
            handle(client)
        }
    }

    private func handle(_ fd: Int32) {
        defer { close(fd) }
        guard let (_, body) = LauncherSyncServer.readRequest(fd) else {
            LauncherSyncServer.respond(fd, "null")
            return
        }
        let request = (try? JSONValue.parse(String(data: body, encoding: .utf8) ?? "{}")) ?? .object([:])
        let name = request.optString("name")
        let payload = request["payload"] ?? .null
        let resultJSON: String
        do {
            resultJSON = try bridge.dispatch(name, payload).toJSON()
        } catch {
            resultJSON = "null"
        }
        LauncherSyncServer.respond(fd, resultJSON)
    }

    /// The request line and headers (until the blank line), then exactly `Content-Length` more bytes.
    private static func readRequest(_ fd: Int32) -> (String, Data)? {
        var buffer = Data()
        var chunk = [UInt8](repeating: 0, count: 4096)
        func readMore() -> Bool {
            let n = read(fd, &chunk, chunk.count)
            guard n > 0 else { return false }
            buffer.append(chunk, count: n)
            return true
        }
        let separator = Data("\r\n\r\n".utf8)
        while buffer.range(of: separator) == nil {
            if !readMore() { return nil }
        }
        guard let headerEnd = buffer.range(of: separator) else { return nil }
        let head = String(data: buffer[..<headerEnd.lowerBound], encoding: .utf8) ?? ""
        var body = buffer[headerEnd.upperBound...]
        let contentLength = head
            .split(separator: "\r\n")
            .first { $0.lowercased().hasPrefix("content-length:") }
            .flatMap { Int($0.split(separator: ":", maxSplits: 1)[1].trimmingCharacters(in: .whitespaces)) } ?? 0
        while body.count < contentLength {
            if !readMore() { break }
            body = buffer[headerEnd.upperBound...]
        }
        return (head, Data(body.prefix(contentLength)))
    }

    private static func respond(_ fd: Int32, _ bodyJSON: String) {
        let body = Data(bodyJSON.utf8)
        var head = "HTTP/1.1 200 OK\r\n"
        head += "Content-Type: application/json\r\n"
        head += "Content-Length: \(body.count)\r\n"
        head += "Connection: close\r\n\r\n"
        var out = Data(head.utf8)
        out.append(body)
        out.withUnsafeBytes { _ = write(fd, $0.baseAddress, $0.count) }
    }
}
