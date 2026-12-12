import Foundation
import CryptoKit
import CommonCrypto

/// A Wii disc image (.iso, .ciso or a single-file .wbfs): decodes the container, decrypts the data partition and
/// extracts it to the layout the game reads (sys/ and files/). The iOS twin of Android's WiiDisc.java (itself a
/// port of the desktop launcher's WiiDisc.cs), reading through a FileHandle so it works on a file chosen with
/// UIDocumentPickerViewController.
final class WiiDisc {
    struct DiscError: Error, CustomStringConvertible {
        let description: String
        init(_ s: String) { description = s }
    }

    typealias Progress = (_ done: Int, _ total: Int, _ path: String) throws -> Void

    static let game = "RSBE01"
    private static let commonKey = hex("EBE42A225E8593E448D9C5457381AAF7")
    private static let cluster = 0x8000, clusterData = 0x7C00

    private let disc: DiscContainer
    private let titleKey: Data
    private let dataBase: UInt64
    private let dataPartition: UInt64
    private var cachedCluster: Int64 = -1
    private var cachedPlain = Data()
    /// The data partition's H3 table (one SHA-1 per 2 MiB group of clusters), checked against its TMD.
    private let h3: Data

    /// NTSC-U Brawl's game data, Rev 1 and Rev 2 (launcher/src/dolphin/brawl_disc.ts BRAWL_NTSC_U_GAME_DATA): the
    /// SHA-1 of "game-data-v1\n", the game ID, the data partition's offset (8 bytes, big endian) and its TMD. The
    /// H3 table matches the TMD, and every cluster this reads is checked against the H3 table (readData), so a
    /// disc whose game data is one of these and whose extraction finished is the retail disc, byte for byte.
    private static let retailGameData = [
        "0d79fc54ef81e223b65eb8d4b1854643fc677554",  // NTSC-U Rev 1
        "e6ae2404f96cff10be1c4dda8559001c3a7dfd34",  // NTSC-U Rev 2
    ]
    let gameData: String
    let gameId: String
    let revision: Int
    let title: String

    init(fileHandle: FileHandle) throws {
        disc = try DiscContainer.open(fileHandle)
        let header = try disc.read(0, 0x60)
        gameId = String(data: header.prefix(6), encoding: .ascii) ?? ""
        revision = Int(header[header.startIndex + 7])
        var titleRaw = String(data: header.subdata(in: (header.startIndex + 0x20)..<(header.startIndex + 0x60)), encoding: .ascii) ?? ""
        while titleRaw.hasSuffix("\0") || titleRaw.hasSuffix(" ") { titleRaw.removeLast() }
        title = titleRaw
        guard gameId.range(of: "^[0-9A-Z]{6}$", options: .regularExpression) != nil else {
            throw DiscError("This file is not a Wii disc image.")
        }

        // Partition table: four groups of (count, table offset >> 2); type 0 is the game data.
        var partition: Int64 = -1
        var g = 0
        while g < 4 && partition < 0 {
            let group = try disc.read(0x40000 + UInt64(g) * 8, 8)
            let count = WiiDisc.u32(group, 0), table = UInt64(WiiDisc.u32(group, 4))
            var i: UInt64 = 0
            while i < count && i < 64 {
                let entry = try disc.read((table << 2) + i * 8, 8)
                if WiiDisc.u32(entry, 4) == 0 {
                    partition = Int64(WiiDisc.u32(entry, 0) << 2)
                    break
                }
                i += 1
            }
            g += 1
        }
        guard partition >= 0 else { throw DiscError("The image has no game data partition.") }
        dataPartition = UInt64(partition)

        let ticket = try disc.read(dataPartition, 0x2C0)
        guard ticket[ticket.startIndex + 0x1F1] == 0 else { throw DiscError("Only discs using common key 0 are supported.") }
        let iv = ticket.subdata(in: (ticket.startIndex + 0x1DC)..<(ticket.startIndex + 0x1E4)) + Data(count: 8)
        titleKey = try WiiDisc.decryptCBC(key: WiiDisc.commonKey, iv: iv, data: ticket.subdata(
            in: (ticket.startIndex + 0x1BF)..<(ticket.startIndex + 0x1BF + 16)))
        dataBase = dataPartition + (UInt64(WiiDisc.u32(ticket, 0x2B8)) << 2)

        // The TMD's first content is the data, its hash the H3 table's SHA-1 (Dolphin's CheckH3TableIntegrity).
        let tmdSize = UInt64(WiiDisc.u32(ticket, 0x2A4)), tmdOff = UInt64(WiiDisc.u32(ticket, 0x2A8)) << 2
        guard tmdSize >= 0x1F4 + 20, tmdSize <= 0x10000 else { throw DiscError("The disc's TMD is damaged.") }
        let tmd = try disc.read(dataPartition + tmdOff, Int(tmdSize))
        h3 = try disc.read(dataPartition + (UInt64(WiiDisc.u32(ticket, 0x2B4)) << 2), 0x18000)
        let h3Hash = Data(Insecure.SHA1.hash(data: h3))
        guard h3Hash == tmd.subdata(in: (tmd.startIndex + 0x1F4)..<(tmd.startIndex + 0x1F4 + 20)) else {
            throw DiscError("The disc's hash table does not match its TMD: the image is damaged or modified.")
        }
        var gd = Insecure.SHA1()
        gd.update(data: "game-data-v1\n".data(using: .ascii)!)
        gd.update(data: gameId.data(using: .ascii)!)
        var be = dataPartition.bigEndian
        gd.update(data: Data(bytes: &be, count: 8))
        gd.update(data: tmd)
        gameData = gd.finalize().map { String(format: "%02x", $0) }.joined()

        let boot = try readData(0, 0x20)
        guard String(data: boot.prefix(6), encoding: .ascii) == gameId, WiiDisc.u32(boot, 0x18) == 0x5D1C9EA3 else {
            throw DiscError("The partition did not decrypt correctly; the image is damaged or not a plain Wii disc.")
        }
    }

