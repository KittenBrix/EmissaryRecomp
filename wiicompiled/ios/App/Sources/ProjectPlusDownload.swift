import Foundation
import Compression
import CryptoKit

/// Gets Brawl Online's SD card on the phone, without a Mac: what the desktop launcher does at its first Play
/// (brawlonline.net launcher/src/dolphin/install/pplus_release.ts, then sd_card.ts). The iOS twin of Android's
/// ProjectPlusDownload.java.
///
/// 1. From Project+'s own release (the launcher's pinned one, `release`), only the two things the game needs:
///    `user/Wii/sd.raw` (P+'s SD card) and `Sys/NetplaySave/` (the Brawl save template). They are read out of the
///    1.85 GB zip with HTTP ranges, the card inflated as it arrives (no copy of the zip is kept, and a dropped
///    connection carries on from where it stopped). The zip's directory is checked against its pinned sha256, and
///    every file against its CRC-32 in that directory.
/// 2. Brawl Online's game plugin (PPOnline.rel, shipped in the app bundle beside the launcher, checked against its
///    PPOnline.json) written onto the card at `/Project+/pf/plugins/PPOnline.rel`.
///
/// The card then is Documents/sd.raw (adoptCard).
enum ProjectPlusDownload {
    static let release = "v3.2.1"
    private static let urlZip = URL(string: "https://github.com/Project-Plus-Development-Team/Project-Plus-Dolphin/"
        + "releases/download/v3.2.1/Project%2B.v3.2.1.Netplay.Windows.zip")!
    private static let zipSize: UInt64 = 1_854_400_373
    private static let directoryOffset: UInt64 = 1_854_241_868
    private static let directorySize = 158_483
    private static let directorySHA256 = "56becf48efd9d600822a63244a1be7248a5cf14cdbb37d4af8263aa4739e998e"
    private static let cardEntry = "user/Wii/sd.raw"
    private static let savePrefix = "Sys/NetplaySave/"
    /// What Dolphin boots for Project+ (the desktop launcher's <User>/Launcher/, pplus_release.ts). Not used on iOS
    /// yet (no Dolphin), kept for parity with Android's launcherDols.
    static let launcherDolNames = ["user/Launcher/Project+ Netplay Launcher.dol", "user/Launcher/Project+ Offline Launcher.dol"]
    static let pluginAsset = "PPOnline.rel", pluginManifestAsset = "PPOnline.json"

    /// Bytes downloaded and written, about: the card's compressed size, and the card.
    static let downloadBytes: Int64 = 1_829_086_447, cardBytes: Int64 = 2_097_152_000

    typealias Progress = (_ text: String, _ done: Int64, _ total: Int64) -> Void

    struct DownloadError: Error, CustomStringConvertible {
        let description: String
        init(_ s: String) { description = s }
    }

    private struct Entry {
        var name: String
        var method: Int
        var crc: UInt32
        var compressedSize: Int64
        var size: Int64
        var headerOffset: UInt64
    }

    /// Whether the app bundle has the plugin to put on the card.
    static func available() -> Bool {
        Bundle.main.url(forResource: "PPOnline", withExtension: "rel") != nil
    }

