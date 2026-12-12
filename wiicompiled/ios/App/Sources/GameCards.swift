import Foundation
import Darwin
import Compression
import CryptoKit

/// The built-in games' SD cards (brawlonline.net launcher/src/dolphin/games), made here rather than in the launcher
/// page: a card is up to 8 GB, and the page reaches files only through the bridge. The iOS twin of Android's
/// GameCards.java.
/// - `android:cardAssemble`: pack.ts assembleCard. The card from our store's pack, by its index (card.index), or
///   from the makers' plain card file (`plain`); what the file already holds right is kept.
/// - `android:cardAssembleFiles`: card_files.ts assembleFromFiles. The card from its list of files (card.files):
///   pieces kept, copied from the cards here (an older release), or fetched.
/// - `android:cardFromZip`: games.ts fromSource. The launcher file and the card out of the makers' zip, by Range
///   requests; the card's packed bytes go to `<card>.packed` first, which a later try goes on from, then are
///   unpacked, and the card is checked chunk by chunk against the index.
/// - `android:copyFile`, `android:freeBytes`, and `android:onlinePlugin` (the app's plugin, as files sd_card.ts
///   loadPlugin reads).
/// The formats are tools/games/games.py's; every chunk and piece is checked against its hash before it is written.
/// Progress goes to the page as `android:cardProgress` {job, phase, done, total}; `android:cardCancel` {job} stops a
/// job (its file stays, for the next try to go on from).
enum GameCards {
    static let CHUNK = 64 * 1024
    private static let HASH = 16
    private static let PARALLEL = 4
    private static let MAX_RUN: Int64 = 4 * 1024 * 1024
    private static let MAX_GAP: Int64 = 16 * 1024
    private static let STORED: Int64 = 0x8000_0000

    static func register(_ bridge: LauncherBridge) {
        bridge.handle("android:cardAssemble") { payload in
            let job = Job(bridge: bridge, id: try payload.getString("job"))
            defer { GameCards.unregisterCancel(job.id) }
            return try GameCards.assembleCard(payload, job)
        }
        bridge.handle("android:cardAssembleFiles") { payload in
            let job = Job(bridge: bridge, id: try payload.getString("job"))
            defer { GameCards.unregisterCancel(job.id) }
            return try GameCards.assembleFromFiles(payload, job)
        }
        bridge.handle("android:cardFromZip") { payload in
            let job = Job(bridge: bridge, id: try payload.getString("job"))
            defer { GameCards.unregisterCancel(job.id) }
            return try GameCards.cardFromZip(payload, job)
        }
        bridge.handle("android:cardCancel") { payload in
            GameCards.requestCancel(payload.optString("job"))
            return .bool(true)
        }
        bridge.handle("android:copyFile") { payload in
            let job = Job(bridge: bridge, id: payload.optString("job", "copy"))
            defer { GameCards.unregisterCancel(job.id) }
            let from = try LauncherFiles.inside(try payload.getString("from"))
            let to = try LauncherFiles.inside(try payload.getString("to"))
            return try GameCards.copyFile(from, to, job)
        }
        bridge.handle("android:freeBytes") { payload in
            var dir = try LauncherFiles.inside(try payload.getString("path"))
            while !FileManager.default.fileExists(atPath: dir.path) {
                let parent = dir.deletingLastPathComponent()
                if parent.path == dir.path { break }
                dir = parent
            }
            guard let free = try? FileManager.default.attributesOfFileSystem(forPath: dir.path)[.systemFreeSize] as? Int64 else {
                return .null
            }
            return .int(Int(free))
        }
        bridge.handle("android:onlinePlugin") { _ in try GameCards.onlinePlugin() }
    }

    // --- cancel registry ---------------------------------------------------------------------------------------

    private static var cancels: [String: CancelFlag] = [:]
    private static let cancelsLock = NSLock()

    fileprivate static func registerCancel(_ id: String, _ flag: CancelFlag) {
        cancelsLock.lock(); cancels[id] = flag; cancelsLock.unlock()
    }
    private static func unregisterCancel(_ id: String) {
        cancelsLock.lock(); cancels.removeValue(forKey: id); cancelsLock.unlock()
    }
    private static func requestCancel(_ id: String) {
        cancelsLock.lock(); let flag = cancels[id]; cancelsLock.unlock()
        flag?.set()
    }

    // --- pack.ts: the card by its chunks ------------------------------------------------------------------------

    private struct Index {
        var cardBytes: Int64 = 0
        var chunks: Int = 0
        var hashes = Data()
        var lengths: [Int64] = []
        var offsets: [Int64] = []

        func size(_ i: Int) -> Int { Int(min(Int64(GameCards.CHUNK), cardBytes - Int64(i) * Int64(GameCards.CHUNK))) }
    }

    private static func parseIndex(_ file: Data) throws -> Index {
        let d = try inflate(file, raw: false, max: 512 * 1024 * 1024)
        guard d.count >= 24, String(data: d.subdata(in: d.startIndex..<(d.startIndex + 4)), encoding: .isoLatin1) == "BOGI" else {
            throw CardError.message("The game's file list is not one this app reads.")
        }
        guard u32(d, 4) == 1, u32(d, 8) == Int64(CHUNK) else {
            throw CardError.message("The game's file list is newer than this app. Update the app.")
        }
        var x = Index()
        x.cardBytes = u64(d, 12)
        x.chunks = Int(u32(d, 20))
        guard x.cardBytes > 0, x.chunks == Int((x.cardBytes + Int64(CHUNK) - 1) / Int64(CHUNK)),
              d.count == 24 + x.chunks * 28 else {
            throw CardError.message("The game's file list is damaged.")
        }
        var hashes = Data(count: x.chunks * HASH)
        var lengths = [Int64](repeating: 0, count: x.chunks)
        var offsets = [Int64](repeating: 0, count: x.chunks)
        for i in 0..<x.chunks {
            let at = 24 + i * 28
            hashes.replaceSubrange((i * HASH)..<(i * HASH + HASH), with: d.subdata(in: (d.startIndex + at)..<(d.startIndex + at + HASH)))
            lengths[i] = u32(d, at + 16)
            offsets[i] = u64(d, at + 20)
        }
        x.hashes = hashes
        x.lengths = lengths
        x.offsets = offsets
        return x
    }

    /// pack.ts plainCardIndex: each chunk where it is on the card, as it is.
    private static func plain(_ x: inout Index) {
        for i in 0..<x.chunks {
            x.lengths[i] = x.lengths[i] == 0 ? 0 : (Int64(x.size(i)) | STORED)
            x.offsets[i] = Int64(i) * Int64(CHUNK)
        }
    }

    private final class Piece {
        var offset: Int64 = 0
        var length: Int = 0
        var stored = false
        var targets: [Int] = []
    }

    private final class Run {
        var first: Int64 = 0
        var last: Int64 = 0
        var pieces: [Piece] = []
    }

