import Foundation

/// Just enough FAT32 to read a file out of an SD card image (Dolphin's sd.raw), and to write one into an existing
/// folder of it: the image may start with a partition table (MBR) or directly with the volume. The iOS twin of
/// Android's Fat32Image.java. Used to take Project+'s Gecko codes (RSBE01.GCT, GC.TXT) off the card, since the
/// runtime reads codes beside an sd.raw from UserData/Codes, and to put Brawl Online's plugin on P+'s card
/// (ProjectPlusDownload), as the launcher's sd_card.ts does.
final class Fat32Image {
    private let handle: FileHandle
    private var base: UInt64 = 0  // the volume's offset in the image: 0 until the partition table has been read
    private let fatOffset, dataOffset, rootCluster, fatSize, clusterCount: UInt64
    private let clusterSize: Int
    private let fats: Int
    private let bytesPerSector: Int
    private let fsInfoSector: Int

    enum Fat32Error: Error, CustomStringConvertible {
        case message(String)
        var description: String { if case let .message(s) = self { return s } else { return "" } }
    }

    init(path: URL, writable: Bool = false) throws {
        guard let h = writable ? try? FileHandle(forUpdating: path) : try? FileHandle(forReadingFrom: path) else {
            throw Fat32Error.message("cannot open \(path.path)")
        }
        handle = h
        base = 0
        var sector = try Fat32Image.readAt(handle, 0, 512)
        let isVolume = String(data: sector.subdata(in: 0x52..<0x57), encoding: .ascii) == "FAT32"
        var start: UInt64 = 0
        if !isVolume, sector[0x1FE] == 0x55, sector[0x1FF] == 0xAA {
            start = UInt64(Fat32Image.u32(sector, 0x1C6)) * 512
        }
        base = start
        // The partition's own boot sector (its first, past the MBR when there is one).
        sector = try Fat32Image.readAt(handle, start, 512)
        guard String(data: sector.subdata(in: 0x52..<0x57), encoding: .ascii) == "FAT32" else {
            handle.closeFile()
            throw Fat32Error.message("not a FAT32 SD card image")
        }
        bytesPerSector = Int(Fat32Image.u16(sector, 11))
        let sectorsPerCluster = Int(sector[13])
        let reserved = Int(Fat32Image.u16(sector, 14))
        fats = Int(sector[16])
        fatSize = UInt64(Fat32Image.u32(sector, 36))
        rootCluster = UInt64(Fat32Image.u32(sector, 44))
        fsInfoSector = Int(Fat32Image.u16(sector, 48))
        clusterSize = bytesPerSector * sectorsPerCluster
        fatOffset = UInt64(reserved) * UInt64(bytesPerSector)
        dataOffset = UInt64(reserved + fats * Int(fatSize)) * UInt64(bytesPerSector)
        let totalSectorsShort = UInt64(Fat32Image.u16(sector, 19))
        let totalSectors = totalSectorsShort != 0 ? totalSectorsShort : UInt64(Fat32Image.u32(sector, 32))
        clusterCount = min((totalSectors - UInt64(reserved) - UInt64(fats) * fatSize) / UInt64(sectorsPerCluster),
                            fatSize * UInt64(bytesPerSector) / 4 - 2)
    }

    func close() { handle.closeFile() }

    /// The file at path ("/Project+/RSBE01.GCT", any case), or nil.
    func readFile(_ path: String) throws -> Data? {
        var cluster = rootCluster
        var size: Int64 = -1
        for part in path.split(separator: "/") {
            guard let entry = try find(dirCluster: cluster, name: String(part)) else { return nil }
            cluster = entry.cluster
            size = entry.size
        }
        if size < 0 || size > (64 << 20) { return nil }
        var out = Data(count: Int(size))
        var at = 0
        var c = cluster
        while at < out.count && c >= 2 && c < 0x0FFFFFF8 {
            let n = min(clusterSize, out.count - at)
            let block = try read(dataOffset + (c - 2) * UInt64(clusterSize), n)
            out.replaceSubrange(at..<(at + n), with: block)
            at += n
            c = try next(c)
        }
        return at == out.count ? out : nil
    }

    private struct Entry {
        var cluster: UInt64
        var size: Int64
        var entryAt: UInt64
        var nameAt: UInt64
    }