    /// Gets the card and the save template, and puts the plugin on the card. Returns the card's path (not yet in
    /// place: caller calls adoptCard next).
    static func run(progress: Progress, cancel: @escaping () -> Bool) throws -> URL {
        let plugin = try loadPlugin()
        let data = GameActivity.dataDir
        let partial = data.appendingPathComponent("sd.raw.partial")
        let already = (try? FileManager.default.attributesOfItem(atPath: partial.path)[.size] as? Int64) ?? 0
        let need = cardBytes + (64 << 20) - already
        if let free = try? FileManager.default.attributesOfFileSystem(forPath: data.path)[.systemFreeSize] as? Int64,
           free < need {
            throw DownloadError("Project+'s SD card needs \(need >> 20) MB free on this device; it has \(free >> 20) MB.")
        }

        progress("Reading Project+ \(release)'s release", 0, 0)
        let directory = try fetch(from: directoryOffset, count: directorySize)
        guard sha256(directory) == directorySHA256 else { throw DownloadError("Project+'s release is not the expected one") }
        let entries = try parseDirectory(directory)
        guard let card = entries.first(where: { $0.name == cardEntry }) else {
            throw DownloadError("Project+'s release has no SD card")
        }
        let save = entries.filter { $0.name.hasPrefix(savePrefix) }
        guard !save.isEmpty else { throw DownloadError("Project+'s release has no save template") }
        let saveStart = save.map(\.headerOffset).min()!
        var saveEnd: UInt64 = 0
        for e in entries where e.headerOffset > saveStart && !e.name.hasPrefix(savePrefix) {
            saveEnd = saveEnd == 0 ? e.headerOffset : min(saveEnd, e.headerOffset)
        }
        if saveEnd == 0 { saveEnd = directoryOffset }

        progress("Getting the netplay save template", 0, 0)
        let span = try fetch(from: saveStart, count: Int(saveEnd - saveStart))
        let saveDir = Online.netplaySave, savePartial = data.appendingPathComponent("NetplaySave.partial")
        Online.deleteRecursively(savePartial)
        for e in save {
            let rel = String(e.name.dropFirst(savePrefix.count))
            if rel.isEmpty || rel.contains("..") || rel.hasPrefix("/") { continue }
            let out = savePartial.appendingPathComponent(rel)
            if e.name.hasSuffix("/") {
                try? FileManager.default.createDirectory(at: out, withIntermediateDirectories: true)
                continue
            }
            let at = Int(e.headerOffset - saveStart)
            let dataAt = at + 30 + Int(u16(span, at + 26)) + Int(u16(span, at + 28))
            guard u32(span, at) == 0x04034b50, dataAt + Int(e.compressedSize) <= span.count else {
                throw DownloadError("bad entry \(e.name)")
            }
            let bytes = try e.method == 0
                ? span.subdata(in: dataAt..<(dataAt + Int(e.compressedSize)))
                : inflate(span.subdata(in: dataAt..<(dataAt + Int(e.compressedSize))), expectedSize: Int(e.size))
            guard bytes.count == e.size, crc32(bytes) == e.crc else { throw DownloadError("damaged: \(e.name)") }
            try? FileManager.default.createDirectory(at: out.deletingLastPathComponent(), withIntermediateDirectories: true)
            try bytes.write(to: out)
        }
        Online.deleteRecursively(saveDir)
        try FileManager.default.moveItem(at: savePartial, to: saveDir)
        guard Online.hasNetplaySave() else { throw DownloadError("the release's save template has no Brawl save") }

        progress("Getting Project+'s launchers for Dolphin", 0, 0)
        try launcherDols(entries, into: Online.dolphinLaunchers)

        try downloadCard(card, into: partial, progress: progress, cancel: cancel)

        progress("Putting Brawl Online's plugin on the SD card", 0, 0)
        do {
            let image = try Fat32Image(path: partial, writable: true)
            defer { image.close() }
            try image.writeFile(Online.plugin, plugin)
        }
        do {
            let image = try Fat32Image(path: partial)
            defer { image.close() }
            guard let back = try image.readFile(Online.plugin), back == plugin else {
                throw DownloadError("the plugin does not read back from the SD card")
            }
            guard try image.readFile(Online.netplayCodeset) != nil else {
                throw DownloadError("the SD card has no netplay codeset")
            }
        }
        return partial
    }

    /// Project+'s launcher DOLs alone (an install from before the app had Dolphin): into dir. Not reachable from
    /// iOS's bridge yet (no Dolphin host), kept for parity with Android.
    static func launcherDols(into dir: URL) throws {
        let directory = try fetch(from: directoryOffset, count: directorySize)
        guard sha256(directory) == directorySHA256 else { throw DownloadError("Project+'s release is not the expected one") }
        try launcherDols(try parseDirectory(directory), into: dir)
    }

    private static func launcherDols(_ entries: [Entry], into dir: URL) throws {
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        for name in launcherDolNames {
            guard let dol = entries.first(where: { $0.name == name }) else {
                throw DownloadError("Project+'s release has no \(name)")
            }
            let local = try fetch(from: dol.headerOffset, count: 30)
            guard u32(local, 0) == 0x04034b50 else { throw DownloadError("bad entry \(name)") }
            let at = 30 + Int(u16(local, 26)) + Int(u16(local, 28))
            let span = try fetch(from: dol.headerOffset, count: at + Int(dol.compressedSize))
            let bytes = try dol.method == 0
                ? span.subdata(in: at..<(at + Int(dol.compressedSize)))
                : inflate(span.subdata(in: at..<(at + Int(dol.compressedSize))), expectedSize: Int(dol.size))
            guard bytes.count == dol.size, crc32(bytes) == dol.crc else { throw DownloadError("damaged: \(name)") }
            let out = dir.appendingPathComponent(String(name.split(separator: "/").last!))
            let partial = URL(fileURLWithPath: out.path + ".partial")
            try bytes.write(to: partial)
            if FileManager.default.fileExists(atPath: out.path) { try? FileManager.default.removeItem(at: out) }
            try FileManager.default.moveItem(at: partial, to: out)
        }
    }