    private static func assembleCard(_ p: JSONValue, _ job: Job) throws -> JSONValue {
        let file = try LauncherFiles.inside(try p.getString("file"))
        let indexRef = p["index"] ?? .object([:])
        let indexFile = try fetch(job, url(try indexRef.getString("url")), 0, try indexRef.getLong("bytes") - 1)
        guard sha256Hex(indexFile) == (try indexRef.getString("sha256")) else {
            throw CardError.message("The game's file list is not what the list of games says.")
        }
        var x = try parseIndex(indexFile)
        guard x.cardBytes == (try p.getLong("cardBytes")) else {
            throw CardError.message("The game's file list is not what the list of games says.")
        }
        if p.optBool("plain") { plain(&x) }
        let partsJson = p["parts"]?.arrayValue ?? []
        var partUrls: [String] = [], partBytes: [Int64] = []
        var packBytes: Int64 = 0
        for part in partsJson {
            let u = try url(try part.getString("url"))
            let b = try part.getLong("bytes")
            partUrls.append(u); partBytes.append(b); packBytes += b
        }
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        if !FileManager.default.fileExists(atPath: file.path) { FileManager.default.createFile(atPath: file.path, contents: nil) }
        let fd = try openReadWrite(file.path)
        defer { close(fd) }
        if lseek(fd, 0, SEEK_END) != off_t(x.cardBytes) {
            guard ftruncate(fd, off_t(x.cardBytes)) == 0 else { throw CardError.message("cannot resize \(file.path)") }
        }

        var wanted: [Int] = [], zeros: [Int] = []
        var kept = 0
        var buffer = Data(count: 64 * CHUNK)
        var i = 0
        while i < x.chunks {
            try job.check()
            let count = min(64, x.chunks - i)
            let want = Int(min(Int64(buffer.count), x.cardBytes - Int64(i) * Int64(CHUNK)))
            readFully(fd, &buffer, want, Int64(i) * Int64(CHUNK))
            for k in 0..<count {
                let n = i + k
                let h = chunkHash(buffer, k * CHUNK, x.size(n))
                let expected = x.hashes.subdata(in: (n * HASH)..<(n * HASH + HASH))
                if h == expected {
                    kept += 1
                } else if x.lengths[n] == 0 {
                    zeros.append(n)
                } else {
                    wanted.append(n)
                }
            }
            job.progress("check", min(x.cardBytes, Int64(i + count) * Int64(CHUNK)), x.cardBytes)
            i += 64
        }
        for n in zeros { writeFully(fd, Data(count: x.size(n)), x.size(n), Int64(n) * Int64(CHUNK)) }

        // planRuns: one request per stretch of the pack.
        var byOffset: [Int64: Piece] = [:]
        for n in wanted {
            let offset = x.offsets[n]
            let piece: Piece
            if let existing = byOffset[offset] {
                piece = existing
            } else {
                piece = Piece()
                piece.offset = offset
                piece.length = Int(x.lengths[n] & ~STORED)
                piece.stored = (x.lengths[n] & STORED) != 0
                byOffset[offset] = piece
            }
            piece.targets.append(n)
        }
        let pieces = byOffset.values.sorted { $0.offset < $1.offset }
        var runs: [Run] = []
        for piece in pieces {
            let end = piece.offset + Int64(piece.length) - 1
            if let run = runs.last, piece.offset - run.last - 1 <= MAX_GAP, end - run.first + 1 <= MAX_RUN {
                run.last = end
                run.pieces.append(piece)
            } else {
                let r = Run()
                r.first = piece.offset
                r.last = end
                r.pieces.append(piece)
                runs.append(r)
            }
        }
        var total: Int64 = 0
        for r in runs { total += r.last - r.first + 1 }
        let totalBytes = total
        let done = AtomicInt64()
        let packTotal = packBytes
        job.progress("download", 0, totalBytes)
        try parallel(job, runs.count) { k in
            let run = runs[k]
            try job.check()
            if run.last >= packTotal {
                throw CardError.message("The game's file list does not match its files on the download server.")
            }
            let data = try fetchPack(job, partUrls, partBytes, run.first, run.last)
            for piece in run.pieces {
                let at = Int(piece.offset - run.first)
                let chunk: Data = piece.stored
                    ? data.subdata(in: (data.startIndex + at)..<(data.startIndex + at + piece.length))
                    : try inflateRaw(data, at, piece.length, CHUNK)
                for target in piece.targets {
                    let expected = x.hashes.subdata(in: (target * HASH)..<(target * HASH + HASH))
                    if chunk.count != x.size(target) || chunkHash(chunk, 0, chunk.count) != expected {
                        throw CardError.message("A part of the download is not what it should be.")
                    }
                    writeFully(fd, chunk, chunk.count, Int64(target) * Int64(CHUNK))
                }
            }
            let d = done.add(run.last - run.first + 1)
            job.progress("download", d, totalBytes)
        }
        fsync(fd)
        return .object([
            "fetchedBytes": .int(Int(totalBytes)), "keptChunks": .int(kept),
            "writtenChunks": .int(wanted.count + zeros.count),
        ])
    }

    // --- games.ts fromSource: the makers' zip -------------------------------------------------------------------

    private struct ZipItem {
        var name = ""
        var method = 0
        var compressed: Int64 = 0
        var size: Int64 = 0
        var offset: Int64 = 0
    }

    /// remote_zip.ts openRemoteZip: the zip's entries, from its end record and file list (zip64 too).
    private static func zipEntries(_ job: Job, _ urlString: String, _ total: Int64, _ where_: String) throws -> [String: ZipItem] {
        let damaged = "The download at \(where_) is not a zip this app reads."
        let tailBytes = Int(min(total, Int64(22 + 65535 + 20)))
        let tail = try fetch(job, urlString, total - Int64(tailBytes), total - 1)
        var end = -1
        var i = tail.count - 22
        while i >= 0 {
            if u32(tail, i) == 0x06054b50 { end = i; break }
            i -= 1
        }
        guard end >= 0 else { throw CardError.message(damaged) }
        var count = u16(tail, end + 10)
        var dirBytes = u32(tail, end + 12)
        var dirOffset = u32(tail, end + 16)
        if count == 0xffff || dirBytes == 0xffff_ffff || dirOffset == 0xffff_ffff {
            guard end >= 20, u32(tail, end - 20) == 0x07064b50 else { throw CardError.message(damaged) }
            let at = u64(tail, end - 20 + 8)
            let end64 = try fetch(job, urlString, at, at + 55)
            guard u32(end64, 0) == 0x06064b50 else { throw CardError.message(damaged) }
            count = Int(u64(end64, 32))
            dirBytes = u64(end64, 40)
            dirOffset = u64(end64, 48)
        }
        guard dirBytes <= 64 * 1024 * 1024, dirOffset + dirBytes <= total else { throw CardError.message(damaged) }
        let dir = try fetch(job, urlString, dirOffset, dirOffset + dirBytes - 1)
        var items: [String: ZipItem] = [:]
        var at = 0
        var idx = 0
        while idx < count {
            guard at + 46 <= dir.count, u32(dir, at) == 0x02014b50 else { throw CardError.message(damaged) }
            var e = ZipItem()
            e.method = Int(u16(dir, at + 10))
            e.compressed = u32(dir, at + 20)
            e.size = u32(dir, at + 24)
            let nameLength = Int(u16(dir, at + 28)), extraLength = Int(u16(dir, at + 30)), commentLength = Int(u16(dir, at + 32))
            e.offset = u32(dir, at + 42)
            guard at + 46 + nameLength + extraLength + commentLength <= dir.count else { throw CardError.message(damaged) }
            let nameStart = dir.startIndex + at + 46
            e.name = String(data: dir.subdata(in: nameStart..<(nameStart + nameLength)), encoding: .utf8) ?? ""
            var q = at + 46 + nameLength
            let endExtra = q + extraLength
            while q + 4 <= endExtra {
                let id = Int(u16(dir, q)), length = Int(u16(dir, q + 2))
                if id == 1 {
                    var field = q + 4
                    let fieldsEnd = q + 4 + length
                    if e.size == 0xffff_ffff, field + 8 <= fieldsEnd { e.size = u64(dir, field); field += 8 }
                    if e.compressed == 0xffff_ffff, field + 8 <= fieldsEnd { e.compressed = u64(dir, field); field += 8 }
                    if e.offset == 0xffff_ffff, field + 8 <= fieldsEnd { e.offset = u64(dir, field) }
                    break
                }
                q += 4 + length
            }
            items[e.name] = e
            at += 46 + nameLength + extraLength + commentLength
            idx += 1
        }
        return items
    }