    /// {first cluster, size, offset of its entry, offset of its first long-name entry (or its entry's)} of name in
    /// the directory at dirCluster.
    private func find(dirCluster: UInt64, name: String) throws -> Entry? {
        var longName = ""
        var longStart: UInt64 = .max
        var c = dirCluster
        while c >= 2 && c < 0x0FFFFFF8 {
            let dir = try read(dataOffset + (c - 2) * UInt64(clusterSize), clusterSize)
            var i = 0
            while i + 32 <= dir.count {
                let first = Int(dir[i])
                if first == 0 { return nil }
                if first == 0xE5 { longName = ""; i += 32; continue }
                if dir[i + 11] == 0x0F {
                    var chars = [UInt8](repeating: 0, count: 26)
                    chars.replaceSubrange(0..<10, with: dir[(i + 1)..<(i + 11)])
                    chars.replaceSubrange(10..<22, with: dir[(i + 14)..<(i + 26)])
                    chars.replaceSubrange(22..<26, with: dir[(i + 28)..<(i + 32)])
                    var units = [UInt16](repeating: 0, count: 13)
                    for u in 0..<13 { units[u] = UInt16(chars[u * 2]) | (UInt16(chars[u * 2 + 1]) << 8) }
                    var part = String(decoding: units, as: UTF16.self)
                    if let nul = part.firstIndex(of: "\0") { part = String(part[part.startIndex..<nul]) }
                    if (first & 0x40) != 0 {
                        longName = ""
                        longStart = dataOffset + (c - 2) * UInt64(clusterSize) + UInt64(i)
                    }
                    longName = part + longName
                    i += 32
                    continue
                }
                var entryName = longName
                let entryAt = dataOffset + (c - 2) * UInt64(clusterSize) + UInt64(i)
                let nameAt = entryName.isEmpty ? entryAt : longStart
                longName = ""
                if entryName.isEmpty {
                    let base8 = (String(bytes: dir[i..<(i + 8)], encoding: .isoLatin1) ?? "")
                        .trimmingCharacters(in: .whitespaces)
                    let ext = (String(bytes: dir[(i + 8)..<(i + 11)], encoding: .isoLatin1) ?? "")
                        .trimmingCharacters(in: .whitespaces)
                    entryName = ext.isEmpty ? base8 : base8 + "." + ext
                }
                if (dir[i + 11] & 0x08) != 0 || entryName.caseInsensitiveCompare(name) != .orderedSame {
                    i += 32
                    continue
                }
                let cluster = (UInt64(Fat32Image.u16(dir, i + 20)) << 16) | UInt64(Fat32Image.u16(dir, i + 26))
                return Entry(cluster: cluster, size: Int64(Fat32Image.u32(dir, i + 28)), entryAt: entryAt, nameAt: nameAt)
            }
            c = try next(c)
        }
        return nil
    }

