import Foundation
import UIKit

/// The launcher's IPC main endpoints on iOS, by name (launcher/src/.../ipc.ts), the iOS twin of Android's
/// LauncherEndpoints.java. Filled in as the screens that use them are brought up; LauncherBridge logs the ones
/// still missing (files/launcher-unhandled.txt, UNHANDLED in the console).
enum LauncherEndpoints {
    static func register(_ bridge: LauncherBridge) {
        bridge.handle("android:httpStream") { payload in
            var result: Result<JSONValue, Error>!
            let group = DispatchGroup()
            group.enter()
            LauncherHttp.shared.stream(bridge, payload) { r in result = r; group.leave() }
            group.wait()
            switch result {
            case .success(let v): return v
            case .failure(let e): throw e
            case .none: throw LauncherBridgeError.failed("EIO", "no answer")
            }
        }
        bridge.handle("android:httpAbort") { payload in LauncherHttp.shared.abort(payload) }
        LauncherGame.register(bridge)

        bridge.handle("getAppBootstrapSync") { _ in LauncherEndpoints.bootstrap() }
        bridge.handle("takeLegacyLocalStorage") { _ in .null }
        bridge.handle("getAppSettingsSync") { _ in bridge.settings.get() }
        bridge.handle("updateSettings") { payload in
            let updates = payload["updates"]?.arrayValue ?? []
            try bridge.settings.update(updates)
            bridge.emit("settings_settingChanged", .object(["updates": .array(updates)]))
            return .object(["success": .bool(true)])
        }

        bridge.handle("android:paths") { _ in .object(LauncherPaths.current()) }
        bridge.handle("android:pathExists") { payload in
            let path = payload.optString("path")
            return .string(String(!path.isEmpty && FileManager.default.fileExists(atPath: path)))
        }
        bridge.handle("android:fs") { payload in try LauncherFiles.handle(payload) }
        GameCards.register(bridge)
        // No game process yet (docs/ios.md step 3's LauncherGame/EmissaryRecomp integration): always idle.
        // Precomputed at launch (LauncherViewController) for game.ts's synchronous gameRunning() check: always
        // false for now, since no game engine is linked into this launcher-only shell yet (docs/ios.md step 3).
        bridge.handle("android:gameRunning") { _ in .bool(false) }
        bridge.handle("android:systemInfo") { _ in
            .object([
                "appVersion": .string(LauncherEndpoints.appVersion),
                "platform": .string("iOS \(UIDevice.current.systemVersion) (\(LauncherEndpoints.deviceModel()))"),
            ])
        }
    }

    private static var appVersion: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "ios"
    }

    private static func deviceModel() -> String {
        var sysinfo = utsname()
        uname(&sysinfo)
        let model = withUnsafePointer(to: &sysinfo.machine) {
            $0.withMemoryRebound(to: CChar.self, capacity: 1) { String(cString: $0) }
        }
        return model
    }

    /// launcher/src/main/bootstrap.ts AppBootstrap.
    private static func bootstrap() -> JSONValue {
        .object([
            "operatingSystem": .string("iOS \(UIDevice.current.systemVersion) (\(deviceModel()))"),
            "flags": .object(["enableI18n": .bool(true)]),
            "isDevelopment": .bool(false),
            "isMac": .bool(false),
            "isLinux": .bool(false),
            "isWindows": .bool(false),
            "isIOS": .bool(true),
            "arch": .string("arm64"),
            "locale": .string(Locale.current.identifier),
            "launcherUpdateMode": .string("download"),
            "testMode": .bool(false),
        ])
    }
}

/// The app's own folders (docs/ios.md): Documents (the game's disc/sd.raw/User, shared with the Files app via
/// UIFileSharingEnabled) and Application Support/Caches (the launcher's own files, not shown to the Files app).
/// Mirrors Android's LauncherBridge.sendSync("android:paths") shape exactly.
enum LauncherPaths {
    static func current() -> [String: JSONValue] {
        let fm = FileManager.default
        let documents = (try? fm.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true))
            ?? fm.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let support = (try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true))
            ?? documents
        let caches = (try? fm.url(for: .cachesDirectory, in: .userDomainMask, appropriateFor: nil, create: true))
            ?? documents
        let launcher = support.appendingPathComponent("launcher")
        try? fm.createDirectory(at: launcher, withIntermediateDirectories: true)
        let online = documents.appendingPathComponent("User/Online")
        try? fm.createDirectory(at: online, withIntermediateDirectories: true)
        let replays = documents.appendingPathComponent("User/Replays")
        try? fm.createDirectory(at: replays, withIntermediateDirectories: true)
        let disc = GameActivity.gameDir.appendingPathComponent("sys/main.dol")
        return [
            "data": .string(documents.path),
            "replays": .string(replays.path),
            "launcher": .string(launcher.path),
            "cache": .string(caches.path),
            "online": .string(online.path),
            "disc": .string(fm.fileExists(atPath: disc.path) ? GameActivity.gameDir.path : ""),
        ]
    }

    static func filesDir() -> URL {
        let fm = FileManager.default
        let support = (try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true))!
        try? fm.createDirectory(at: support, withIntermediateDirectories: true)
        return support
    }
}