    /// Where an entry's packed bytes start: past its local header.
    private static func zipDataStart(_ job: Job, _ urlString: String, _ e: ZipItem, _ where_: String) throws -> Int64 {
        let header = try fetch(job, urlString, e.offset, e.offset + 29)
        guard u32(header, 0) == 0x04034b50 else { throw CardError.message("The download at \(where_) is damaged at \(e.name).") }
        return e.offset + 30 + Int64(u16(header, 26)) + Int64(u16(header, 28))
    }

    /// The whole length of the file at url, from a one-byte request's Content-Range.
    private static func remoteLength(_ job: Job, _ urlString: String) throws -> Int64 {
        var attempt = 0
        while true {
            try job.check()
            do {
                guard let u = URL(string: urlString) else { throw CardError.message("not a web address: \(urlString)") }
                var request = URLRequest(url: u)
                request.setValue("bytes=0-0", forHTTPHeaderField: "Range")
                request.setValue("BrawlOnline-iOS", forHTTPHeaderField: "User-Agent")
                request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
                request.timeoutInterval = 20
                let (_, status, headers) = try syncRequestWithHeaders(request)
                guard status == 206 else { throw CardError.message("The download server answered \(status).") }
                guard let range = headers["Content-Range"], let slash = range.lastIndex(of: "/") else {
                    throw CardError.message("The download server did not say how long the file is.")
                }
                let lengthStr = range[range.index(after: slash)...].trimmingCharacters(in: .whitespaces)
                guard let length = Int64(lengthStr) else {
                    throw CardError.message("The download server did not say how long the file is.")
                }
                return length
            } catch {
                if job.stopped() { throw CardError.cancelled }
                attempt += 1
                if attempt >= 5 { throw error }
            }
            Thread.sleep(forTimeInterval: min(15, 0.5 * pow(2, Double(attempt))))
        }
    }

    /// Bytes first..last of url appended to `out`, from where `out` ends. A request that stops is asked again from
    /// there, as long as each try gets further.
    private static func downloadTo(_ job: Job, _ urlString: String, _ first: Int64, _ last: Int64, _ out: URL) throws {
        let want = last - first + 1
        var lastError: Error?
        var failures = 0
        while failures < 8 {
            try job.check()
            let have = (try? FileManager.default.attributesOfItem(atPath: out.path)[.size] as? Int64) ?? 0
            if have >= want { return }
            job.progress("download", have, want)
            do {
                guard let u = URL(string: urlString) else { throw CardError.message("not a web address: \(urlString)") }
                var request = URLRequest(url: u)
                request.setValue("bytes=\(first + have)-\(last)", forHTTPHeaderField: "Range")
                request.setValue("BrawlOnline-iOS", forHTTPHeaderField: "User-Agent")
                request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
                request.timeoutInterval = 20
                let (data, status, headers) = try syncRequestWithHeaders(request)
                guard status == 206 else { throw CardError.message("The download server answered \(status).") }
                if let range = headers["Content-Range"], !range.hasPrefix("bytes \(first + have)-") {
                    throw CardError.message("The download server sent another part of the file.")
                }
                if !FileManager.default.fileExists(atPath: out.path) { FileManager.default.createFile(atPath: out.path, contents: nil) }
                let handle = try FileHandle(forWritingTo: out)
                defer { try? handle.close() }
                handle.seekToEndOfFile()
                var got: Int64 = 0
                var at = 0
                let chunkSize = 1 << 18
                while at < data.count {
                    try job.check()
                    let n = min(chunkSize, data.count - at)
                    handle.write(data.subdata(in: (data.startIndex + at)..<(data.startIndex + at + n)))
                    at += n
                    got += Int64(n)
                    job.progress("download", have + got, want)
                }
                guard have + got >= want else { throw CardError.message("The download stopped on the way.") }
                return
            } catch {
                if job.stopped() { throw CardError.cancelled }
                lastError = error
                failures += 1
            }
            Thread.sleep(forTimeInterval: min(15, 0.5 * pow(2, Double(failures))))
        }
        throw lastError ?? CardError.message("the download failed")
    }

    /// The chunks of `file` that are not the index's (nothing is fetched when it already matches).
    private static func cardMismatches(_ x: Index, _ file: URL, _ job: Job) throws -> Int {
        guard let size = try? FileManager.default.attributesOfItem(atPath: file.path)[.size] as? Int64, size == x.cardBytes else {
            return x.chunks
        }
        let fd = try openReadOnly(file.path)
        defer { close(fd) }
        var bad = 0
        var buffer = Data(count: 64 * CHUNK)
        var i = 0
        while i < x.chunks {
            try job.check()
            let count = min(64, x.chunks - i)
            let want = Int(min(Int64(buffer.count), x.cardBytes - Int64(i) * Int64(CHUNK)))
            readFully(fd, &buffer, want, Int64(i) * Int64(CHUNK))
            for k in 0..<count {
                let n = i + k
                let h = chunkHash(buffer, k * CHUNK, x.size(n))
                let expected = x.hashes.subdata(in: (n * HASH)..<(n * HASH + HASH))
                if h != expected { bad += 1 }
            }
            job.progress("check", min(x.cardBytes, Int64(i + count) * Int64(CHUNK)), x.cardBytes)
            i += 64
        }
        return bad
    }