    /// "" when this is a disc the game runs (Brawl USA; revisions 1 and 2 differ by one byte the build accounts for).
    func problem() -> String {
        if gameId != WiiDisc.game {
            return "That is \(gameId) (\(title)), not Super Smash Bros. Brawl for the USA (RSBE01). Only that disc works."
        }
        if revision != 1 && revision != 2 {
            return "That is Super Smash Bros. Brawl USA revision \(revision); revisions 1 and 2 work."
        }
        if !WiiDisc.retailGameData.contains(gameData) {
            return "That Brawl disc image is not an unmodified retail disc (game data \(gameData.prefix(8))): every "
                + "player needs the same data for online play. Use a clean dump of your disc."
        }
        return ""
    }

    /// The data partition's ticket.bin, tmd.bin and cert.bin (its header, not encrypted), written beside sys/ and
    /// files/: with them the folder is Dolphin's extracted Wii disc (DiscIO/DirectoryBlob.cpp), so the app's
    /// EmissaryRecomp boots the disc this import made (sys/main.dol) instead of needing the image again.
    func writePartitionFiles(_ outDir: URL) throws {
        let header = try disc.read(dataPartition, 0x2C0)
        let tmdSize = UInt64(WiiDisc.u32(header, 0x2A4)), tmdOff = UInt64(WiiDisc.u32(header, 0x2A8)) << 2
        let certSize = UInt64(WiiDisc.u32(header, 0x2AC)), certOff = UInt64(WiiDisc.u32(header, 0x2B0)) << 2
        guard tmdSize > 0, tmdSize <= 0x10000, certSize > 0, certSize <= 0x10000 else {
            throw DiscError("The data partition's TMD or certificates are not where its header says.")
        }
        try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)
        try header.prefix(0x2A4).write(to: outDir.appendingPathComponent("ticket.bin"))
        try (try disc.read(dataPartition + tmdOff, Int(tmdSize))).write(to: outDir.appendingPathComponent("tmd.bin"))
        try (try disc.read(dataPartition + certOff, Int(certSize))).write(to: outDir.appendingPathComponent("cert.bin"))
    }

    private struct Entry { let path: String; let offset: UInt64; let size: Int64 }

    /// Writes sys/ and files/ under outDir. Returns the number of files written.
    @discardableResult
    func extract(outDir: URL, progress: Progress) throws -> Int {
        let boot = try readData(0, 0x440)
        let dolOff = UInt64(WiiDisc.u32(boot, 0x420)) << 2, fstOff = UInt64(WiiDisc.u32(boot, 0x424)) << 2
        let fstSize = Int64(WiiDisc.u32(boot, 0x428)) << 2
        let dolHeader = try readData(dolOff, 0x100)
        var dolSize: Int64 = 0
        for i in 0..<18 where WiiDisc.u32(dolHeader, 0x90 + 4 * i) != 0 {
            dolSize = max(dolSize, Int64(WiiDisc.u32(dolHeader, 4 * i)) + Int64(WiiDisc.u32(dolHeader, 0x90 + 4 * i)))
        }
        let apl = try readData(0x2440, 0x20)
        let aplSize: Int64 = 0x20 + Int64(WiiDisc.u32(apl, 0x14)) + Int64(WiiDisc.u32(apl, 0x18))
        guard fstSize >= 12, fstSize <= (16 << 20) else { throw DiscError("the disc's file table is damaged") }
        let fst = try readData(fstOff, Int(fstSize))
        let entries = Int64(WiiDisc.u32(fst, 8))
        guard entries >= 1, entries * 12 <= Int64(fst.count) else { throw DiscError("the disc's file table is damaged") }

        var files: [Entry] = []
        try WiiDisc.walk(fst, Int(entries), 1, Int(entries), "files", 0, &files)

        let root = outDir.standardizedFileURL.path + "/"
        let total = files.count + 5
        var done = 0
        var all: [Entry] = [
            Entry(path: "sys/boot.bin", offset: 0, size: 0x440),
            Entry(path: "sys/bi2.bin", offset: 0x440, size: 0x2000),
            Entry(path: "sys/apploader.img", offset: 0x2440, size: aplSize),
            Entry(path: "sys/main.dol", offset: dolOff, size: dolSize),
            Entry(path: "sys/fst.bin", offset: fstOff, size: fstSize),
        ]
        all.append(contentsOf: files)
        for e in all {
            // Thousands of files, each writing in 1 MiB steps: drain per file, same reason as readData's own pool.
            try autoreleasepool {
                try progress(done, total, e.path)
                let file = outDir.appendingPathComponent(e.path)
                guard file.standardizedFileURL.path.hasPrefix(root) else {
                    throw DiscError("the disc's file table has an unsafe file name")
                }
                try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
                FileManager.default.createFile(atPath: file.path, contents: nil)
                let out = try FileHandle(forWritingTo: file)
                defer { try? out.close() }
                var o: Int64 = 0
                while o < e.size {
                    let n = Int(min(1 << 20, e.size - o))
                    out.write(try readData(e.offset + UInt64(o), n))
                    o += Int64(n)
                }
                done += 1
            }
        }
        try progress(done, total, "")
        return done
    }

    private static func walk(_ fst: Data, _ entries: Int, _ start: Int, _ end: Int, _ dir: String, _ depth: Int,
                              _ out: inout [Entry]) throws {
        guard depth <= 32 else { throw DiscError("the disc's file table is damaged") }
        let nameBase = entries * 12
        var i = start
        while i < end {
            let b0 = Int(fst[fst.startIndex + i * 12 + 1]), b1 = Int(fst[fst.startIndex + i * 12 + 2])
            let b2 = Int(fst[fst.startIndex + i * 12 + 3])
            let nameOff = (b0 << 16) | (b1 << 8) | b2
            let start2 = nameBase + nameOff
            guard start2 < fst.count else { throw DiscError("the disc's file table is damaged") }
            var nameEnd = -1
            var k = start2
            while k < fst.count {
                if fst[fst.startIndex + k] == 0 { nameEnd = k; break }
                k += 1
            }
            guard nameEnd >= 0 else { throw DiscError("the disc's file table is damaged") }
            let name = String(data: fst.subdata(in: (fst.startIndex + start2)..<(fst.startIndex + nameEnd)), encoding: .utf8) ?? ""
            guard !name.isEmpty, name != ".", name != "..",
                  name.range(of: "[/\\\\:\\x00-\\x1f]", options: .regularExpression) == nil else {
                throw DiscError("the disc's file table has an unsafe file name")
            }
            let a = UInt64(WiiDisc.u32(fst, i * 12 + 4)), b = Int64(WiiDisc.u32(fst, i * 12 + 8))
            if fst[fst.startIndex + i * 12] != 0 {
                guard b > Int64(i), b <= Int64(end) else { throw DiscError("the disc's file table is damaged") }
                try walk(fst, entries, i + 1, Int(b), dir + "/" + name, depth + 1, &out)
                i = Int(b)
            } else {
                out.append(Entry(path: dir + "/" + name, offset: a << 2, size: b))
                i += 1
            }
        }
    }

    /// Bytes of the decrypted data partition.
    private func readData(_ off: UInt64, _ count: Int) throws -> Data {
        var dst = Data(count: count)
        var written = 0
        var thrown: Error?
        while written < count {
            // One disc extraction runs this loop ~2.6e5 times (once per 32 KiB cluster, across a ~8 GiB disc);
            // without draining here, every bridged Data/NSData this makes (FileHandle, subdata, CommonCrypto)
            // piles up in the enclosing autorelease pool until DiscImport.run returns, ballooning to several GiB
            // and getting the app jetsam-killed (seen on device: a `per-process-limit` JetsamEvent mid-"Verifying").
            autoreleasepool {
                do {
                    let ci = Int64((off + UInt64(written)) / UInt64(WiiDisc.clusterData))
                    let o = Int((off + UInt64(written)) % UInt64(WiiDisc.clusterData))
                    if ci != cachedCluster {
                        let raw = try disc.read(dataBase + UInt64(ci) * UInt64(WiiDisc.cluster), WiiDisc.cluster)
                        let iv = raw.subdata(in: (raw.startIndex + 0x3D0)..<(raw.startIndex + 0x3E0))
                        let plain = try WiiDisc.decryptCBC(key: titleKey, iv: iv, data: raw.subdata(
                            in: (raw.startIndex + 0x400)..<(raw.startIndex + 0x400 + WiiDisc.clusterData)))
                        let hashes = try WiiDisc.decryptCBC(key: titleKey, iv: Data(count: 16), data: raw.subdata(
                            in: raw.startIndex..<(raw.startIndex + 0x400)))
                        try checkCluster(ci, hashes, plain)
                        cachedPlain = plain
                        cachedCluster = ci
                    }
                    let n = min(count - written, WiiDisc.clusterData - o)
                    dst.replaceSubrange(written..<(written + n), with: cachedPlain.subdata(
                        in: (cachedPlain.startIndex + o)..<(cachedPlain.startIndex + o + n)))
                    written += n
                } catch {
                    thrown = error
                }
            }
            if let thrown { throw thrown }
        }
        return dst
    }

    /// A cluster's data against its hashes, up to the H3 table: its 31 1 KiB blocks against its H0 table, the H0
    /// table against its subgroup's H1 table, that against the group's H2 table, and that against the H3 table.
    /// A changed or unreadable byte anywhere in the game's data fails here.
    private func checkCluster(_ ci: Int64, _ hashes: Data, _ plain: Data) throws {
        var ok = true
        var b = 0
        while b < 31 && ok {
            ok = Data(Insecure.SHA1.hash(data: plain.subdata(in: (plain.startIndex + b * 0x400)..<(plain.startIndex + b * 0x400 + 0x400))))
                == hashes.subdata(in: (hashes.startIndex + b * 20)..<(hashes.startIndex + b * 20 + 20))
            b += 1
        }
        if ok {
            let h0 = Data(Insecure.SHA1.hash(data: hashes.subdata(in: hashes.startIndex..<(hashes.startIndex + 0x26C))))
            ok = h0 == hashes.subdata(in: (hashes.startIndex + 0x280 + Int(ci % 8) * 20)..<(hashes.startIndex + 0x280 + Int(ci % 8) * 20 + 20))
        }
        if ok {
            let h1 = Data(Insecure.SHA1.hash(data: hashes.subdata(in: (hashes.startIndex + 0x280)..<(hashes.startIndex + 0x280 + 0xA0))))
            ok = h1 == hashes.subdata(in: (hashes.startIndex + 0x340 + Int(ci / 8 % 8) * 20)..<(hashes.startIndex + 0x340 + Int(ci / 8 % 8) * 20 + 20))
        }
        let group = Int(ci / 64)
        if ok {
            let h2 = Data(Insecure.SHA1.hash(data: hashes.subdata(in: (hashes.startIndex + 0x340)..<(hashes.startIndex + 0x340 + 0xA0))))
            ok = group * 20 + 20 <= h3.count && h2 == h3.subdata(in: (h3.startIndex + group * 20)..<(h3.startIndex + group * 20 + 20))
        }
        if !ok {
            throw DiscError(String(format: "The disc image is damaged or modified at 0x%llX: its data fails the "
                + "disc's own hashes. Use a clean dump of your disc.", dataBase + UInt64(ci) * UInt64(WiiDisc.cluster)))
        }
    }

    private static func decryptCBC(key: Data, iv: Data, data: Data) throws -> Data {
        var out = Data(count: data.count + kCCBlockSizeAES128)
        let outCapacity = out.count
        var outLength = 0
        let status = out.withUnsafeMutableBytes { outPtr -> CCCryptorStatus in
            data.withUnsafeBytes { dataPtr -> CCCryptorStatus in
                key.withUnsafeBytes { keyPtr -> CCCryptorStatus in
                    iv.withUnsafeBytes { ivPtr -> CCCryptorStatus in
                        CCCrypt(CCOperation(kCCDecrypt), CCAlgorithm(kCCAlgorithmAES), CCOptions(0),
                                keyPtr.baseAddress, key.count, ivPtr.baseAddress,
                                dataPtr.baseAddress, data.count,
                                outPtr.baseAddress, outCapacity, &outLength)
                    }
                }
            }
        }
        guard status == kCCSuccess else { throw DiscError("AES: status \(status)") }
        return out.prefix(outLength)
    }

    private static func u32(_ b: Data, _ o: Int) -> UInt32 {
        let i = b.startIndex + o
        return (UInt32(b[i]) << 24) | (UInt32(b[i + 1]) << 16) | (UInt32(b[i + 2]) << 8) | UInt32(b[i + 3])
    }

    private static func hex(_ s: String) -> Data {
        var out = Data()
        var i = s.startIndex
        while i < s.endIndex {
            let j = s.index(i, offsetBy: 2)
            out.append(UInt8(s[i..<j], radix: 16)!)
            i = j
        }
        return out
    }

    func close() { disc.close() }
}