    /// Writes data as the file at path ("/Project+/pf/plugins/PPOnline.rel"), whose folder must exist: a file
    /// already there under that name is replaced. The name is kept as given (a long name, with a short one beside
    /// it).
    func writeFile(_ path: String, _ data: Data) throws {
        let parts = path.split(separator: "/")
        guard let nameSub = parts.last else { throw Fat32Error.message("empty path") }
        let name = String(nameSub)
        var dir = rootCluster
        for part in parts.dropLast() {
            guard let entry = try find(dirCluster: dir, name: String(part)) else {
                throw Fat32Error.message("no folder \(part) on the SD card")
            }
            dir = entry.cluster
        }
        if let old = try find(dirCluster: dir, name: name) {
            try freeChain(old.cluster)
            let from = old.nameAt <= old.entryAt && old.entryAt - old.nameAt <= 20 * 32 ? old.nameAt : old.entryAt
            var at = from
            while at <= old.entryAt {
                try writeAt(at, Data([0xE5]))
                at += 32
            }
        }
        let clusters = max(1, (data.count + clusterSize - 1) / clusterSize)
        let chain = try allocate(clusters)
        for k in 0..<chain.count {
            var block = Data(count: clusterSize)
            let start = k * clusterSize
            let n = min(clusterSize, data.count - start)
            if n > 0 { block.replaceSubrange(0..<n, with: data[start..<(start + n)]) }
            try writeAt(dataOffset + (chain[k] - 2) * UInt64(clusterSize), block)
            try setFat(chain[k], k + 1 < chain.count ? UInt32(chain[k + 1]) : 0x0FFFFFFF)
        }
        guard name.count <= 13 else { throw Fat32Error.message("name too long: \(name)") }
        let short = try shortName(dir: dir, name: name)
        var entries = Data(count: 64)
        var sum: UInt8 = 0
        for b in short { sum = ((sum & 1) << 7) &+ ((sum & 0xff) >> 1) &+ b }
        entries[0] = 0x41
        entries[11] = 0x0F
        entries[13] = sum
        let slots = [1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30]
        let nameChars = Array(name.utf16)
        for k in 0..<13 {
            let ch: UInt16 = k < nameChars.count ? nameChars[k] : (k == nameChars.count ? 0 : 0xFFFF)
            entries[slots[k]] = UInt8(ch & 0xff)
            entries[slots[k] + 1] = UInt8((ch >> 8) & 0xff)
        }
        entries.replaceSubrange(32..<43, with: short)
        entries[32 + 11] = 0x20  // archive
        let now = Calendar(identifier: .gregorian).dateComponents(
            in: TimeZone.current, from: Date())
        let time = (UInt16(now.hour ?? 0) << 11) | (UInt16(now.minute ?? 0) << 5) | (UInt16(now.second ?? 0) / 2)
        let date = (UInt16(max(0, (now.year ?? 1980) - 1980)) << 9) | (UInt16(now.month ?? 1) << 5) | UInt16(now.day ?? 1)
        for at in [14, 22] { Fat32Image.put16(&entries, 32 + at, time) }
        for at in [16, 18, 24] { Fat32Image.put16(&entries, 32 + at, date) }
        Fat32Image.put16(&entries, 32 + 20, UInt16((chain[0] >> 16) & 0xFFFF))
        Fat32Image.put16(&entries, 32 + 26, UInt16(chain[0] & 0xFFFF))
        Fat32Image.put32(&entries, 32 + 28, UInt32(data.count))
        try writeAt(try freeSlots(dir: dir, count: 2), entries)
        if fsInfoSector > 0 && fsInfoSector < 0xFFFF {
            let info = UInt64(fsInfoSector) * UInt64(bytesPerSector)
            let sig = try read(info, 4)
            if Fat32Image.u32(sig, 0) == 0x41615252 {
                var counts = Data(count: 8)
                Fat32Image.put32(&counts, 0, UInt32(try freeClusters()))
                Fat32Image.put32(&counts, 4, 0xFFFFFFFF)
                try writeAt(info + 488, counts)
            }
        }
        try handle.synchronize()
    }

    /// A short name for name that no other entry in the folder has ("PPONLINE.REL", else "PPONLI~1.REL"...).
    private func shortName(dir: UInt64, name: String) throws -> Data {
        let dot = name.lastIndex(of: ".")
        let stem = Fat32Image.clean(dot != nil ? String(name[name.startIndex..<dot!]) : name)
        let ext = Fat32Image.clean(dot != nil ? String(name[name.index(after: dot!)...]) : "")
        for n in 0..<100 {
            var s8 = stem
            if n > 0 || s8.count > 8 {
                let tail = "~\(max(1, n))"
                s8 = String(s8.prefix(max(0, 8 - tail.count))) + tail
            }
            let candidate = ext.isEmpty ? s8 : s8 + "." + String(ext.prefix(3))
            if try find(dirCluster: dir, name: candidate) != nil { continue }
            var out = Data(repeating: 0x20, count: 11)
            let a = Array(s8.utf8), b = Array(ext.utf8)
            out.replaceSubrange(0..<min(8, a.count), with: a.prefix(8))
            out.replaceSubrange(8..<(8 + min(3, b.count)), with: b.prefix(3))
            return out
        }
        throw Fat32Error.message("no short name for \(name)")
    }

    private static func clean(_ s: String) -> String {
        var out = ""
        for ch in s.uppercased() {
            if ch.isASCII && (ch.isLetter || ch.isNumber || "!#$%&'()-@^_`{}~".contains(ch)) { out.append(ch) }
        }
        return out.isEmpty ? "FILE" : out
    }

    /// The offset of count free entries in a row in the folder; it grows by a cluster when it has none.
    private func freeSlots(dir: UInt64, count: Int) throws -> UInt64 {
        var last = dir
        var c = dir
        while c >= 2 && c < 0x0FFFFFF8 {
            last = c
            let block = try read(dataOffset + (c - 2) * UInt64(clusterSize), clusterSize)
            var run = 0
            var i = 0
            while i + 32 <= block.count {
                let first = Int(block[i])
                if first == 0 {
                    if i - run * 32 + count * 32 <= block.count {
                        return dataOffset + (c - 2) * UInt64(clusterSize) + UInt64(i - run * 32)
                    }
                    // No room before the cluster's end: the end-of-folder mark (0x00) would hide entries put in
                    // the next one from every reader, so the rest of this one becomes free entries (0xE5).
                    var j = i
                    while j + 32 <= block.count {
                        try writeAt(dataOffset + (c - 2) * UInt64(clusterSize) + UInt64(j), Data([0xE5]))
                        j += 32
                    }
                    break
                }
                run = first == 0xE5 ? run + 1 : 0
                if run == count {
                    return dataOffset + (c - 2) * UInt64(clusterSize) + UInt64(i - (count - 1) * 32)
                }
                i += 32
            }
            c = try next(c)
        }
        let added = try allocate(1)[0]
        try writeAt(dataOffset + (added - 2) * UInt64(clusterSize), Data(count: clusterSize))
        try setFat(added, 0x0FFFFFFF)
        try setFat(last, UInt32(added))
        return dataOffset + (added - 2) * UInt64(clusterSize)
    }