    private static func sha256File(_ url: URL) -> String? {
        guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? handle.close() }
        var hasher = SHA256()
        while true {
            let chunk = handle.readData(ofLength: 1 << 16)
            if chunk.isEmpty { break }
            hasher.update(data: chunk)
        }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }

    private static func cardFromZip(_ p: JSONValue, _ job: Job) throws -> JSONValue {
        let zipUrl = try url(try p.getString("url"))
        let where_ = URL(string: zipUrl)?.host ?? zipUrl
        let notIt = "The download at \(where_) is not the one the list of games names."
        let card = try LauncherFiles.inside(try p.getString("file"))
        let packed = URL(fileURLWithPath: card.path + ".packed")
        let launcher = try LauncherFiles.inside(try p.getString("launcherFile"))
        let cardBytes = try p.getLong("cardBytes")
        let indexRef = p["index"] ?? .object([:])
        let indexFile = try fetch(job, url(try indexRef.getString("url")), 0, try indexRef.getLong("bytes") - 1)
        guard sha256Hex(indexFile) == (try indexRef.getString("sha256")) else {
            throw CardError.message("The game's file list is not what the list of games says.")
        }
        let x = try parseIndex(indexFile)
        guard x.cardBytes == cardBytes else { throw CardError.message("The game's file list is not what the list of games says.") }

        guard try remoteLength(job, zipUrl) == (try p.getLong("zipBytes")) else {
            throw CardError.message("The download at \(where_) has changed since the list of games was written.")
        }
        let items = try zipEntries(job, zipUrl, try p.getLong("zipBytes"), where_)
        guard let le = items[try p.getString("launcherEntry")], let ce = items[try p.getString("cardEntry")],
              le.size == (try p.getLong("launcherBytes")), ce.size == cardBytes else {
            throw CardError.message(notIt)
        }
        for e in [le, ce] {
            guard e.method == 0 || e.method == 8 else {
                throw CardError.message("\(e.name) is packed in a way this app can't read (method \(e.method)).")
            }
        }
        var fetched: Int64 = 0
        let launcherSha = try p.getString("launcherSha256")
        if launcherSha != (sha256File(launcher) ?? "") {
            let start = try zipDataStart(job, zipUrl, le, where_)
            let data = le.compressed == 0 ? Data() : try fetch(job, zipUrl, start, start + le.compressed - 1)
            let fileData = le.method == 0 ? data : try inflateRaw(data, 0, data.count, Int(le.size))
            guard fileData.count == le.size, sha256Hex(fileData) == launcherSha else {
                throw CardError.message("The game's launcher file is not what the list of games says.")
            }
            try FileManager.default.createDirectory(at: launcher.deletingLastPathComponent(), withIntermediateDirectories: true)
            try fileData.write(to: launcher)
            fetched += le.compressed
        }
        // The card of an install of this release that stopped after the card was whole.
        if p.optBool("sameRelease"),
           (try? FileManager.default.attributesOfItem(atPath: card.path)[.size] as? Int64) == cardBytes,
           try cardMismatches(x, card, job) == 0 {
            try? FileManager.default.removeItem(at: packed)
            return .object(["fetchedBytes": .int(Int(fetched))])
        }
        if let packedSize = try? FileManager.default.attributesOfItem(atPath: packed.path)[.size] as? Int64, packedSize > ce.compressed {
            try? FileManager.default.removeItem(at: packed)
        }
        // The packed card and the card it unpacks to are both on the disk for a while.
        let packedBefore = (try? FileManager.default.attributesOfItem(atPath: packed.path)[.size] as? Int64) ?? 0
        let need = ce.compressed - packedBefore + cardBytes + 64 * 1024 * 1024
        let dir = card.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let free = (try? FileManager.default.attributesOfFileSystem(forPath: dir.path)[.systemFreeSize] as? Int64) ?? 0
        guard free >= need else {
            let name = p.optString("name", "the game")
            throw CardError.message(String(format: "Not enough disk space for %@: it needs %.1f GB, %.1f GB are free.",
                                            name, Double(need) / 1_073_741_824.0, Double(free) / 1_073_741_824.0))
        }
        let before = packedBefore
        let start = try zipDataStart(job, zipUrl, ce, where_)
        try downloadTo(job, zipUrl, start, start + ce.compressed - 1, packed)
        fetched += ce.compressed - before

        // Unpacked beside the card, then put in its place.
        let part = URL(fileURLWithPath: card.path + ".part")
        try? FileManager.default.removeItem(at: part)
        FileManager.default.createFile(atPath: part.path, contents: nil)
        var written: Int64 = 0
        do {
            guard let reader = FileHandle(forReadingAtPath: packed.path) else { throw CardError.message("cannot open \(packed.path)") }
            defer { try? reader.close() }
            guard let writer = FileHandle(forWritingAtPath: part.path) else { throw CardError.message("cannot open \(part.path)") }
            defer { try? writer.close() }
            if ce.method == 0 {
                while written <= cardBytes {
                    try job.check()
                    let chunk = reader.readData(ofLength: 1 << 18)
                    if chunk.isEmpty { break }
                    writer.write(chunk)
                    written += Int64(chunk.count)
                    job.progress("unpack", written, cardBytes)
                }
            } else {
                let stream = try InflateStream()
                defer { stream.end() }
                while written <= cardBytes {
                    try job.check()
                    let chunk = reader.readData(ofLength: 1 << 18)
                    if chunk.isEmpty { break }
                    let out = try stream.process(chunk)
                    if !out.isEmpty {
                        writer.write(out)
                        written += Int64(out.count)
                        job.progress("unpack", written, cardBytes)
                    }
                }
            }
        } catch {
            try? FileManager.default.removeItem(at: packed)
            throw CardError.message("The download at \(where_) is damaged: \(error)")
        }
        guard written == cardBytes else {
            try? FileManager.default.removeItem(at: part)
            try? FileManager.default.removeItem(at: packed)
            throw CardError.message(notIt)
        }
        guard try cardMismatches(x, part, job) == 0 else {
            try? FileManager.default.removeItem(at: part)
            try? FileManager.default.removeItem(at: packed)
            throw CardError.message(notIt)
        }
        try? FileManager.default.removeItem(at: card)
        try FileManager.default.moveItem(at: part, to: card)
        try? FileManager.default.removeItem(at: packed)
        return .object(["fetchedBytes": .int(Int(fetched))])
    }

    /// Bytes first..last of the pack, which is its parts one after another.
    private static func fetchPack(_ job: Job, _ urls: [String], _ bytes: [Int64], _ first: Int64, _ last: Int64) throws -> Data {
        var out = Data()
        var start: Int64 = 0
        for i in 0..<urls.count {
            let end = start + bytes[i] - 1
            if first <= end && last >= start {
                out.append(try fetch(job, urls[i], max(first, start) - start, min(last, end) - start))
            }
            start += bytes[i]
        }
        guard Int64(out.count) == last - first + 1 else { throw CardError.message("The download server sent less than was asked for.") }
        return out
    }

    // --- card_files.ts: the card by its files -------------------------------------------------------------------

    private final class FilePiece {
        var hash = Data()
        var bytes: Int = 0
        var pack: Int = -1
        var stored = false
        var packedLength: Int64 = 0
        var packOffset: Int64 = 0
        /// Each place: offset, length, offset, length, ...
        var places: [[Int64]] = []
    }

    private struct CardFiles {
        var cardBytes: Int64 = 0
        var packs: Int = 0
        var pieces: [FilePiece] = []
    }

    private static func parseCardFiles(_ file: Data) throws -> CardFiles {
        let raw = try inflate(file, raw: false, max: 1024 * 1024 * 1024)
        let damaged = CardError.message("The game's file list is damaged.")
        guard raw.count >= 32, String(data: raw.subdata(in: raw.startIndex..<(raw.startIndex + 4)), encoding: .isoLatin1) == "BOGF" else {
            throw CardError.message("The game's file list is not one this app reads.")
        }
        guard u32(raw, 4) == 1 else { throw CardError.message("The game's file list is newer than this app. Update the app.") }
        var list = CardFiles()
        list.cardBytes = u64(raw, 8)
        list.packs = Int(u32(raw, 16))
        let count = Int(u32(raw, 20))
        let maxPiece = max(u32(raw, 24), u32(raw, 28))
        guard list.cardBytes > 0, list.cardBytes <= (64 << 30), list.packs >= 0, list.packs <= 0xffff,
              maxPiece <= 64 * 1024 * 1024, count >= 0 else {
            throw damaged
        }
        var pieces: [FilePiece] = []
        var keys: [UInt64] = []
        var at = 32
        for _ in 0..<count {
            guard at + 40 <= raw.count else { throw damaged }
            let piece = FilePiece()
            piece.hash = raw.subdata(in: (raw.startIndex + at)..<(raw.startIndex + at + HASH))
            piece.bytes = Int(u32(raw, at + 16))
            let pack = Int(u16(raw, at + 20))
            let flags = Int(u16(raw, at + 22))
            piece.packedLength = u32(raw, at + 24)
            piece.packOffset = u64(raw, at + 28)
            let placeCount = Int(u32(raw, at + 36))
            at += 40
            guard piece.bytes > 0, Int64(piece.bytes) <= maxPiece,
                  pack == 0xffff || (pack < list.packs && piece.packedLength != 0) else {
                throw damaged
            }
            guard !(pack == 0xffff && piece.packedLength != 0) else { throw damaged }
            guard placeCount > 0 else { throw damaged }
            piece.pack = pack == 0xffff ? -1 : pack
            piece.stored = (flags & 1) != 0
            var places: [[Int64]] = []
            for _ in 0..<placeCount {
                guard at + 4 <= raw.count else { throw damaged }
                let n = Int(u32(raw, at))
                at += 4
                guard n > 0, at + n * 12 <= raw.count, keys.count + n <= 40_000_000 else { throw damaged }
                var runs: [Int64] = []
                var sum: Int64 = 0
                for _ in 0..<n {
                    let offset = u64(raw, at)
                    let length = u32(raw, at + 8)
                    at += 12
                    guard length != 0, offset >= 0, offset + length <= list.cardBytes else { throw damaged }
                    runs.append(offset); runs.append(length)
                    sum += length
                    keys.append((UInt64(offset) << 27) | UInt64(length))
                }
                guard sum == Int64(piece.bytes) else { throw damaged }
                places.append(runs)
            }
            piece.places = places
            pieces.append(piece)
        }
        guard at == raw.count else { throw damaged }
        list.pieces = pieces
        // The places cover the card, each byte once.
        let sorted = keys.sorted()
        var end: UInt64 = 0
        for key in sorted {
            guard (key >> 27) == end else { throw damaged }
            end += key & ((1 << 27) - 1)
        }
        guard Int64(end) == list.cardBytes else { throw damaged }
        return list
    }

    private static func readRuns(_ fd: Int32, _ runs: [Int64], _ total: Int) -> Data {
        var out = Data(count: total)
        var at = 0, r = 0
        while r < runs.count {
            let length = Int(runs[r + 1])
            readFully(fd, &out, at, length, runs[r])
            at += length
            r += 2
        }
        return out
    }

    private static func writeRuns(_ fd: Int32, _ runs: [Int64], _ data: Data) {
        var at = 0, r = 0
        while r < runs.count {
            let length = Int(runs[r + 1])
            writeFully(fd, data.subdata(in: (data.startIndex + at)..<(data.startIndex + at + length)), length, runs[r])
            at += length
            r += 2
        }
    }

    /// A wanted piece's bytes on a web host: stretches of one file, packed (raw deflate) or as they are.
    private final class Want {
        var piece: Int = 0
        var url: String = ""
        var segments: [Int64] = []  // offset, length, ...
        var packed = false
        var got: [Data?] = []
        var have = 0
        let lock = NSLock()
    }

    private final class Cut {
        var want: Want!
        var segment: Int = 0
        var offset: Int64 = 0
        var length: Int = 0
    }

    private final class Request {
        var url: String = ""
        var first: Int64 = 0
        var last: Int64 = 0
        var cuts: [Cut] = []
    }

    private static func assembleFromFiles(_ p: JSONValue, _ job: Job) throws -> JSONValue {
        let started = Date().timeIntervalSince1970
        let file = try LauncherFiles.inside(try p.getString("file"))
        let listRef = p["list"] ?? .object([:])
        let listFile = try fetch(job, url(try listRef.getString("url")), 0, try listRef.getLong("bytes") - 1)
        guard sha256Hex(listFile) == (try listRef.getString("sha256")) else {
            throw CardError.message("The game's list of files is not what the list of games says.")
        }
        let list = try parseCardFiles(listFile)
        guard list.cardBytes == (try p.getLong("cardBytes")) else {
            throw CardError.message("The game's list of files is not what the list of games says.")
        }
        let local = p["local"]?.arrayValue ?? []
        let from: JSONValue? = p["from"].flatMap { v -> JSONValue? in
            if case .object = v { return v }
            return nil
        }
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        if !FileManager.default.fileExists(atPath: file.path) { FileManager.default.createFile(atPath: file.path, contents: nil) }
        let fd = try openReadWrite(file.path)
        defer { close(fd) }
        let before = lseek(fd, 0, SEEK_END)
        if Int64(before) != list.cardBytes {
            guard ftruncate(fd, off_t(list.cardBytes)) == 0 else { throw CardError.message("cannot resize \(file.path)") }
        }
        var need: [Int] = []
        var keptBytes: Int64 = 0
        let checkTotal = (before > 0 ? list.cardBytes : 0) + 2 * Int64(local.count) * list.cardBytes
        var checked: Int64 = 0
        for i in 0..<list.pieces.count {
            let piece = list.pieces[i]
            if before == 0 {
                if piece.pack < 0 { keptBytes += Int64(piece.bytes) * Int64(piece.places.count) } else { need.append(i) }
                continue
            }
            try job.check()
            var right = true
            for runs in piece.places {
                let data = readRuns(fd, runs, piece.bytes)
                checked += Int64(piece.bytes)
                if chunkHash(data, 0, data.count) != piece.hash { right = false; break }
            }
            if right { keptBytes += Int64(piece.bytes) * Int64(piece.places.count) } else { need.append(i) }
            job.progress("check", checked, checkTotal)
        }
        var left: [Int] = []
        for i in need {
            let piece = list.pieces[i]
            if piece.pack < 0 {
                let zeros = Data(count: piece.bytes)
                for runs in piece.places { writeRuns(fd, runs, zeros) }
            } else {
                left.append(i)
            }
        }
        // The pieces the cards here have: the page lists each card's file pieces, this reads and hashes them.
        var copiedBytes: Int64 = 0
        for l in 0..<local.count {
            if left.isEmpty { break }
            let start = checked
            let card = local[l]
            let cardFile = try LauncherFiles.inside(try card.getString("path"))
            let piecesJson = card["pieces"]?.arrayValue ?? []
            guard FileManager.default.fileExists(atPath: cardFile.path),
                  cardFile.resolvingSymlinksInPath().path != file.resolvingSymlinksInPath().path,
                  !piecesJson.isEmpty else {
                checked = start + 2 * list.cardBytes
                continue
            }
            let srcFd = try openReadOnly(cardFile.path)
            defer { close(srcFd) }
            var have: [String: [Int64]] = [:]
            for k in piecesJson {
                try job.check()
                let runsJson = k.arrayValue ?? []
                var runs: [Int64] = []
                var bytes: Int64 = 0
                for r in runsJson {
                    let pair = r.arrayValue ?? []
                    guard pair.count >= 2, let off = pair[0].intValue, let len = pair[1].intValue else { continue }
                    runs.append(Int64(off)); runs.append(Int64(len))
                    bytes += Int64(len)
                }
                guard bytes > 0, bytes <= 64 * 1024 * 1024 else { continue }
                let data = readRuns(srcFd, runs, Int(bytes))
                let key = hex(chunkHash(data, 0, data.count))
                if have[key] == nil { have[key] = runs }
                checked += bytes
                job.progress("check", checked, checkTotal)
            }
            checked = start + list.cardBytes
            var toCopy: Int64 = 0
            for i in left where have[hex(list.pieces[i].hash)] != nil {
                toCopy += Int64(list.pieces[i].bytes) * Int64(list.pieces[i].places.count)
            }
            var writtenSoFar: Int64 = 0
            var still: [Int] = []
            for i in left {
                let piece = list.pieces[i]
                guard let runs = have[hex(piece.hash)] else { still.append(i); continue }
                try job.check()
                let data = readRuns(srcFd, runs, piece.bytes)
                writtenSoFar += Int64(piece.bytes) * Int64(piece.places.count)
                if chunkHash(data, 0, data.count) != piece.hash { still.append(i); continue }
                for place in piece.places { writeRuns(fd, place, data) }
                copiedBytes += Int64(piece.bytes)
                job.progress("check", start + list.cardBytes + (toCopy == 0 ? 0 : list.cardBytes * writtenSoFar / toCopy), checkTotal)
            }
            left = still
            checked = start + 2 * list.cardBytes
        }
        job.progress("check", checkTotal, checkTotal)
        let checkMs = Int64((Date().timeIntervalSince1970 - started) * 1000)
        if !left.isEmpty, from == nil {
            return .object([
                "fetchedBytes": .int(0), "copiedBytes": .int(Int(copiedBytes)), "keptBytes": .int(Int(keptBytes)),
                "missing": .int(left.count), "checkMs": .int(Int(checkMs)), "downloadMs": .int(0),
            ])
        }
        // The rest, fetched.
        var wants: [Want] = []
        let packs = (from?.optString("kind") ?? "") == "packs"
        let packList = packs ? (from?["packs"]?.arrayValue ?? []) : []
        for i in left {
            let piece = list.pieces[i]
            let w = Want()
            w.piece = i
            if packs {
                guard piece.pack < packList.count else {
                    throw CardError.message("The game's file list does not match its files on the download server.")
                }
                let pack = packList[piece.pack]
                guard piece.packOffset + piece.packedLength <= (try pack.getLong("bytes")) else {
                    throw CardError.message("The game's file list does not match its files on the download server.")
                }
                w.url = try url(try pack.getString("url"))
                w.segments = [piece.packOffset, piece.packedLength]
                w.packed = !piece.stored
            } else {
                guard let from else { throw CardError.message("missing from") }
                w.url = try url(try from.getString("url"))
                w.segments = piece.places[0]
                w.packed = false
            }
            w.got = Array(repeating: nil, count: w.segments.count / 2)
            wants.append(w)
        }
        let requests = planRequests(wants)
        var total: Int64 = 0
        for r in requests { total += r.last - r.first + 1 }
        let totalBytes = total
        let done = AtomicInt64()
        job.progress("download", 0, totalBytes)
        try parallel(job, requests.count) { k in
            let request = requests[k]
            try job.check()
            let data = try fetch(job, request.url, request.first, request.last)
            for cut in request.cuts {
                let want = cut.want!
                var gotAll: [Data]? = nil
                want.lock.lock()
                let cutStart = data.startIndex + Int(cut.offset - request.first)
                want.got[cut.segment] = data.subdata(in: cutStart..<(cutStart + cut.length))
                want.have += 1
                if want.have >= want.got.count {
                    gotAll = want.got.map { $0! }
                    want.got = []
                }
                want.lock.unlock()
                guard let gotAll else { continue }
                let piece = list.pieces[want.piece]
                let joined: Data
                if gotAll.count == 1 {
                    joined = gotAll[0]
                } else {
                    var all = Data()
                    for g in gotAll { all.append(g) }
                    joined = all
                }
                let bytes = want.packed ? try inflateRaw(joined, 0, joined.count, piece.bytes) : joined
                guard bytes.count == piece.bytes, chunkHash(bytes, 0, bytes.count) == piece.hash else {
                    throw CardError.message("A part of the download is not what it should be.")
                }
                for place in piece.places { writeRuns(fd, place, bytes) }
            }
            let d = done.add(request.last - request.first + 1)
            job.progress("download", d, totalBytes)
        }
        fsync(fd)
        let downloadMs = Int64((Date().timeIntervalSince1970 - started) * 1000) - checkMs
        return .object([
            "fetchedBytes": .int(Int(totalBytes)), "copiedBytes": .int(Int(copiedBytes)), "keptBytes": .int(Int(keptBytes)),
            "missing": .int(0), "checkMs": .int(Int(checkMs)), "downloadMs": .int(Int(downloadMs)),
        ])
    }

    private static func planRequests(_ wants: [Want]) -> [Request] {
        var cuts: [Cut] = []
        for w in wants {
            for s in 0..<(w.segments.count / 2) {
                let cut = Cut()
                cut.want = w
                cut.segment = s
                cut.offset = w.segments[s * 2]
                cut.length = Int(w.segments[s * 2 + 1])
                cuts.append(cut)
            }
        }
        cuts.sort { a, b in a.want.url == b.want.url ? a.offset < b.offset : a.want.url < b.want.url }
        var requests: [Request] = []
        for s in cuts {
            let end = s.offset + Int64(s.length) - 1
            if let r = requests.last, r.url == s.want.url, s.offset - r.last - 1 <= MAX_GAP, s.offset >= r.first,
               max(end, r.last) - r.first + 1 <= MAX_RUN {
                r.last = max(r.last, end)
                r.cuts.append(s)
            } else {
                let n = Request()
                n.url = s.want.url
                n.first = s.offset
                n.last = end
                n.cuts.append(s)
                requests.append(n)
            }
        }
        return requests
    }

    // --- copies, the plugin --------------------------------------------------------------------------------------

    private static func copyFile(_ from: URL, _ to: URL, _ job: Job) throws -> JSONValue {
        guard FileManager.default.fileExists(atPath: from.path) else { throw CardError.message("no such file: \(from.path)") }
        try FileManager.default.createDirectory(at: to.deletingLastPathComponent(), withIntermediateDirectories: true)
        let size = (try? FileManager.default.attributesOfItem(atPath: from.path)[.size] as? Int64) ?? 0
        do {
            guard let src = FileHandle(forReadingAtPath: from.path) else { throw CardError.message("cannot open \(from.path)") }
            defer { try? src.close() }
            FileManager.default.createFile(atPath: to.path, contents: nil)
            guard let dst = FileHandle(forWritingAtPath: to.path) else { throw CardError.message("cannot open \(to.path)") }
            defer { try? dst.close() }
            var done: Int64 = 0
            while done < size {
                try job.check()
                let chunk = src.readData(ofLength: 64 << 20)
                if chunk.isEmpty { throw CardError.message("the copy of \(from.path) stopped at \(done) bytes") }
                dst.write(chunk)
                done += Int64(chunk.count)
                job.progress("copy", done, size)
            }
        } catch {
            try? FileManager.default.removeItem(at: to)
            throw error
        }
        return .object(["bytes": .int(Int(size))])
    }

    /// The app's plugin and its manifest as files (files/launcher/plugin), for sd_card.ts loadPlugin.
    private static func onlinePlugin() throws -> JSONValue {
        let dir = LauncherPaths.filesDir().appendingPathComponent("launcher/plugin")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let binary = dir.appendingPathComponent("PPOnline.rel")
        let manifest = dir.appendingPathComponent("PPOnline.json")
        for (resource, ext, out) in [("PPOnline", "rel", binary), ("PPOnline", "json", manifest)] {
            guard let assetURL = Bundle.main.url(forResource: resource, withExtension: ext), let data = try? Data(contentsOf: assetURL) else {
                throw CardError.message("this app was built without Brawl Online's game plugin (\(resource).\(ext))")
            }
            if (try? Data(contentsOf: out)) != data { try data.write(to: out) }
        }
        return .object(["binary": .string(binary.path), "manifest": .string(manifest.path)])
    }

    // --- HTTP ----------------------------------------------------------------------------------------------------

    private static func url(_ raw: String) throws -> String {
        guard raw.hasPrefix("https://") || raw.hasPrefix("http://") else { throw CardError.message("not a web address: \(raw)") }
        return raw
    }

    /// Bytes first..last of the file at url: a 206 with exactly those bytes (a 200 only when that is the whole
    /// file). A request that fails is asked again, more slowly each time (pack.ts httpRangeFetch).
    static func fetch(_ job: Job, _ urlString: String, _ first: Int64, _ last: Int64) throws -> Data {
        var lastError: Error?
        for attempt in 0..<8 {
            try job.check()
            do {
                guard let u = URL(string: urlString) else { throw CardError.message("not a web address: \(urlString)") }
                var request = URLRequest(url: u)
                request.setValue("bytes=\(first)-\(last)", forHTTPHeaderField: "Range")
                request.setValue("BrawlOnline-iOS", forHTTPHeaderField: "User-Agent")
                request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
                request.timeoutInterval = 20
                let (data, status, _) = try syncRequestWithHeaders(request)
                guard status == 206 || status == 200 else { throw CardError.message("The download server answered \(status).") }
                let want = Int(last - first + 1)
                if status == 200 {
                    guard first == 0 else { throw CardError.message("The download server does not answer partial requests.") }
                    guard data.count >= want else { throw CardError.message("The download server sent less than was asked for.") }
                    return data.subdata(in: data.startIndex..<(data.startIndex + want))
                }
                guard data.count == want else { throw CardError.message("The download server sent less than was asked for.") }
                return data
            } catch let e as CardError {
                if job.stopped() { throw CardError.cancelled }
                if case .message(let m) = e, m.contains("partial requests") { throw e }
                lastError = e
            } catch {
                if job.stopped() { throw CardError.cancelled }
                lastError = error
            }
            Thread.sleep(forTimeInterval: min(15, 0.5 * pow(2, Double(attempt))))
        }
        throw lastError ?? CardError.message("unknown error")
    }

    private static func syncRequestWithHeaders(_ request: URLRequest) throws -> (Data, Int, [String: String]) {
        var result: Result<(Data, Int, [String: String]), Error> = .failure(CardError.message("no answer"))
        let sem = DispatchSemaphore(value: 0)
        URLSession.shared.dataTask(with: request) { data, response, error in
            if let error {
                result = .failure(error)
            } else {
                let http = response as? HTTPURLResponse
                var headers: [String: String] = [:]
                if let fields = http?.allHeaderFields {
                    for (k, v) in fields {
                        if let ks = k as? String, let vs = v as? String { headers[ks] = vs }
                    }
                }
                result = .success((data ?? Data(), http?.statusCode ?? 0, headers))
            }
            sem.signal()
        }.resume()
        sem.wait()
        switch result {
        case .success(let v): return v
        case .failure(let e): throw e
        }
    }

    // --- small things ---------------------------------------------------------------------------------------------

    /// Runs work on up to PARALLEL threads; the first failure stops the others and is thrown.
    private static func parallel(_ job: Job, _ items: Int, _ work: @escaping (Int) throws -> Void) throws {
        let threads = min(PARALLEL, items)
        guard threads > 0 else { return }
        let counter = AtomicCounter()
        let errorBox = ErrorBox()
        let group = DispatchGroup()
        let queue = DispatchQueue(label: "net.brawlonline.emissary.cardwork", attributes: .concurrent)
        for _ in 0..<threads {
            group.enter()
            queue.async {
                while let k = counter.next(items) {
                    do {
                        try work(k)
                    } catch {
                        // A worker stopped by another's failure adds nothing; the player's cancel is the error.
                        if case CardError.cancelled = error, job.stop.get(), !job.cancelled.get() {
                            // skip: not the real cause
                        } else {
                            errorBox.setIfNil(error)
                        }
                        job.stop.set()
                        break
                    }
                }
                group.leave()
            }
        }
        group.wait()
        if let e = errorBox.error { throw e }
    }

    /// pack.ts chunkHash: the first 16 bytes of the SHA-256.
    private static func chunkHash(_ data: Data, _ at: Int, _ length: Int) -> Data {
        let slice = data.subdata(in: (data.startIndex + at)..<(data.startIndex + at + length))
        return Data(SHA256.hash(data: slice).prefix(HASH))
    }

    private static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private static func hex(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    private static func u16(_ b: Data, _ o: Int) -> Int {
        let i = b.startIndex + o
        return Int(b[i]) | (Int(b[i + 1]) << 8)
    }

    private static func u32(_ b: Data, _ o: Int) -> Int64 {
        let i = b.startIndex + o
        return Int64(b[i]) | (Int64(b[i + 1]) << 8) | (Int64(b[i + 2]) << 16) | (Int64(b[i + 3]) << 24)
    }

    private static func u64(_ b: Data, _ o: Int) -> Int64 {
        u32(b, o) | (u32(b, o + 4) << 32)
    }

    /// A zlib-wrapped stream (2-byte header + raw deflate + Adler-32 trailer, as Python's zlib.compress makes): the
    /// header is dropped and the rest decoded as raw deflate (the Compression framework has no zlib-header support,
    /// and the trailing checksum is not needed to decode).
    private static func inflate(_ data: Data, raw: Bool, max: Int64) throws -> Data {
        let input = raw ? data : data.subdata(in: (data.startIndex + 2)..<data.endIndex)
        var out = Data()
        // A placeholder, non-null value: compression_stream_init below fully sets up `state`, and dst/src
        // ptr+size are assigned before every process call, so what's here initially is never read.
        var stream = compression_stream(dst_ptr: UnsafeMutablePointer<UInt8>(bitPattern: 1)!, dst_size: 0,
                                         src_ptr: UnsafePointer<UInt8>(bitPattern: 1)!, src_size: 0, state: nil)
        guard compression_stream_init(&stream, COMPRESSION_STREAM_DECODE, COMPRESSION_ZLIB) == COMPRESSION_STATUS_OK else {
            throw CardError.message("The game's file list is damaged.")
        }
        defer { compression_stream_destroy(&stream) }
        let bufSize = 1 << 16
        var buffer = [UInt8](repeating: 0, count: bufSize)
        var failed = false
        input.withUnsafeBytes { (inPtr: UnsafeRawBufferPointer) in
            stream.src_ptr = inPtr.bindMemory(to: UInt8.self).baseAddress!
            stream.src_size = inPtr.count
            while true {
                let status: compression_status = buffer.withUnsafeMutableBufferPointer { outBuf -> compression_status in
                    stream.dst_ptr = outBuf.baseAddress!
                    stream.dst_size = bufSize
                    return compression_stream_process(&stream, Int32(COMPRESSION_STREAM_FINALIZE.rawValue))
                }
                let produced = bufSize - stream.dst_size
                if produced > 0 { out.append(buffer, count: produced) }
                if Int64(out.count) > max { failed = true; return }
                if status == COMPRESSION_STATUS_END { return }
                if status == COMPRESSION_STATUS_ERROR { failed = true; return }
                if produced == 0 { return }
            }
        }
        guard !failed else { throw CardError.message("The game's file list is damaged.") }
        return out
    }

    /// A raw-deflated piece of known size at most `max`.
    private static func inflateRaw(_ data: Data, _ at: Int, _ length: Int, _ max: Int) throws -> Data {
        let base = data.startIndex + at
        let available = min(length + 1, data.endIndex - base)
        var input = data.subdata(in: base..<(base + available))
        if input.count < length + 1 { input.append(0) }
        var out = Data(count: max)
        let got = out.withUnsafeMutableBytes { dstPtr -> Int in
            input.withUnsafeBytes { srcPtr -> Int in
                compression_decode_buffer(dstPtr.bindMemory(to: UInt8.self).baseAddress!, max,
                                           srcPtr.bindMemory(to: UInt8.self).baseAddress!, input.count, nil, COMPRESSION_ZLIB)
            }
        }
        guard got > 0 else { throw CardError.message("A part of the download is damaged.") }
        return got == max ? out : out.subdata(in: out.startIndex..<(out.startIndex + got))
    }

    // --- raw file I/O: pread/pwrite (not seek+read/write) so concurrent workers never race on a shared file --------
    // --- position, the way Java's FileChannel positional read/write is safe for concurrent callers. ----------------

    private static func openReadWrite(_ path: String) throws -> Int32 {
        let fd = open(path, O_RDWR | O_CREAT, 0o644)
        guard fd >= 0 else { throw CardError.message("cannot open \(path)") }
        return fd
    }

    private static func openReadOnly(_ path: String) throws -> Int32 {
        let fd = open(path, O_RDONLY)
        guard fd >= 0 else { throw CardError.message("cannot open \(path)") }
        return fd
    }

    private static func readFully(_ fd: Int32, _ out: inout Data, _ length: Int, _ position: Int64) {
        readFully(fd, &out, 0, length, position)
    }

    /// Past the file's end: zeros.
    private static func readFully(_ fd: Int32, _ out: inout Data, _ at: Int, _ length: Int, _ position: Int64) {
        out.withUnsafeMutableBytes { (ptr: UnsafeMutableRawBufferPointer) in
            guard let base = ptr.baseAddress?.advanced(by: at) else { return }
            var got = 0
            while got < length {
                let n = pread(fd, base.advanced(by: got), length - got, off_t(position) + off_t(got))
                if n <= 0 {
                    memset(base.advanced(by: got), 0, length - got)
                    return
                }
                got += n
            }
        }
    }

    private static func writeFully(_ fd: Int32, _ data: Data, _ length: Int, _ position: Int64) {
        data.withUnsafeBytes { (ptr: UnsafeRawBufferPointer) in
            guard let base = ptr.baseAddress else { return }
            var written = 0
            while written < length {
                let n = pwrite(fd, base.advanced(by: written), length - written, off_t(position) + off_t(written))
                if n <= 0 { return }
                written += n
            }
        }
    }
}