/// The raw (still encrypted) disc bytes behind each container format.
private class DiscContainer {
    fileprivate let file: FileHandle
    init(file: FileHandle) throws { self.file = file }

    static func open(_ file: FileHandle) throws -> DiscContainer {
        let magic = try DiscContainer.readFully(file, 0, 4)
        let m = String(data: magic, encoding: .ascii) ?? ""
        let le = magic.withUnsafeBytes { $0.load(as: UInt32.self) }
        // Dolphin's compressed formats and NKit images are the usual reason a dump is refused: say how to fix it.
        if m == "RVZ\u{01}" || m == "WIA\u{01}" || le == 0xB10BC001 {
            throw WiiDisc.DiscError("This is a Dolphin compressed image (RVZ, WIA or GCZ). In Dolphin, right-click "
                + "the game, choose Convert File, pick ISO, and choose the .iso it makes.")
        }
        let size = file.seekToEndOfFile()
        if size > 0x204 {
            let nkit = try DiscContainer.readFully(file, 0x200, 4)
            if String(data: nkit, encoding: .ascii) == "NKIT" {
                throw WiiDisc.DiscError("This is an NKit image, which leaves out parts of the disc. Restore it to a "
                    + "full ISO with NKit's Restore tool (or Dolphin's Convert File to ISO), then choose that.")
            }
        }
        if m == "WBFS" { return try Wbfs(file: file) }
        if m == "CISO" { return try Ciso(file: file) }
        return try Iso(file: file)
    }

