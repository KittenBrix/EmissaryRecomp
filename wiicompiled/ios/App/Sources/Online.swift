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

    // --- the account: sign-in itself isn't ported yet (needs the accounts API over HTTP - a separate piece),
    // but the rest of prepareLaunch's "is online play ready" plumbing only needs to read what user.json already
    // has, whether that came from a future iOS sign-in flow or (today) nothing at all. ------------------------

    private static let prefsKey = "online.enabled"

    /// user.json's {displayName, connectCode}, or nil when there is no readable account (sign-in not done yet).
    static func account() -> (displayName: String, connectCode: String)? {
        guard let data = try? Data(contentsOf: userJson),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let uid = json["uid"] as? String, !uid.isEmpty,
              let playKey = json["playKey"] as? String, !playKey.isEmpty else { return nil }
        return (json["displayName"] as? String ?? "", json["connectCode"] as? String ?? "")
    }

    static func signedIn() -> Bool { account() != nil }

    static func enabled() -> Bool {
        UserDefaults.standard.object(forKey: prefsKey) == nil ? true : UserDefaults.standard.bool(forKey: prefsKey)
    }

    static func setEnabled(_ on: Bool) { UserDefaults.standard.set(on, forKey: prefsKey) }

    /// What online play still needs, or "" when it can start.
    static func missing() -> String {
        var parts: [String] = []
        if !hasOnlineCard() { parts.append("the Brawl Online SD card") }
        if !hasNetplaySave() { parts.append("the netplay save (NetplaySave)") }
        if !signedIn() { parts.append("a signed-in account") }
        return parts.joined(separator: ", ")
    }

    /// Whether this start plays online: chosen, and everything is there.
    static func active() -> Bool { enabled() && missing().isEmpty }

    // --- prepareLaunch: sets up files/ for this start, online or not, and the launch environment, as
    // launch.ts/prepareEmissaryLaunch does on the desktop and Online.java's prepareLaunch does on Android. Mods
    // (a Project+ mod played on its own card) aren't ported - there's no mod picker on iOS yet - so this is
    // always Online.active()'s plain Project+ case or fully offline. ---------------------------------------

    /// This start's launch.env text (written by the caller to GameActivity.dataDir/"launch.env" - EmissaryBridge
    /// reads it at EmissaryBridge_Run; Os.setenv has no iOS equivalent worth adding since nothing in this
    /// process needs these variables except the engine thread EmissaryBridge_Start spawns, which reads the file
    /// itself before main() looks at getenv).
    static func prepareLaunch(replayComm: String? = nil) throws -> String {
        let online = active()
        let playback = online && replayComm.map { !$0.isEmpty } ?? false
        let boot: URL? = nil  // no mod/Netplay-Launcher boot file support yet - see the comment above.
        try installCodes(online: online, boot: boot)
        try swapNand(online: online)
        var env = "# written by the app at each start (Online.swift)\n"
        // Project+'s card, where the app keeps it (the app's Documents): the engine looks for UserData/sd.raw in
        // its own data folder (Library/Application Support/WiiCompiled), which is not that folder as it is on
        // Android, so it is named here (runtime/src/hle/storage/sd_card.cpp's BRAWL_SD_IMAGE). Without it a start
        // booted plain Brawl, with no card and none of Project+'s codes.
        if hasOnlineCard() { env += "BRAWL_SD_IMAGE=\(card.path)\n" }
        if online {
            try prepareUserFolder()
            try setGameConfig()
            env += "BRAWL_ONLINE_CORE=\(userDir.path)\n"
            env += "BRAWL_SD_VOLATILE_WRITES=1\n"
            env += "BRAWL_ONLINE_SYS_DIR=\(sysDir.path)\n"
            if playback { env += "BRAWL_ONLINE_REPLAY_COMM=\(replayComm!)\n" }
        }
        let debugEnv = GameActivity.engineDir.appendingPathComponent("debug.env")
        if let text = try? String(contentsOf: debugEnv, encoding: .utf8) {
            env += "# from debug.env\n" + text + "\n"
        }
        return env
    }

    static var sysDir: URL { GameActivity.runtimeDir.appendingPathComponent("Sys") }

    /// files/Codes from the card: the netplay codeset online, P+'s own offline; gc.txt, where the code list goes
    /// (geckoConfigOf below). Online.java's mod branch is dropped - no mod support on iOS yet.
    private static func installCodes(online: Bool, boot: URL?) throws {
        guard FileManager.default.fileExists(atPath: card.path) else { return }
        let codeset = online ? "/Project+/NETPLAY.GCT" : offlineCodeset
        // In the engine's own folder (gecko.cpp: UserData/Codes), not dataDir's: they are one folder on Android only.
        let codes = GameActivity.engineDir.appendingPathComponent("Codes")
        let gct: Data?, gc: Data?
        do {
            let image = try Fat32Image(path: card)
            defer { image.close() }
            gct = try image.readFile(codeset)
            gc = online ? try geckoConfigOf(image, boot: boot) : try image.readFile(geckoConfig)
        }
        guard let gct else { return }  // P+'s card without that codeset: leave what is there.
        try FileManager.default.createDirectory(at: codes, withIntermediateDirectories: true)
        try gct.write(to: codes.appendingPathComponent("RSBE01.gct"))
        let gcTxt = codes.appendingPathComponent("gc.txt")
        if let gc { try gc.write(to: gcTxt) } else { try? FileManager.default.removeItem(at: gcTxt) }
    }

    /// The Gecko loader settings for Project+'s codeset, as the game's own launcher finds them: Project+'s own
    /// gc.txt, else the card's /gameconfig.txt. Online.java also falls back to a boot file's built-in text
    /// (vBrawl V4 launchers) when playing a mod; not ported, since there's no mod/boot-file support on iOS yet.
    private static func geckoConfigOf(_ image: Fat32Image, boot: URL?) throws -> Data? {
        for file in ["/Project+/gc.txt", "/gameconfig.txt"] {
            if let data = try image.readFile(file) { return data }
        }
        return nil
    }

    /// Online: the player's NAND moves to NAND.offline (once) and the template is copied in fresh, as the
    /// launcher replaces UserData/NAND before each start. Offline: the online copy goes, the player's comes back.
    private static func swapNand(online: Bool) throws {
        // The engine's own NAND (its log: "using managed NAND root: .../WiiCompiled/NAND"), not dataDir's.
        let data = GameActivity.engineDir
        let nand = data.appendingPathComponent("NAND"), aside = data.appendingPathComponent("NAND.offline")
        let marker = nand.appendingPathComponent(".netplay-save")
        let fm = FileManager.default
        if online {
            if fm.fileExists(atPath: nand.path), !fm.fileExists(atPath: marker.path) {
                if fm.fileExists(atPath: aside.path) {
                    throw LauncherBridgeError.failed("EIO", "\(aside.path) is in the way of the player's saves")
                }
                try fm.moveItem(at: nand, to: aside)
            }
            deleteRecursively(nand)
            try copyTree(netplaySave, nand)
            try "a copy of NetplaySave, replaced at every online start\n".write(to: marker, atomically: true, encoding: .utf8)
        } else if fm.fileExists(atPath: marker.path) {
            deleteRecursively(nand)
            if fm.fileExists(atPath: aside.path) { try fm.moveItem(at: aside, to: nand) }
        }
    }

    /// files/User: the folders the core uses, and Dolphin.ini's [Online] (kept when there is one).
    private static func prepareUserFolder() throws {
        let fm = FileManager.default
        for sub in ["Config", "Online", "Logs", "Replays"] {
            try fm.createDirectory(at: userDir.appendingPathComponent(sub), withIntermediateDirectories: true)
        }
        // Logs/dolphin.log, as the launcher's LOGGING_CONFIG_ARGS give every Play (netplay_args.ts).
        try """
        [Options]
        WriteToFile = True
        WriteToConsole = False
        Verbosity = 4
        [Logs]
        Brawlback = True
        NETPLAY = True
        MASTER = True
        BOOT = True
        CORE = True
        OSREPORT = True

        """.write(to: userDir.appendingPathComponent("Config/Logger.ini"), atomically: true, encoding: .utf8)
        let ini = userDir.appendingPathComponent("Config/Dolphin.ini")
        if !fm.fileExists(atPath: ini.path) {
            try """
            [Online]
            ReplayDir = \(userDir.appendingPathComponent("Replays").path)
            SaveReplays = True
            Music = True
            StreamGames = True
            DisableChat = False
            PotatoMode = False

            """.write(to: ini, atomically: true, encoding: .utf8)
        }
    }

    /// Config.toml: the game's own 16:9 mode, as the launcher sets for online play (emissaryConfig in launch.ts).
    private static func setGameConfig() throws {
        let config = GameActivity.engineDir.appendingPathComponent("Config.toml")
        var text = (try? String(contentsOf: config, encoding: .utf8)) ?? ""
        text = setTomlValue(text, section: "video", key: "widescreen", value: "true")
        if text.range(of: #"(?m)^\s*aspect_mode\s*=\s*0\s*$"#, options: .regularExpression) != nil {
            text = setTomlValue(text, section: "video", key: "aspect_mode", value: "1")
        }
        try (text.hasSuffix("\n") ? text : text + "\n").write(to: config, atomically: true, encoding: .utf8)
    }

    /// `key = value` in [section] of a TOML text (adding either), every other line as it was (launch.ts setTomlValue).
    static func setTomlValue(_ text: String, section: String, key: String, value: String) -> String {
        let entry = "\(key) = \(value)"
        var lines = text.isEmpty ? [] : text.components(separatedBy: "\n")
        guard let start = lines.firstIndex(where: { $0.trimmingCharacters(in: .whitespaces) == "[\(section)]" }) else {
            if !lines.isEmpty, lines.last?.isEmpty != true { lines.append("") }
            lines.append("[\(section)]")
            lines.append(entry)
            return lines.joined(separator: "\n")
        }
        var end = start + 1
        var replaced = false
        while end < lines.count, !lines[end].trimmingCharacters(in: .whitespaces).hasPrefix("[") {
            let trimmed = lines[end].trimmingCharacters(in: .whitespaces)
            if trimmed.hasPrefix("\(key) ") || trimmed == key || trimmed.hasPrefix("\(key)=") {
                lines[end] = entry
                replaced = true
                break
            }
            end += 1
        }
        if !replaced { lines.insert(entry, at: start + 1) }
        return lines.joined(separator: "\n")
    }

    private static func copyTree(_ from: URL, _ to: URL) throws {
        let fm = FileManager.default
        guard fm.fileExists(atPath: from.path) else { return }
        try fm.createDirectory(at: to, withIntermediateDirectories: true)
        for name in try fm.contentsOfDirectory(atPath: from.path) {
            let src = from.appendingPathComponent(name), dst = to.appendingPathComponent(name)
            var isDir: ObjCBool = false
            fm.fileExists(atPath: src.path, isDirectory: &isDir)
            if isDir.boolValue { try copyTree(src, dst) } else { try fm.copyItem(at: src, to: dst) }
        }
    }
}
