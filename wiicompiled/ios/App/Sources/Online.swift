import Foundation

/// Brawl Online on iOS: what the desktop launcher does before it starts EmissaryRecomp for Play
/// (brawlonline.net launcher/src/dolphin/emissary/launch.ts), done by the app itself, as on Android (Online.java) -
/// just the card/save/account file-layout pieces ProjectPlusDownload/Setup need; sign-in and match history are not
/// ported yet (docs/ios.md step 4, once the core is linked in).
enum Online {
    static let netplayCodeset = "/Project+/NETPLAY.GCT"
    static let geckoConfig = "/Project+/gc.txt"
    static let offlineCodeset = "/Project+/RSBE01.GCT"
    static let plugin = "/Project+/pf/plugins/PPOnline.rel"

    static var userDir: URL { GameActivity.dataDir.appendingPathComponent("User") }
    static var userJson: URL { userDir.appendingPathComponent("Online/user.json") }
    /// The template holds title/00010000/52534245 (Brawl's save) under NetplaySave.
    static var netplaySave: URL { GameActivity.dataDir.appendingPathComponent("NetplaySave") }
    /// Project+'s launcher DOLs, where the desktop launcher puts them for its Dolphin (User/Launcher). Not used on
    /// iOS (no Dolphin), but ProjectPlusDownload.launcherDols still writes here for parity / a future Dolphin host.
    static var dolphinLaunchers: URL { userDir.appendingPathComponent("Launcher") }
    static var card: URL { GameActivity.dataDir.appendingPathComponent("sd.raw") }
    /// Written when an imported card has the plugin and the netplay codeset (the card's check is slow to repeat).
    static var onlineCardMarker: URL { GameActivity.dataDir.appendingPathComponent("sd.raw.online") }

    static func hasOnlineCard() -> Bool {
        FileManager.default.fileExists(atPath: card.path) && FileManager.default.fileExists(atPath: onlineCardMarker.path)
    }

    static func hasNetplaySave() -> Bool {
        var isDir: ObjCBool = false
        let path = netplaySave.appendingPathComponent("title/00010000/52534245").path
        return FileManager.default.fileExists(atPath: path, isDirectory: &isDir) && isDir.boolValue
    }

    /// After a card is imported: whether it is Brawl Online's (the plugin and the netplay codeset on it).
    /// Remembered in onlineCardMarker.
    @discardableResult
    static func checkCard() throws -> Bool {
        try? FileManager.default.removeItem(at: onlineCardMarker)
        guard FileManager.default.fileExists(atPath: card.path) else { return false }
        let image = try Fat32Image(path: card)
        defer { image.close() }
        guard let pluginData = try image.readFile(plugin), try image.readFile(netplayCodeset) != nil else { return false }
        try? "plugin \(pluginData.count) bytes\n".write(to: onlineCardMarker, atomically: true, encoding: .utf8)
        return true
    }

    static func deleteRecursively(_ url: URL) {
        try? FileManager.default.removeItem(at: url)
    }
}