    func read(_ off: UInt64, _ count: Int) throws -> Data {
        var dst = Data(count: count)
        try readInto(off, &dst, 0, count)
        return dst
    }

    func readInto(_ off: UInt64, _ dst: inout Data, _ at: Int, _ count: Int) throws {
        fatalError("abstract")
    }

    static func readFully(_ file: FileHandle, _ off: UInt64, _ count: Int) throws -> Data {
        file.seek(toFileOffset: off)
        guard let data = file.readData(ofLength: count) as Data?, data.count == count else {
            throw WiiDisc.DiscError("Disc image is truncated.")
        }
        return data
    }

    func close() { file.closeFile() }
}

private final class Iso: DiscContainer {
    override func readInto(_ off: UInt64, _ dst: inout Data, _ at: Int, _ count: Int) throws {
        let data = try DiscContainer.readFully(file, off, count)
        dst.replaceSubrange(at..<(at + count), with: data)
    }
}

/// CISO: 0x8000-byte header ("CISO", block size LE, one byte per block: 1 = stored), then the stored blocks.
private final class Ciso: DiscContainer {
    private let blockSize: UInt64
    private let stored: [Int]

    override init(file: FileHandle) throws {
        let h = try DiscContainer.readFully(file, 0, 0x8000)
        let bs = h.subdata(in: (h.startIndex + 4)..<(h.startIndex + 8)).withUnsafeBytes { $0.load(as: UInt32.self) }
        guard bs >= 0x8000, bs % 0x8000 == 0 else { throw WiiDisc.DiscError("Unsupported CISO block size.") }
        blockSize = UInt64(bs)
        var s = [Int](repeating: -1, count: 0x8000 - 8)
        var k = 0
        for i in 0..<s.count where h[h.startIndex + 8 + i] == 1 { s[i] = k; k += 1 }
        stored = s
        try super.init(file: file)
    }