enum CardError: Error, CustomStringConvertible {
    case message(String)
    case cancelled

    var description: String {
        switch self {
        case .message(let s): return s
        case .cancelled: return "cancelled"
        }
    }
}

/// A running card job: its progress to the page (a few times a second, and each phase's end), and its cancel.
final class Job {
    let bridge: LauncherBridge
    let id: String
    /// The player's cancel.
    let cancelled = CancelFlag()
    /// A parallel worker failed: the others stop.
    let stop = CancelFlag()
    private var lastEmit: TimeInterval = 0
    private let progressLock = NSLock()

    init(bridge: LauncherBridge, id: String) {
        self.bridge = bridge
        self.id = id
        GameCards.registerCancel(id, cancelled)
    }

    func check() throws {
        if cancelled.get() || stop.get() { throw CardError.cancelled }
    }

    func stopped() -> Bool { cancelled.get() || stop.get() }

    func progress(_ phase: String, _ done: Int64, _ total: Int64) {
        progressLock.lock()
        let now = Date().timeIntervalSince1970
        if done < total && now - lastEmit < 0.25 { progressLock.unlock(); return }
        lastEmit = now
        progressLock.unlock()
        bridge.emit("android:cardProgress", .object([
            "job": .string(id), "phase": .string(phase),
            "done": .int(Int(min(done, total))), "total": .int(Int(total)),
        ]))
    }
}

