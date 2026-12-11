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
        // --- the "Dolphin" the launcher's generic screens ask about: there is no Dolphin on iOS at all ---------
        bridge.handle("downloadDolphin") { _ in
            throw LauncherBridgeError.failed("ENOSYS", "This build of the app has no Dolphin (iOS forbids JIT).")
        }
        bridge.handle("getDolphinPaths") { _ in
            .object([
                "executable": .string(""),
                "userFolder": .string(LauncherPaths.current()["data"]?.stringValue ?? ""),
                "playKeyFile": .string(LauncherGame.userJsonPath().path),
                "gameFilesFolder": .string(LauncherPaths.current()["data"]?.stringValue ?? ""),
            ])
        }
        bridge.handle("getPPlusVersions") { _ in .object(["current": .string(""), "states": .array([])]) }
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
        bridge.handle("checkValidIso") { payload in
            .object(["path": .string(payload.optString("path")), "valid": .string("VALID")])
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

        // --- Play: EmissaryRecomp isn't linked into this build of the app yet (docs/ios.md step 3) --------------
        bridge.handle("launchNetplayDolphin") { _ in
            throw LauncherBridgeError.failed(
                "ENOSYS", "EmissaryRecomp isn't linked into this build of the app yet.")
        }
        bridge.handle("android:playback") { _ in
            throw LauncherBridgeError.failed(
                "ENOSYS", "Replays and spectating need EmissaryRecomp, which isn't linked into this build of the app yet.")
        }
        bridge.handle("android:closeGame") { _ in .object(["success": .bool(true)]) }
        // The launcher is in front while nothing runs, so nothing reaches a running game.
        bridge.handle("joinRoomInGame") { _ in .object(["outcome": .string("not-running")]) }
        bridge.handle("closeNetplayIfIdle") { _ in .object(["closed": .bool(false)]) }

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

    static func userJsonPath() -> URL {
        let online = LauncherPaths.current()["online"]?.stringValue ?? LauncherPaths.filesDir().path
        return URL(fileURLWithPath: online).appendingPathComponent("user.json")
    }

    /// No game process exists on iOS yet: always idle (android:gameRunning's precomputed value, LauncherViewController).
    static func gameRunning() -> Bool { false }

    /// dolphin/emissary/types.ts EmissaryState: EmissaryRecomp is this app, built in (not yet linked, but shipped
    /// with it rather than downloaded, unlike Android's add-on).
    private static func emissaryState() -> JSONValue {
        let documents = (try? FileManager.default.url(
            for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)) ?? URL(fileURLWithPath: NSTemporaryDirectory())
        let disc = FileManager.default.fileExists(atPath: documents.appendingPathComponent("sys/main.dol").path)
        let appVersion = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "ios"
        let installed: JSONValue = .object([
            "version": .string(appVersion), "programBytes": .int(0), "installedAt": .string(""),
            "playsOnline": .bool(false), "brawlOnline": .null,
        ])
        return .object([
            "status": .string(disc ? "ready" : "needsDisc"),
            "folder": .string(documents.path),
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