    override func readInto(_ off: UInt64, _ dst: inout Data, _ at: Int, _ count: Int) throws {
        var off = off, at = at, count = count
        while count > 0 {
            let i = Int(off / blockSize), o = off % blockSize
            let n = Int(min(UInt64(count), blockSize - o))
            let idx = i < stored.count ? stored[i] : -1
            if idx < 0 {
                dst.replaceSubrange(at..<(at + n), with: Data(count: n))
            } else {
                dst.replaceSubrange(at..<(at + n), with: try DiscContainer.readFully(file, 0x8000 + UInt64(idx) * blockSize + o, n))
            }
            off += UInt64(n); at += n; count -= n
        }
    }
}

/// WBFS: the first disc slot of a single-file image (split .wbf1 parts can't be opened through the picker).
private final class Wbfs: DiscContainer {
    private let blockSize: UInt64
    private let wlba: [Int]

    override init(file: FileHandle) throws {
        let h = try DiscContainer.readFully(file, 0, 512)
        let hdSec: UInt64 = 1 << h[h.startIndex + 8]
        blockSize = 1 << h[h.startIndex + 9]
        let n = Int(143432 * 2 * 0x8000 / blockSize)
        let table = try DiscContainer.readFully(file, hdSec, 0x100 + n * 2)
        var w = [Int](repeating: 0, count: n)
        for i in 0..<n {
            w[i] = (Int(table[table.startIndex + 0x100 + 2 * i]) << 8) | Int(table[table.startIndex + 0x101 + 2 * i])
        }
        wlba = w
        try super.init(file: file)
    }

    override func readInto(_ off: UInt64, _ dst: inout Data, _ at: Int, _ count: Int) throws {
        var off = off, at = at, count = count
        while count > 0 {
            let i = Int(off / blockSize), o = off % blockSize
            let n = Int(min(UInt64(count), blockSize - o))
            let w = i < wlba.count ? wlba[i] : 0
            if w == 0 {
                dst.replaceSubrange(at..<(at + n), with: Data(count: n))
            } else {
                dst.replaceSubrange(at..<(at + n), with: try DiscContainer.readFully(file, UInt64(w) * blockSize + o, n))
            }
            off += UInt64(n); at += n; count -= n
        }
    }
}