    /// The plugin in the app bundle, checked against its manifest (as the launcher's sd_card.ts loadPlugin does).
    private static func loadPlugin() throws -> Data {
        guard let pluginURL = Bundle.main.url(forResource: "PPOnline", withExtension: "rel"),
              let plugin = try? Data(contentsOf: pluginURL) else {
            throw DownloadError("this app was built without Brawl Online's game plugin (PPOnline.rel)")
        }
        guard let manifestURL = Bundle.main.url(forResource: "PPOnline", withExtension: "json"),
              let manifest = try? Data(contentsOf: manifestURL),
              let json = try? JSONSerialization.jsonObject(with: manifest) as? [String: Any],
              let sha = json["sha256"] as? String else {
            throw DownloadError("the game plugin's manifest is unreadable")
        }
        guard sha.caseInsensitiveCompare(sha256(plugin)) == .orderedSame else {
            throw DownloadError("the game plugin does not match its manifest")
        }
        return plugin
    }

    /// The card, inflated into partial as it arrives. A connection that drops is opened again from the byte it
    /// stopped at (the inflater keeps its place), a few times.
    private static func downloadCard(_ card: Entry, into partial: URL, progress: Progress, cancel: @escaping () -> Bool) throws {
        guard card.method == 8 else { throw DownloadError("unexpected compression for the SD card") }
        let header = try fetch(from: card.headerOffset, count: 30)
        guard u32(header, 0) == 0x04034b50 else { throw DownloadError("bad SD card entry") }
        let start = card.headerOffset + 30 + UInt64(u16(header, 26)) + UInt64(u16(header, 28))
        let end = start + UInt64(card.compressedSize)
        guard FileManager.default.createFile(atPath: partial.path, contents: nil) else {
            throw DownloadError("cannot create \(partial.path)")
        }
        let file = try FileHandle(forWritingTo: partial)
        defer { try? file.close() }
        let stream = try InflateStream()
        defer { stream.end() }
        var crc: UInt32 = 0
        var position = start, written: Int64 = 0, failures = 0, lastShown: UInt64 = 0
        while position < end {
            do {
                // One bounded range at a time: URLSession hands a data task's body over only once all of it has
                // arrived, so asking for the rest of the card at once kept ~1.8 GB in memory, wrote nothing and
                // showed no progress until the end, and a dropped connection started it all over.
                // A pool per range: this runs on a background queue, whose pool drains only when the function
                // returns, so the 16 MB response, its 64 KB slices and the inflater's output (the card is ~1.8 GB
                // compressed, 2 GB inflated) all stayed alive: the footprint climbed about 2 MB per MB
                // downloaded, iOS warned at 1.1 GB and killed the app at about 3.3 GB, at 90% of the download.
                try autoreleasepool {
                let body = try rangeRequestBody(from: position, to: min(end, position + rangeBytes) - 1)
                for chunk in body {
                    if cancel() { throw DownloadError("cancelled") }
                    position += UInt64(chunk.count)
                    let got = try stream.process(chunk)
                    if !got.isEmpty {
                        file.write(got)
                        crc = crc32(got, seed: crc)
                        written += Int64(got.count)
                    }
                    failures = 0
                    if position - lastShown >= (8 << 20) || position == end {
                        lastShown = position
                        progress("Downloading Project+ \(release)'s SD card: \((position - start) >> 20) / "
                            + "\(card.compressedSize >> 20) MB", Int64(position - start), card.compressedSize)
                    }
                }
                }
            } catch let e as DownloadError where e.description == "cancelled" {
                throw e
            } catch {
                failures += 1
                if failures > 8 { throw error }
                Thread.sleep(forTimeInterval: Double(failures))
            }
        }
        if written != card.size || crc != card.crc {
            try? FileManager.default.removeItem(at: partial)
            throw DownloadError("the SD card arrived damaged; try again")
        }
    }

    /// The most of the card one request asks for (downloadCard).
    private static let rangeBytes: UInt64 = 16 << 20

