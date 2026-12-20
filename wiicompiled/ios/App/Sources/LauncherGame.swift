import Foundation
import UIKit

/// The launcher's game side on iOS (brawlonline.net launcher/src/dolphin, main/ipc.ts), the iOS twin of Android's
/// LauncherGame.java: on Android the game is this app's own game process (GameActivity, already set up by
/// SetupActivity); on iOS, no game engine is linked into this launcher-only shell yet (docs/ios.md step 3), and
/// there is no Dolphin at all (no JIT on iOS). Each handler here either answers the same inert "there's nothing to
/// do" way Android answers it for a feature it doesn't have, or - for the handful that would actually need to start
/// a game - throws a clear "not linked in yet" message instead of pretending to.
enum LauncherGame {
    static func register(_ bridge: LauncherBridge) {
        // --- the "Dolphin" the launcher's generic screens ask about: there is no Dolphin binary on iOS, but
        // Project+'s download (the SD card + plugin) is the same step Android hooks here too ------------------
        bridge.handle("downloadDolphin") { p in
            if p.optString("dolphinType", "netplay") == "netplay", !ProjectPlusSetup.ready(),
               ProjectPlusSetup.canDownload(), ProjectPlusSetup.automatic() {
                try ProjectPlusSetup.ensure(bridge)
            }
            bridge.emit("dolphin_dolphinEvent", .object([
                "type": .string("DOWNLOAD_COMPLETE"), "dolphinType": .string(p.optString("dolphinType", "netplay")),
                "dolphinVersion": .string(""),
            ]))
            return .object(["success": .bool(true)])
        }
        bridge.handle("getDolphinPaths") { _ in
            .object([
                "executable": .string(""),
                "userFolder": .string(Online.userDir.path),
                "playKeyFile": .string(LauncherGame.userJsonPath().path),
                "gameFilesFolder": .string(GameActivity.dataDir.path),
            ])
        }
        bridge.handle("getProjectPlus") { _ in
            try ProjectPlusSetup.ensure(bridge)
            return .object(["success": .bool(true)])
        }
        // Settings > Mod Versions' Project+ row (use_pplus_versions.ts): the one release the app has, with its
        // card's size (0: not here, the row offers Download, which is getProjectPlus). Older releases for replays
        // are not kept here.
        bridge.handle("getPPlusVersions") { _ in
            let cardBytes = (try? FileManager.default.attributesOfItem(atPath: Online.card.path)[.size] as? Int) ?? 0
            return .object([
                "current": .string(ProjectPlusDownload.release), "states": .array([]),
                "currentCardBytes": .int(Online.hasOnlineCard() ? cardBytes : 0),
            ])
        }
        // Removes Project+'s card (and its codes); the netplay save template stays, as the player's saves are in it.
        bridge.handle("removeProjectPlus") { _ in
            if LauncherGame.gameRunning() { throw LauncherBridgeError.failed("EBUSY", "Close the game first.") }
            if ProjectPlusSetup.downloading() {
                throw LauncherBridgeError.failed("EBUSY", "Project+ is downloading: wait for it to finish.")
            }
            try? FileManager.default.removeItem(at: Online.card)
            try? FileManager.default.removeItem(at: Online.onlineCardMarker)
            Online.deleteRecursively(GameActivity.dataDir.appendingPathComponent("Codes"))
            return .object(["success": .bool(true)])
        }
        bridge.handle("removePPlusRelease") { _ in
            throw LauncherBridgeError.failed("ENOSYS", "Older Project+ releases are not kept on iOS.")
        }
        bridge.handle("configureDolphin") { _ in
            throw LauncherBridgeError.failed("ENOSYS", "This build of the app has no Dolphin.")
        }
        bridge.handle("openDolphinSettingsFolder") { _ in
            throw LauncherBridgeError.failed("ENOSYS", "This build of the app has no Dolphin.")
        }
        // Nothing to reset (no Dolphin, no cache of its own): a quiet no-op, as Android's reset is for its Dolphin.
        bridge.handle("softResetDolphin") { _ in .object(["success": .bool(true)]) }
        bridge.handle("hardResetDolphin") { _ in .object(["success": .bool(true)]) }

        // --- EmissaryRecomp, which iOS ships in the app rather than downloading (docs/ios.md) -------------------
        bridge.handle("emissary_getState") { _ in LauncherGame.emissaryState() }
        bridge.handle("emissary_install") { _ in
            .object(["ok": .bool(true), "state": LauncherGame.emissaryState()])
        }
        bridge.handle("emissary_cancel") { _ in .object(["success": .bool(true)]) }
        bridge.handle("emissary_remove") { _ in
            throw LauncherBridgeError.failed("ENOSYS", "EmissaryRecomp ships with this app: it can't be removed.")
        }
        bridge.handle("gameAssets_getState") { _ in .object(["status": .string("NONE"), "manifest": .null]) }

        // --- misc fixed answers: no update server, iso check, render jobs, mods or Discord presence yet ---------
        bridge.handle("checkForUpdate") { _ in .object(["updateAvailable": .bool(false)]) }
        bridge.handle("requiredLauncherUpdate") { _ in .object(["version": .null]) }
        // Settings > Game > Brawl Disc Image (game_settings.tsx, install_settings_change_listeners.ts
        // validateIsoFile). A document the picker gave (file://, security-scoped) is imported, its progress the
        // launcher's "Verifying"; then the setting names the extracted disc, which every later check finds at
        // once. One that fails keeps the disc there was, and says why.
        bridge.handle("checkValidIso") { payload in
            let path = payload.optString("path")
            LauncherGame.discLock.lock()
            defer { LauncherGame.discLock.unlock() }
            if path == LauncherGame.lastImported, DiscImport.imported() {
                try LauncherGame.setIsoPath(bridge, GameActivity.gameDir.path)
                return .object(["path": .string(path), "valid": .string("VALID")])
            }
            guard let url = URL(string: path), url.isFileURL else {
                return .object(["path": .string(path), "valid": .string(DiscImport.imported() ? "VALID" : "INVALID")])
            }
            let previous = DiscImport.imported() ? GameActivity.gameDir.path : nil
            do {
                try DiscImport.run(url: url) { _, _, done, total, _ in
                    bridge.emit("isoVerification_progress", .object([
                        "path": .string(path), "current": .int(done), "total": .int(total),
                    ]))
                }
                LauncherGame.lastImported = path
                try LauncherGame.setIsoPath(bridge, GameActivity.gameDir.path)
                bridge.emit("emissary_state", LauncherGame.emissaryState())
                return .object(["path": .string(path), "valid": .string("VALID")])
            } catch {
                try? LauncherGame.setIsoPath(bridge, previous)
                return .object(["path": .string(path), "valid": .string("INVALID"), "error": .string("\(error)")])
            }
        }
        // The launcher's file pickers (PathInput): on iOS, Settings > Game's Brawl disc image only so far (the
        // other pickers want a file path the page can read, which a picked document is not).
        bridge.handle("showOpenDialog") { payload in
            guard payload.toJSON().contains("Brawl disc image") else {
                throw LauncherBridgeError.failed("ENOSYS", "Not available on iOS yet (showOpenDialog)")
            }
            guard let controller = LauncherViewController.current else {
                throw LauncherBridgeError.failed("EIO", "no launcher screen to show the picker from")
            }
            let url = controller.pickFile()
            return .object(["canceled": .bool(url == nil), "filePaths": .array(url.map { [.string($0.absoluteString)] } ?? [])])
        }
        bridge.handle("takeBrawlLinks") { _ in .object(["links": .array([])]) }
        bridge.handle("listNetplayNetworks") { _ in .object(["networks": .array([])]) }
        bridge.handle("getChatKey") { _ in .object(["chatKey": .null]) }
        bridge.handle("setChatKey") { _ in .object(["chatKey": .null]) }
        bridge.handle("getRenderJobs") { _ in .object(["jobs": .array([])]) }
        bridge.handle("cancelRender") { _ in .object(["success": .bool(true)]) }
        bridge.handle("runNetworkDiagnostics") { _ in NetworkDiagnostics.run() }
        // main/util.ts clearTempFolder: the launcher's temp folder (a playback's comm files: kept while it plays).
        bridge.handle("clearTempFolder") { _ in
            let temp = LauncherPaths.filesDir().appendingPathComponent("launcher/temp")
            if !LauncherGame.gameRunning() {
                try? FileManager.default.removeItem(at: temp)
                try? FileManager.default.createDirectory(at: temp, withIntermediateDirectories: true)
            }
            return .object(["success": .bool(true)])
        }
        bridge.handle("mods_getState") { _ in
            .object([
                "builds": .array([]), "running": .bool(false), "status": .null, "lastError": .null,
                "controller": .string("gc"),
                "controllers": .object(["gc": .array([]), "wiimote": .array([])]),
                "hashing": .object([:]),
            ])
        }
        bridge.handle("mods_refreshControllers") { _ in .object(["success": .bool(true)]) }
        bridge.handle("discord_setActivity") { _ in .object(["success": .bool(true)]) }
        bridge.handle("discord_gameState") { _ in .object(["success": .bool(true)]) }
        bridge.handle("projectPunch_getState") { _ in
            .object([
                "folder": .string(""), "cardPath": .string(""), "installed": .null, "latest": .null,
                "latestError": .string("Project Punch is not on iOS yet."), "needsCard": .bool(true),
                "upToDate": .bool(false), "downloadBytes": .int(0), "job": .null, "running": .bool(false),
                "error": .null,
            ])
        }

        // --- the account's play key: the game's Online/user.json (shared with the core once it's linked in) -----
        bridge.handle("storePlayKeyFile") { payload in
            let file = LauncherGame.userJsonPath()
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            guard let key = payload["key"] else { throw LauncherBridgeError.failed("EINVAL", "missing key") }
            try Data(key.toJSON().utf8).write(to: file)
            return .object(["success": .bool(true)])
        }
        bridge.handle("checkPlayKeyExists") { payload in
            let file = LauncherGame.userJsonPath()
            var same = false
            if let data = try? Data(contentsOf: file), let storedAny = try? JSONSerialization.jsonObject(with: data),
               let key = payload["key"] {
                // Compared as parsed JSON (not raw bytes): key order out of Foundation's JSONSerialization isn't
                // guaranteed stable across writes, the way Android's org.json isn't either.
                same = NSDictionary(dictionary: JSONValue(any: storedAny).jsonObject as? [String: Any] ?? [:])
                    .isEqual(to: key.jsonObject as? [String: Any] ?? [:])
            }
            return .object(["exists": .bool(same)])
        }
        bridge.handle("removePlayKeyFile") { _ in
            try? FileManager.default.removeItem(at: LauncherGame.userJsonPath())
            return .object(["success": .bool(true)])
        }

        // --- Play: EmissaryRecomp, embedded in this process (docs/ios.md step 3; EmissaryBridge.h) --------------
        bridge.handle("launchNetplayDolphin") { _ in
            if !DiscImport.imported() {
                throw LauncherBridgeError.failed("EINVAL", "Import your Brawl disc first: Settings > Game > Brawl Disc Image.")
            }
            // Without Project+'s card (a new device) the game would boot plain Brawl: as Android, the launcher
            // downloads it first and the player presses Play again once it's done.
            if !ProjectPlusSetup.ready() {
                ProjectPlusSetup.start(bridge)
                throw LauncherBridgeError.failed("EAGAIN", "Downloading Project+ first (\(ProjectPlusDownload.downloadBytes >> 20) MB): "
                    + "its progress is on the Play button. Play again when it's done.")
            }
            try LauncherGame.startEmissary(replayComm: nil)
            return .object(["status": .string("started")])
        }
        // A replay's comm file (the same security check Android's does: it must be under this app's own files,
        // never an arbitrary path the page might pass).
        bridge.handle("android:playback") { p in
            let comm = URL(fileURLWithPath: p.optString("comm")).standardizedFileURL
            let filesDir = LauncherPaths.filesDir().standardizedFileURL
            guard comm.path.hasPrefix(filesDir.path + "/") else {
                throw LauncherBridgeError.failed("EPERM", "the comm file is outside the app's files")
            }
            try LauncherGame.startEmissary(replayComm: comm.path)
            return .object(["success": .bool(true)])
        }
        bridge.handle("android:closeGame") { _ in
            EmissaryBridge_Stop()
            return .object(["success": .bool(true)])
        }
        // The launcher is in front while nothing runs, so nothing reaches a running game.
        bridge.handle("joinRoomInGame") { _ in .object(["outcome": .string("not-running")]) }
        bridge.handle("closeNetplayIfIdle") { _ in .object(["closed": .bool(false)]) }
        // Polled about once a second. A game-switch request comes from a Dolphin run; there is none here.
        bridge.handle("gameSwitchRequest") { _ in .object(["request": .null]) }
        bridge.handle("prepareSearchGames") { _ in .object(["names": .array([])]) }

        // --- logs and bug reports (main.ts sends the report itself) ---------------------------------------------
        bridge.handle("android:logsZip") { _ in
            .object(["zipBase64": .string(LauncherGame.logsZip().base64EncodedString())])
        }
        bridge.handle("downloadLogs") { _ in
            let dir = LauncherPaths.filesDir().appendingPathComponent("logs")
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let formatter = DateFormatter()
            formatter.dateFormat = "yyyyMMdd-HHmmss"
            let file = dir.appendingPathComponent("brawl-online-logs-\(formatter.string(from: Date())).zip")
            try LauncherGame.logsZip().write(to: file)
            return .object(["path": .string(file.path)])
        }
    }