final class CancelFlag {
    private var value = false
    private let lock = NSLock()
    func set() { lock.lock(); value = true; lock.unlock() }
    func get() -> Bool { lock.lock(); defer { lock.unlock() }; return value }
}

private final class AtomicCounter {
    private var value = 0
    private let lock = NSLock()
    func next(_ limit: Int) -> Int? {
        lock.lock(); defer { lock.unlock() }
        guard value < limit else { return nil }
        let v = value
        value += 1
        return v
    }
}

private final class AtomicInt64 {
    private var value: Int64 = 0
    private let lock = NSLock()
    func add(_ delta: Int64) -> Int64 {
        lock.lock(); defer { lock.unlock() }
        value += delta
        return value
    }
}

private final class ErrorBox {
    private var value: Error?
    private let lock = NSLock()
    func setIfNil(_ e: Error) {
        lock.lock(); defer { lock.unlock() }
        if value == nil { value = e }
    }
    var error: Error? {
        lock.lock(); defer { lock.unlock() }
        return value
    }
}

/// A streaming raw-deflate decoder (Apple's Compression framework): GameCards's own copy of ProjectPlusDownload's
/// private InflateStream, for unpacking a game's card out of the makers' zip piece by piece as it comes off disk.
private final class InflateStream {
    // A placeholder, non-null value: compression_stream_init below fully sets up `state`, and dst/src ptr+size
    // are assigned before every process call, so what's here initially is never read.
    private var stream = compression_stream(dst_ptr: UnsafeMutablePointer<UInt8>(bitPattern: 1)!, dst_size: 0,
                                             src_ptr: UnsafePointer<UInt8>(bitPattern: 1)!, src_size: 0, state: nil)

