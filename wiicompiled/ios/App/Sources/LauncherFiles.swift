import Foundation

/// The launcher page's `fs` (launcher/src/mobile/modules/fs.ts), inside the app's own folders only (docs/ios.md:
/// Application Support, not Documents, so the Files app does not show the play key), the iOS twin of Android's
/// LauncherFiles.java. Binary data travels as base64. Op names match Android's exactly ("android:fs"): one handler
/// contract serves both platforms.
final class LauncherFiles {
    private static var writers: [Int: FileHandle] = [:]
    private static var readers: [Int: FileHandle] = [:]
    private static var nextHandle = 1
    private static let lock = NSLock()
    private static let allowedRoots: [URL] = {
        let fm = FileManager.default
        var roots: [URL] = []
        if let docs = try? fm.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true) { roots.append(docs) }
        if let support = try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true) { roots.append(support) }
        if let caches = try? fm.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true) { roots.append(caches) }
        return roots
    }()

    static func handle(_ request: JSONValue) throws -> JSONValue {
        let op = try request.getString("op")
        lock.lock()
        let existingWriter = writers[request.optInt("handle", -1)]
        let existingReader = readers[request.optInt("handle", -1)]
        lock.unlock()

        switch op {
        case "hwrite":
            guard let out = existingWriter else { return fail("EBADF", "no such file handle") }
            let position = request.optLong("position", -1)
            if position >= 0 { try out.seek(toOffset: UInt64(position)) }
            let data = bytes(request)
            try out.write(contentsOf: data)
            return ok()
        case "htruncate":
            guard let out = existingWriter else { return fail("EBADF", "no such file handle") }
            try out.truncate(atOffset: UInt64(max(0, request.optLong("length", 0))))
            return ok()
        case "hsync":
            guard let out = existingWriter else { return fail("EBADF", "no such file handle") }
            try out.synchronize()
            return ok()
        case "hclose":
            lock.lock()
            let h = request.optInt("handle", -1)
            let w = writers.removeValue(forKey: h)
            let r = readers.removeValue(forKey: h)
            lock.unlock()
            try w?.close()
            try r?.close()
            return ok()
        case "hread":
            guard let input = existingReader else { return fail("EBADF", "no such file handle") }
            let length = max(0, min(request.optInt("length", 0), 16 << 20))
            let position = request.optLong("position", -1)
            if position >= 0 { try input.seek(toOffset: UInt64(position)) }
            let data = (try? input.read(upToCount: length)) ?? Data()
            return ok(["data": .string(data.base64EncodedString())])
        case "hstat":
            guard let input = existingReader else { return fail("EBADF", "no such file handle") }
            let size = (try? input.seekToEnd()) ?? 0
            return ok(["data": .object(["size": .int(Int(size)), "mtimeMs": .int(0), "file": .bool(true), "dir": .bool(false)])])
        default:
            break
        }

        let file = try inside(request.getString("path"))
        switch op {
        case "read":
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: file.path, isDirectory: &isDir), !isDir.boolValue else {
                return fail("ENOENT", "no such file: \(file.path)")
            }
            let data = try Data(contentsOf: file)
            if request.optBool("binary") {
                return ok(["data": .string(data.base64EncodedString())])
            }
            return ok(["data": .string(String(data: data, encoding: .utf8) ?? "")])
        case "write", "append":
            let parent = file.deletingLastPathComponent()
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: parent.path, isDirectory: &isDir), isDir.boolValue else {
                return fail("ENOENT", "no such folder: \(parent.path)")
            }
            let data = bytes(request)
            if op == "append", let existing = FileManager.default.contents(atPath: file.path) {
                try (existing + data).write(to: file)
            } else {
                try data.write(to: file)
            }
        case "exists":
            return ok(["data": .string(String(FileManager.default.fileExists(atPath: file.path)))])
        case "stat":
            var isDir: ObjCBool = false
            guard FileManager.default.fileExists(atPath: file.path, isDirectory: &isDir) else {
                return fail("ENOENT", "no such file: \(file.path)")
            }
            let attrs = try FileManager.default.attributesOfItem(atPath: file.path)
            let size = (attrs[.size] as? Int) ?? 0
            let mtime = ((attrs[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0) * 1000
            return ok(["data": .object(["size": .int(size), "mtimeMs": .double(mtime), "file": .bool(!isDir.boolValue), "dir": .bool(isDir.boolValue)])])
        case "readdir":
            guard let names = try? FileManager.default.contentsOfDirectory(atPath: file.path) else {
                return fail("ENOENT", "no such folder: \(file.path)")
            }
            return ok(["data": .array(names.map(JSONValue.string))])
        case "mkdir":
            try FileManager.default.createDirectory(at: file, withIntermediateDirectories: true)
        case "mkdtemp":
            let dir = try inside(file.path + UUID().uuidString.prefix(6))
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            return ok(["data": .string(dir.path)])
        case "rename":
            let to = try inside(request.getString("to"))
            guard FileManager.default.fileExists(atPath: file.path) else { return fail("ENOENT", "no such file: \(file.path)") }
            _ = try? FileManager.default.removeItem(at: to)
            try FileManager.default.moveItem(at: file, to: to)
        case "link":
            let to = try inside(request.getString("to"))
            guard !FileManager.default.fileExists(atPath: to.path) else { return fail("EEXIST", "exists: \(to.path)") }
            try FileManager.default.copyItem(at: file, to: to)
        case "delete":
            guard FileManager.default.fileExists(atPath: file.path) else { return fail("ENOENT", "no such file: \(file.path)") }
            try FileManager.default.removeItem(at: file)
        case "rmdir":
            guard (try? FileManager.default.contentsOfDirectory(atPath: file.path).isEmpty) == true else {
                return fail("ENOTEMPTY", "not empty: \(file.path)")
            }
            try FileManager.default.removeItem(at: file)
        case "rm":
            guard FileManager.default.fileExists(atPath: file.path) else { return fail("ENOENT", "no such file: \(file.path)") }
            try FileManager.default.removeItem(at: file)
        case "open":
            let flags = request.optString("flags", "r")
            if flags.contains("x"), FileManager.default.fileExists(atPath: file.path) {
                return fail("EEXIST", "exists: \(file.path)")
            }
            lock.lock()
            let id = nextHandle; nextHandle += 1
            lock.unlock()
            if flags.hasPrefix("r") {
                guard let reader = try? FileHandle(forReadingFrom: file) else { return fail("ENOENT", "no such file: \(file.path)") }
                lock.lock(); readers[id] = reader; lock.unlock()
            } else {
                if !FileManager.default.fileExists(atPath: file.path) {
                    FileManager.default.createFile(atPath: file.path, contents: nil)
                }
                guard let writer = try? FileHandle(forWritingTo: file) else { return fail("EIO", "cannot open \(file.path)") }
                if flags.hasPrefix("w") { try? writer.truncate(atOffset: 0) }
                if flags.hasPrefix("a") { writer.seekToEndOfFile() }
                lock.lock(); writers[id] = writer; lock.unlock()
            }
            return ok(["data": .int(id)])
        default:
            return fail("ENOSYS", "unknown fs op \(op)")
        }
        return ok()
    }

    private static func bytes(_ request: JSONValue) -> Data {
        if let b64 = request["dataBase64"]?.stringValue, let data = Data(base64Encoded: b64) { return data }
        return Data((request.optString("data")).utf8)
    }

    private static func ok(_ extra: [String: JSONValue] = [:]) -> JSONValue {
        var obj = extra
        obj["ok"] = .bool(true)
        return .object(obj)
    }

    private static func fail(_ code: String, _ message: String) -> JSONValue {
        .object(["ok": .bool(false), "code": .string(code), "error": .string(message)])
    }

    /// Only inside the app's own folders (docs/ios.md): Documents, Application Support, or Caches. Package-visible
    /// (not private) so GameCards can resolve card/launcher-file paths the same way, as Android's LauncherFiles.inside
    /// (package-private) serves both LauncherFiles.java and GameCards.java.
    static func inside(_ path: String) throws -> URL {
        let file = URL(fileURLWithPath: path).standardizedFileURL
        for root in allowedRoots where file.path.hasPrefix(root.path + "/") || file.path == root.path {
            return file
        }
        throw LauncherBridgeError.failed("EACCES", "outside the app's folders: \(path)")
    }
}