    private static let discLock = NSLock()
    /// The document checkValidIso last imported (the quick start re-checking what it already verified).
    private static var lastImported: String?

    /// The launcher's isoPath setting, as the page's updateSettings sets it (LauncherEndpoints), and told to the page.
    private static func setIsoPath(_ bridge: LauncherBridge, _ path: String?) throws {
        let updates: [JSONValue] = [.object(["key": .string("isoPath"), "value": path.map { .string($0) } ?? .null])]
        try bridge.settings.update(updates)
        bridge.emit("settings_settingChanged", .object(["updates": .array(updates)]))
    }

    static func userJsonPath() -> URL {
        let online = LauncherPaths.current()["online"]?.stringValue ?? LauncherPaths.filesDir().path
        return URL(fileURLWithPath: online).appendingPathComponent("user.json")
    }

    /// android:gameRunning's precomputed value (LauncherViewController): whether EmissaryBridge_Start's thread
    /// is still running a session.

    // --- debug: a start / quit cycle with no one touching the screen ---------------------------------------------
    // BRAWL_AUTOCYCLE=<n> in the launch environment (devicectl --environment-variables): n sessions, each started as
    // Play does, left running BRAWL_AUTOCYCLE_SECONDS (default 30), then closed as the window's close button does
    // (SDL_EVENT_QUIT, the same path as the menu's Exit). Progress goes to the log as "[autocycle]".
    static func autoCycleIfRequested() {
        let env = ProcessInfo.processInfo.environment
        guard let n = env["BRAWL_AUTOCYCLE"].flatMap({ Int($0) }), n > 0 else { return }
        let seconds = env["BRAWL_AUTOCYCLE_SECONDS"].flatMap { Double($0) } ?? 30
        func run(_ i: Int) {
            guard i <= n else { NSLog("[autocycle] done, %d sessions", n); return }
            do {
                NSLog("[autocycle] session %d starting", i)
                try startEmissary(replayComm: nil)
            } catch {
                NSLog("[autocycle] session %d failed to start: %@", i, "\(error)")
                return
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + seconds) {
                NSLog("[autocycle] session %d: closing (running=%d)", i, EmissaryBridge_IsRunning() ? 1 : 0)
                var event = [UInt8](repeating: 0, count: 128)
                event.withUnsafeMutableBytes { raw in
                    raw.storeBytes(of: UInt32(0x100), toByteOffset: 0, as: UInt32.self)  // SDL_EVENT_QUIT
                    _ = autoCyclePushEvent(raw.baseAddress!)
                }
                waitForEnd(i)
            }
        }
        func waitForEnd(_ i: Int, _ waited: Int = 0) {
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                if !EmissaryBridge_IsRunning() {
                    NSLog("[autocycle] session %d ended", i)
                    DispatchQueue.main.asyncAfter(deadline: .now() + 5) { run(i + 1) }
                } else if waited > 30 {
                    NSLog("[autocycle] session %d did not end", i)
                } else {
                    waitForEnd(i, waited + 1)
                }
            }
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 12) { run(1) }
    }

    static func gameRunning() -> Bool { EmissaryBridge_IsRunning() }

    /// EmissaryBridge_Start's on_exit callback, already hopped to the main thread: the game quit (the player
    /// backed out to the title/options and chose to close, or the engine crashed) and control is back with the
    /// launcher - the iOS twin of Android's GameActivity finishing back to LauncherActivity. Nothing to push to
    /// the page: launcher/src/mobile/game.ts's gameRunning() polls android:gameRunning (-> gameRunning() above)
    /// rather than listening for a close event, so nothing more is needed for the page to see the game stopped
    /// next time it asks - this just logs, for debugging an unexpected exit.
    private static func handleEmissaryExit(_ exitCode: Int) {
        NSLog("EmissaryBridge: game session ended (exit code %d)", exitCode)
        TouchControls.detach()
        // The engine's window stays (its thread is parked, not unwound): hidden, the launcher under it shows again.
        for scene in UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }) {
            for w in scene.windows where w.rootViewController.map({ NSStringFromClass(type(of: $0)) }) == "SDL_uikitviewcontroller" {
                w.isHidden = true
                w.windowScene = nil  // out of the scene's list: the next session's window is the one the controls fit
            }
        }
        AppUpdate.shared.launcherShown()  // Android checks in LauncherActivity.onResume, after a game too
    }

    /// The common part of launchNetplayDolphin and android:playback: both just differ in whether there's a
    /// replay to pass along, as Online.prepareLaunch's own replayComm parameter already does on Android.
    private static func startEmissary(replayComm: String?) throws {
        if EmissaryBridge_IsRunning() { throw LauncherBridgeError.failed("EBUSY", "A game is already running.") }
        guard let scene = LauncherViewController.current?.view.window?.windowScene else {
            throw LauncherBridgeError.failed("EIO", "no window scene to start the game in")
        }
        let env = try Online.prepareLaunch(replayComm: replayComm)
        try env.write(to: GameActivity.engineDir.appendingPathComponent("launch.env"), atomically: true, encoding: .utf8)
        let scenePointer = Unmanaged.passUnretained(scene).toOpaque()
        guard EmissaryBridge_Start(scenePointer, { exitCode in
            DispatchQueue.main.async { LauncherGame.handleEmissaryExit(Int(exitCode)) }
        }) else {
            throw LauncherBridgeError.failed("EBUSY", "A game is already running.")
        }
        // No touch controls in a playback (a replay, a spectated game), as on Android (GameActivity.onCreate):
        // nothing is played, so the game keeps the whole window.
        if replayComm == nil {
            DispatchQueue.main.async { TouchControls.attach(to: scene) }
        }
    }

    /// dolphin/emissary/types.ts EmissaryState: EmissaryRecomp is this app, built in (not yet linked, but shipped
    /// with it rather than downloaded, unlike Android's add-on).
    private static func emissaryState() -> JSONValue {
        let disc = DiscImport.imported()
        let appVersion = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "ios"
        let installed: JSONValue = .object([
            "version": .string(appVersion), "programBytes": .int(0), "installedAt": .string(""),
            "playsOnline": .bool(false), "brawlOnline": .null,
        ])
        return .object([
            "status": .string(disc ? "ready" : "needsDisc"),
            "folder": .string(GameActivity.gameDir.path),
            "supported": .bool(true),
            "installed": installed,
            "gameFiles": disc ? .object(["bytes": .int(0)]) : .null,
            "gameFilesCurrent": .bool(disc),
            "discReady": .bool(disc),
            "latest": .null, "latestError": .null, "upToDate": .bool(true), "downloadBytes": .int(0),
            "diskBytes": .int(0), "staged": .null, "job": .null, "running": .bool(false), "error": .null,
        ])
    }

    // --- the logs zip, the iOS twin of Android's LauncherGame.logsZip --------------------------------------------

    /// What a desktop report carries, from the phone (main/logs_archive.ts): system.txt and the crash records.
    /// Android adds EmissaryRecomp's own Logs/Config.toml/Dolphin.ini here too; nothing to add yet (no game engine
    /// linked into this launcher-only shell), but the shape matches so that's a one-line change once it is.
    static func logsZip() -> Data {
        var zip = ZipWriter()
        zip.add("system.txt", Data(systemText().utf8))
        zip.add("logcat.txt", Data(CrashRecords.text().utf8))
        return zip.finalized()
    }

    private static func systemText() -> String {
        let device = UIDevice.current
        let appVersion = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "ios"
        let totalMB = ProcessInfo.processInfo.physicalMemory >> 20
        var text = "App: \(appVersion)\n"
        text += "Platform: iOS \(device.systemVersion) (\(deviceModel())) arm64\n"
        text += "Device: \(device.model) (\(device.name))\n"
        text += "Memory: \(totalMB) MB total\n"
        text += "Signed in: \((try? Data(contentsOf: userJsonPath())) != nil)\n"
        return text
    }

    private static func deviceModel() -> String {
        var sysinfo = utsname()
        uname(&sysinfo)
        return withUnsafePointer(to: &sysinfo.machine) {
            $0.withMemoryRebound(to: CChar.self, capacity: 1) { String(cString: $0) }
        }
    }
}

@_silgen_name("SDL_PushEvent") private func autoCyclePushEvent(_ event: UnsafeMutableRawPointer) -> Bool