    /// A ranged GET's body (at most `rangeBytes`), in ~64 KB chunks so the caller checks cancel() and reports
    /// progress between them, as Android does reading off the socket.
    private static func rangeRequestBody(from: UInt64, to: UInt64) throws -> [Data] {
        var request = URLRequest(url: urlZip)
        request.setValue("bytes=\(from)-\(to)", forHTTPHeaderField: "Range")
        request.setValue("BrawlOnline-iOS", forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 30
        let (data, status) = try syncRequest(request)
        guard status == 206 else { throw DownloadError("Project+'s release answered HTTP \(status)") }
        var chunks: [Data] = []
        var at = 0
        let chunkSize = 1 << 16
        while at < data.count {
            let n = min(chunkSize, data.count - at)
            chunks.append(data.subdata(in: at..<(at + n)))
            at += n
        }
        return chunks
    }

    private static func fetch(from: UInt64, count: Int) throws -> Data {
        guard count > 0, UInt64(count) + from <= zipSize else { throw DownloadError("outside the release") }
        var lastError: Error?
        for _ in 0..<4 {
            do {
                var request = URLRequest(url: urlZip)
                request.setValue("bytes=\(from)-\(from + UInt64(count) - 1)", forHTTPHeaderField: "Range")
                request.setValue("BrawlOnline-iOS", forHTTPHeaderField: "User-Agent")
                request.timeoutInterval = 30
                let (data, status) = try syncRequest(request)
                guard status == 206 else { throw DownloadError("Project+'s release answered HTTP \(status)") }
                guard data.count == count else { throw DownloadError("short answer from Project+'s release") }
                return data
            } catch {
                lastError = error
            }
        }
        throw lastError ?? DownloadError("unknown error")
    }

    private static func syncRequest(_ request: URLRequest) throws -> (Data, Int) {
        var result: Result<(Data, Int), Error> = .failure(DownloadError("no answer"))
        let sem = DispatchSemaphore(value: 0)
        URLSession.shared.dataTask(with: request) { data, response, error in
            if let error { result = .failure(error) }
            else { result = .success((data ?? Data(), (response as? HTTPURLResponse)?.statusCode ?? 0)) }
            sem.signal()
        }.resume()
        sem.wait()
        switch result {
        case .success(let v): return v
        case .failure(let e): throw e
        }
    }

    /// The zip's central directory: its files (sizes and offsets from Zip64 fields where they are).
    private static func parseDirectory(_ d: Data) throws -> [Entry] {
        var out: [Entry] = []
        var p = 0
        while p + 46 <= d.count, u32(d, p) == 0x02014b50 {
            var method = Int(u16(d, p + 10))
            var crc = u32(d, p + 16)
            var compressedSize = Int64(u32(d, p + 20))
            var size = Int64(u32(d, p + 24))
            let nameLength = Int(u16(d, p + 28)), extraLength = Int(u16(d, p + 30)), commentLength = Int(u16(d, p + 32))
            var headerOffset = UInt64(u32(d, p + 42))
            let nameStart = d.startIndex + p + 46
            let name = String(data: d.subdata(in: nameStart..<(nameStart + nameLength)), encoding: .utf8) ?? ""
            var q = p + 46 + nameLength, endExtra = q + extraLength
            while q + 4 <= endExtra {
                let id = Int(u16(d, q)), extSize = Int(u16(d, q + 2))
                if id == 1 {
                    var b = q + 4
                    if size == 0xFFFFFFFF { size = Int64(u64(d, b)); b += 8 }
                    if compressedSize == 0xFFFFFFFF { compressedSize = Int64(u64(d, b)); b += 8 }
                    if headerOffset == 0xFFFFFFFF { headerOffset = u64(d, b) }
                }
                q += 4 + extSize
            }
            out.append(Entry(name: name, method: method, crc: crc, compressedSize: compressedSize, size: size, headerOffset: headerOffset))
            p += 46 + nameLength + extraLength + commentLength
        }
        guard !out.isEmpty else { throw DownloadError("Project+'s release has no files") }
        return out
    }

    /// One-shot raw-deflate inflate for a small, fully-buffered span (DOLs, the save template's files).
    private static func inflate(_ src: Data, expectedSize: Int) throws -> Data {
        var dst = Data(count: expectedSize)
        let n = dst.withUnsafeMutableBytes { dstPtr -> Int in
            src.withUnsafeBytes { srcPtr -> Int in
                compression_decode_buffer(dstPtr.bindMemory(to: UInt8.self).baseAddress!, expectedSize,
                                           srcPtr.bindMemory(to: UInt8.self).baseAddress!, src.count, nil, COMPRESSION_ZLIB)
            }
        }
        guard n == expectedSize else { throw DownloadError("bad data: inflate produced \(n) of \(expectedSize) bytes") }
        return dst
    }

    static func sha256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private static func u16(_ b: Data, _ o: Int) -> UInt16 {
        let i = b.startIndex + o
        return UInt16(b[i]) | (UInt16(b[i + 1]) << 8)
    }

    private static func u32(_ b: Data, _ o: Int) -> UInt32 {
        let i = b.startIndex + o
        return UInt32(b[i]) | (UInt32(b[i + 1]) << 8) | (UInt32(b[i + 2]) << 16) | (UInt32(b[i + 3]) << 24)
    }

    private static func u64(_ b: Data, _ o: Int) -> UInt64 {
        UInt64(u32(b, o)) | (UInt64(u32(b, o + 4)) << 32)
    }

    /// The card into place as Documents/sd.raw, its codes to Documents/Codes (ProjectPlusSetup).
    static func adoptCard(_ partial: URL) throws -> String {
        let data = GameActivity.dataDir
        let image = data.appendingPathComponent("sd.raw")
        var codes: Data?, gcTxt: Data?
        do {
            let card = try Fat32Image(path: partial)
            defer { card.close() }
            codes = try card.readFile("/Project+/RSBE01.GCT")
            gcTxt = try card.readFile("/Project+/GC.TXT")
        } catch {
            try? FileManager.default.removeItem(at: partial)
            throw error
        }
        try? FileManager.default.removeItem(at: image)
        try FileManager.default.moveItem(at: partial, to: image)
        let codesDir = data.appendingPathComponent("Codes")
        Online.deleteRecursively(codesDir)
        let online = (try? Online.checkCard()) ?? false
        guard let codes else {
            return "SD card imported. It has no Project+/RSBE01.GCT, so no codes are installed."
        }
        try FileManager.default.createDirectory(at: codesDir, withIntermediateDirectories: true)
        try codes.write(to: codesDir.appendingPathComponent("RSBE01.gct"))
        if let gcTxt { try gcTxt.write(to: codesDir.appendingPathComponent("gc.txt")) }
        return online ? "Brawl Online's SD card imported (Project+ with the online plugin)."
                       : "SD card imported with Project+'s codes. It has no Brawl Online plugin, so it plays offline only."
    }
}

/// A streaming raw-deflate decoder (Apple's Compression framework), for the card: too big to buffer compressed or
/// decompressed in memory at once.
private final class InflateStream {
    // A placeholder, non-null value: compression_stream_init below fully sets up `state`, and dst/src ptr+size
    // are assigned before every process call, so what's here initially is never read. (Newer SDKs no longer
    // synthesize a zero-arg init for this C struct.)
    private var stream = compression_stream(dst_ptr: UnsafeMutablePointer<UInt8>(bitPattern: 1)!, dst_size: 0,
                                             src_ptr: UnsafePointer<UInt8>(bitPattern: 1)!, src_size: 0, state: nil)