    init() throws {
        let status = compression_stream_init(&stream, COMPRESSION_STREAM_DECODE, COMPRESSION_ZLIB)
        guard status == COMPRESSION_STATUS_OK else { throw CardError.message("cannot start the inflater") }
    }

    func process(_ input: Data) throws -> Data {
        var output = Data()
        try input.withUnsafeBytes { (inPtr: UnsafeRawBufferPointer) in
            stream.src_ptr = inPtr.bindMemory(to: UInt8.self).baseAddress!
            stream.src_size = input.count
            let bufferSize = 1 << 18
            var buffer = [UInt8](repeating: 0, count: bufferSize)
            while stream.src_size > 0 {
                let status: compression_status = buffer.withUnsafeMutableBufferPointer { outBuf -> compression_status in
                    stream.dst_ptr = outBuf.baseAddress!
                    stream.dst_size = bufferSize
                    return compression_stream_process(&stream, 0)
                }
                let produced = bufferSize - stream.dst_size
                if produced > 0 { output.append(buffer, count: produced) }
                if status == COMPRESSION_STATUS_ERROR { throw CardError.message("bad card data") }
                if status == COMPRESSION_STATUS_END { break }
                if produced == 0 && stream.src_size == 0 { break }
            }
        }
        return output
    }

    func end() { compression_stream_destroy(&stream) }
}
