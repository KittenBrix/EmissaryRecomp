import Foundation
import Security

/// Settings' network check on iOS (launcher/src/main/network_diagnostics.ts `runNetworkDiagnostics`), the iOS twin
/// of Android's NetworkDiagnostics.java: the public address and NAT type from one UDP socket's mapping as two STUN
/// servers on different machines see it (the same toward both is a normal NAT, else symmetric). UPnP and NAT-PMP
/// are both UNKNOWN rather than attempted, for two different reasons neither of which is "not implemented yet":
/// - UPnP's SSDP discovery is multicast, which needs the `com.apple.developer.networking.multicast` entitlement (a
///   restricted one Apple grants case by case) - without it, the send itself is refused by the OS.
/// - NAT-PMP needs the gateway's address, and iOS has no public API for it at all: Android's equivalent
///   (ConnectivityManager's LinkProperties/RouteInfo) has no counterpart here, and the usual Darwin trick of asking
///   a PF_ROUTE routing socket (RTM_GET) doesn't apply either - `<net/route.h>` isn't even in the iOS SDK (checked:
///   only macOS's SDK has it). There's no way to reach a gateway address to ask without one.
/// CGNAT needs a traceroute, which an app cannot send: UNKNOWN, as on Android.
enum NetworkDiagnostics {
    private static let stunServers: [(String, UInt16)] = [("stun.l.google.com", 19302), ("stun.cloudflare.com", 3478)]
    private static let timeoutMs: Int32 = 1800

    static func run() -> JSONValue {
        let natResult = natType()
        return .object([
            "address": .string(natResult.address),
            "natType": .string(natResult.natType),
            "portMapping": .object(["upnp": .string("UNKNOWN"), "natpmp": .string("UNKNOWN")]),
            "cgnat": .string("UNKNOWN"),
        ])
    }

    // MARK: - STUN (RFC 5389): NAT type from the mapped address two different STUN servers see

    private static func natType() -> (address: String, natType: String) {
        guard let ip1 = resolveIPv4(stunServers[0].0), let ip2 = resolveIPv4(stunServers[1].0),
              let socket = openUDPSocket() else {
            return ("", "FAILED")
        }
        defer { close(socket) }
        guard let m1 = stunRequest(socket, ip1, stunServers[0].1), let m2 = stunRequest(socket, ip2, stunServers[1].1) else {
            return ("", "FAILED")
        }
        if ip1 == ip2 { return (m1.0, "UNKNOWN") }
        return (m1.0, (m1 == m2) ? "NORMAL" : "SYMMETRIC")
    }

    /// A STUN binding request; the XOR-MAPPED-ADDRESS (or MAPPED-ADDRESS) of the answer, as (address, port).
    private static func stunRequest(_ socket: Int32, _ host: String, _ port: UInt16) -> (String, UInt16)? {
        var txn = [UInt8](repeating: 0, count: 12)
        _ = SecRandomCopyBytes(kSecRandomDefault, 12, &txn)
        var req = [UInt8]()
        req.append(contentsOf: withUnsafeBytes(of: UInt16(0x0001).bigEndian) { Array($0) })
        req.append(contentsOf: withUnsafeBytes(of: UInt16(0).bigEndian) { Array($0) })
        req.append(contentsOf: withUnsafeBytes(of: UInt32(0x2112_A442).bigEndian) { Array($0) })
        req.append(contentsOf: txn)

        for _ in 0..<2 {
            guard sendTo(socket, req, host, port) else { continue }
            guard let (buf, _) = receiveFrom(socket, 512) else { continue }
            guard let answer = parseStunResponse(buf, expecting: txn) else { continue }
            return answer
        }
        return nil
    }

    private static func parseStunResponse(_ data: [UInt8], expecting txn: [UInt8]) -> (String, UInt16)? {
        guard data.count >= 20 else { return nil }
        let messageType = UInt16(data[0]) << 8 | UInt16(data[1])
        guard messageType == 0x0101 else { return nil }
        let length = Int(UInt16(data[2]) << 8 | UInt16(data[3]))
        guard Array(data[8..<20]) == txn else { return nil }
        var pos = 20
        let end = min(20 + length, data.count)
        while pos + 4 <= end {
            let type = Int(UInt16(data[pos]) << 8 | UInt16(data[pos + 1]))
            let len = Int(UInt16(data[pos + 2]) << 8 | UInt16(data[pos + 3]))
            let valueStart = pos + 4
            let next = valueStart + ((len + 3) & ~3)
            if (type == 0x0020 || type == 0x0001), len >= 8, valueStart + 8 <= data.count, data[valueStart + 1] == 0x01 {
                var port = Int(UInt16(data[valueStart + 2]) << 8 | UInt16(data[valueStart + 3]))
                var addr = Array(data[(valueStart + 4)..<(valueStart + 8)])
                if type == 0x0020 {
                    port ^= 0x2112
                    let cookie: [UInt8] = [0x21, 0x12, 0xA4, 0x42]
                    for i in 0..<4 { addr[i] ^= cookie[i] }
                }
                return (addr.map(String.init).joined(separator: "."), UInt16(port))
            }
            pos = min(next, end)
        }
        return nil
    }

    // MARK: - small socket helpers

    private static func openUDPSocket() -> Int32? {
        let fd = socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return nil }
        var tv = timeval(tv_sec: Int(timeoutMs / 1000), tv_usec: Int32((timeoutMs % 1000) * 1000))
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        return fd
    }

    private static func resolveIPv4(_ host: String) -> String? {
        var hints = addrinfo(ai_flags: 0, ai_family: AF_INET, ai_socktype: SOCK_DGRAM, ai_protocol: 0,
                              ai_addrlen: 0, ai_canonname: nil, ai_addr: nil, ai_next: nil)
        var result: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(host, nil, &hints, &result) == 0, let info = result else { return nil }
        defer { freeaddrinfo(result) }
        guard let addr = info.pointee.ai_addr else { return nil }
        let sin = addr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
        var bytes = sin.sin_addr.s_addr
        return withUnsafeBytes(of: &bytes) { Array($0) }.map(String.init).joined(separator: ".")
    }

    private static func sendTo(_ socket: Int32, _ bytes: [UInt8], _ host: String, _ port: UInt16) -> Bool {
        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        guard inet_pton(AF_INET, host, &addr.sin_addr) == 1 else { return false }
        let sent = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                sendto(socket, bytes, bytes.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        return sent == bytes.count
    }

    private static func receiveFrom(_ socket: Int32, _ maxLength: Int) -> ([UInt8], sockaddr_in)? {
        var buf = [UInt8](repeating: 0, count: maxLength)
        var addr = sockaddr_in()
        var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let n = withUnsafeMutablePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                recvfrom(socket, &buf, maxLength, 0, sa, &addrLen)
            }
        }
        guard n > 0 else { return nil }
        return (Array(buf[0..<n]), addr)
    }
}