    /// count free clusters (marked used only as the caller chains them).
    private func allocate(_ count: Int) throws -> [UInt64] {
        var out: [UInt64] = []
        let chunk: UInt64 = 64 * 1024
        var first: UInt64 = 2
        while first < clusterCount + 2 && out.count < count {
            let n = Int(min(chunk / 4, clusterCount + 2 - first))
            let fat = try read(fatOffset + first * 4, n * 4)
            var k = 0
            while k < n && out.count < count {
                if (Fat32Image.u32(fat, k * 4) & 0x0FFFFFFF) == 0 { out.append(first + UInt64(k)) }
                k += 1
            }
            first += chunk / 4
        }
        guard out.count >= count else { throw Fat32Error.message("the SD card is full") }
        return out
    }

    private func freeClusters() throws -> Int {
        var free = 0
        let chunk: UInt64 = 64 * 1024
        var first: UInt64 = 2
        while first < clusterCount + 2 {
            let n = Int(min(chunk / 4, clusterCount + 2 - first))
            let fat = try read(fatOffset + first * 4, n * 4)
            for k in 0..<n where (Fat32Image.u32(fat, k * 4) & 0x0FFFFFFF) == 0 { free += 1 }
            first += chunk / 4
        }
        return free
    }

    private func freeChain(_ cluster: UInt64) throws {
        var c = cluster
        while c >= 2 && c < 0x0FFFFFF8 {
            let following = try next(c)
            try setFat(c, 0)
            c = following
        }
    }

    /// Sets a cluster's FAT entry in every copy of the FAT (its top four bits kept).
    private func setFat(_ cluster: UInt64, _ value: UInt32) throws {
        for k in 0..<fats {
            let at = fatOffset + UInt64(k) * fatSize * UInt64(bytesPerSector) + cluster * 4
            let old = Fat32Image.u32(try read(at, 4), 0)
            var b = Data(count: 4)
            Fat32Image.put32(&b, 0, (old & 0xF0000000) | (value & 0x0FFFFFFF))
            try writeAt(at, b)
        }
    }

    private func writeAt(_ offset: UInt64, _ data: Data) throws {
        handle.seek(toFileOffset: base + offset)
        handle.write(data)
    }

    private func next(_ cluster: UInt64) throws -> UInt64 {
        UInt64(Fat32Image.u32(try read(fatOffset + cluster * 4, 4), 0) & 0x0FFFFFFF)
    }

    private func read(_ offset: UInt64, _ count: Int) throws -> Data {
        try Fat32Image.readAt(handle, base + offset, count)
    }

    private static func readAt(_ handle: FileHandle, _ offset: UInt64, _ count: Int) throws -> Data {
        handle.seek(toFileOffset: offset)
        guard let data = handle.readData(ofLength: count) as Data?, data.count == count else {
            throw Fat32Error.message("short read at \(offset)")
        }
        return data
    }

    private static func u16(_ b: Data, _ o: Int) -> UInt16 {
        let i = b.startIndex + o
        return UInt16(b[i]) | (UInt16(b[i + 1]) << 8)
    }

    private static func u32(_ b: Data, _ o: Int) -> UInt32 {
        let i = b.startIndex + o
        return UInt32(b[i]) | (UInt32(b[i + 1]) << 8) | (UInt32(b[i + 2]) << 16) | (UInt32(b[i + 3]) << 24)
    }

    private static func put16(_ b: inout Data, _ o: Int, _ v: UInt16) {
        b[b.startIndex + o] = UInt8(v & 0xff)
        b[b.startIndex + o + 1] = UInt8((v >> 8) & 0xff)
    }

    private static func put32(_ b: inout Data, _ o: Int, _ v: UInt32) {
        for k in 0..<4 { b[b.startIndex + o + k] = UInt8((v >> (8 * k)) & 0xff) }
    }
}
