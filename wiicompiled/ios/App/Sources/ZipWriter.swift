import Foundation

/// A minimal ZIP writer (store method only, no compression): all this app needs is a handful of small text files in
/// the logs zip (android:logsZip, downloadLogs), and Foundation has no zip API of its own. Compressing them isn't
/// worth a dependency; any unzip tool reads a "stored" entry the same as a deflated one.
struct ZipWriter {
    private var data = Data()
    private var central = Data()
    private var count: UInt16 = 0

    mutating func add(_ name: String, _ contents: Data) {
        let nameBytes = Array(name.utf8)
        let crc = ZipWriter.crc32(contents)
        let size = UInt32(truncatingIfNeeded: contents.count)
        let offset = UInt32(truncatingIfNeeded: data.count)

        var local = Data()
        local.append(le32(0x04034b50))  // local file header signature
        local.append(le16(20))          // version needed
        local.append(le16(0))           // flags
        local.append(le16(0))           // method: stored
        local.append(le16(0))           // mod time
        local.append(le16(0))           // mod date
        local.append(le32(crc))
        local.append(le32(size))        // compressed size
        local.append(le32(size))        // uncompressed size
        local.append(le16(UInt16(truncatingIfNeeded: nameBytes.count)))
        local.append(le16(0))           // extra field length
        local.append(contentsOf: nameBytes)
        data.append(local)
        data.append(contents)

        var entry = Data()
        entry.append(le32(0x02014b50))  // central directory header signature
        entry.append(le16(20))          // version made by
        entry.append(le16(20))          // version needed
        entry.append(le16(0))           // flags
        entry.append(le16(0))           // method: stored
        entry.append(le16(0))           // mod time
        entry.append(le16(0))           // mod date
        entry.append(le32(crc))
        entry.append(le32(size))
        entry.append(le32(size))
        entry.append(le16(UInt16(truncatingIfNeeded: nameBytes.count)))
        entry.append(le16(0))           // extra field length
        entry.append(le16(0))           // file comment length
        entry.append(le16(0))           // disk number start
        entry.append(le16(0))           // internal attributes
        entry.append(le32(0))           // external attributes
        entry.append(le32(offset))
        entry.append(contentsOf: nameBytes)
        central.append(entry)
        count += 1
    }

    func finalized() -> Data {
        var out = data
        let centralOffset = UInt32(truncatingIfNeeded: out.count)
        out.append(central)
        var end = Data()
        end.append(le32(0x06054b50))  // end of central directory signature
        end.append(le16(0))           // disk number
        end.append(le16(0))           // disk with central directory
        end.append(le16(count))
        end.append(le16(count))
        end.append(le32(UInt32(truncatingIfNeeded: central.count)))
        end.append(le32(centralOffset))
        end.append(le16(0))           // comment length
        out.append(end)
        return out
    }

    private func le16(_ v: UInt16) -> Data { withUnsafeBytes(of: v.littleEndian) { Data($0) } }
    private func le32(_ v: UInt32) -> Data { withUnsafeBytes(of: v.littleEndian) { Data($0) } }

    private static let table: [UInt32] = (0...255).map { i -> UInt32 in
        var c = UInt32(i)
        for _ in 0..<8 { c = (c & 1 != 0) ? (0xEDB8_8320 ^ (c >> 1)) : (c >> 1) }
        return c
    }

    static func crc32(_ data: Data) -> UInt32 {
        var crc: UInt32 = 0xFFFF_FFFF
        for byte in data {
            crc = table[Int((crc ^ UInt32(byte)) & 0xFF)] ^ (crc >> 8)
        }
        return crc ^ 0xFFFF_FFFF
    }
}