    init() throws {
        let status = compression_stream_init(&stream, COMPRESSION_STREAM_DECODE, COMPRESSION_ZLIB)
        guard status == COMPRESSION_STATUS_OK else { throw ProjectPlusDownload.DownloadError("cannot start the inflater") }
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

                if status == COMPRESSION_STATUS_ERROR {
                    throw ProjectPlusDownload.DownloadError("bad SD card data")
                }
                if status == COMPRESSION_STATUS_END { break }
                if produced == 0 && stream.src_size == 0 { break }
            }
        }
        return output
    }

    func end() { compression_stream_destroy(&stream) }
}

// CRC-32 (zip/PNG polynomial), table-based, matching java.util.zip.CRC32.
private let crcTable: [UInt32] = {
    (0...255).map { i -> UInt32 in
        var c = UInt32(i)
        for _ in 0..<8 { c = (c & 1) != 0 ? 0xEDB88320 ^ (c >> 1) : c >> 1 }
        return c
    }
}()

private func crc32(_ data: Data, seed: UInt32 = 0) -> UInt32 {
    var crc = seed ^ 0xFFFFFFFF
    for b in data { crc = crcTable[Int((crc ^ UInt32(b)) & 0xff)] ^ (crc >> 8) }
    return crc ^ 0xFFFFFFFF
}
