import Foundation

/// Swift-friendly wrapper around DolphinBridge.h (brawlonline.net/dolphin/Source/iOS/bridge) - the iOS twin of
/// Android's NativeConfig.kt. Owns the one-time DolphinBridge_Init call so both DolphinSettingsView and anything
/// else touching Dolphin's config can just call DolphinConfig.* without worrying about ordering.
enum DolphinConfig {
    /// Config::LayerType numbering from DolphinBridge.h - base is what a settings screen reads/writes (persists
    /// to the Dolphin/GFX/etc. ini files under the user directory); CurrentRun is in-memory only. LocalGame is
    /// the per-game override layer, only meaningful between loadGameInis/unloadGameInis.
    static let layerBase: Int32 = 1
    static let layerLocalGame: Int32 = 2
    static let layerCurrentRun: Int32 = 4

    private static var didInit = false

    /// Call once before any get/set. Safe to call more than once (no-op after the first).
    static func initializeIfNeeded() {
        guard !didInit else { return }
        didInit = true

        let fm = FileManager.default
        let support = (try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true))!
        let userDir = support.appendingPathComponent("DolphinUser")
        try? fm.createDirectory(at: userDir, withIntermediateDirectories: true)
        withCString(userDir.path) { DolphinBridge_Init($0) }
    }

    static func getBool(file: String, section: String, key: String, default defaultValue: Bool, layer: Int32 = layerBase) -> Bool {
        withCStrings(file, section, key) { file, section, key in
            DolphinBridge_GetBool(layer, file, section, key, defaultValue ? 1 : 0) != 0
        }
    }

    static func setBool(file: String, section: String, key: String, value: Bool, layer: Int32 = layerBase) {
        withCStrings(file, section, key) { file, section, key in
            DolphinBridge_SetBool(layer, file, section, key, value ? 1 : 0)
        }
        DolphinBridge_Save(layer)
    }

    static func getString(file: String, section: String, key: String, default defaultValue: String, layer: Int32 = layerBase) -> String {
        let cResult: UnsafePointer<CChar>? = withCStrings(file, section, key) { file, section, key in
            withCString(defaultValue) { defaultValue in
                DolphinBridge_GetString(layer, file, section, key, defaultValue)
            }
        }
        guard let cResult else { return defaultValue }
        return String(cString: cResult)
    }

    static func setString(file: String, section: String, key: String, value: String, layer: Int32 = layerBase) {
        withCStrings(file, section, key) { file, section, key in
            withCString(value) { value in
                DolphinBridge_SetString(layer, file, section, key, value)
            }
        }
        DolphinBridge_Save(layer)
    }

    static func isOverridden(file: String, section: String, key: String) -> Bool {
        withCStrings(file, section, key) { file, section, key in
            DolphinBridge_IsOverridden(file, section, key) != 0
        }
    }

    /// The video backends actually compiled into this build (Config::MAIN_GFX_BACKEND's valid values) - see
    /// DolphinBridge_GetAvailableBackends's doc comment for why a plain split is safe.
    static func availableBackends() -> [String] {
        guard let cResult = DolphinBridge_GetAvailableBackends() else { return [] }
        return String(cString: cResult).split(separator: ",").map(String.init)
    }

    /// Loads `gameID`/`revision`'s GlobalGame/LocalGame config layers (its game INI), so layerLocalGame reads/
    /// writes land in that game's own settings instead of the base layer - call unloadGameInis when done with it.
    static func loadGameInis(gameID: String, revision: Int32) {
        withCString(gameID) { DolphinBridge_LoadGameInis($0, revision) }
    }

    static func unloadGameInis() {
        DolphinBridge_UnloadGameInis()
    }

    private static func withCString<R>(_ s: String, _ body: (UnsafePointer<CChar>) -> R) -> R {
        s.withCString(body)
    }

    private static func withCStrings<R>(
        _ a: String, _ b: String, _ c: String,
        _ body: (UnsafePointer<CChar>, UnsafePointer<CChar>, UnsafePointer<CChar>) -> R
    ) -> R {
        a.withCString { a in b.withCString { b in c.withCString { c in body(a, b, c) } } }
    }
}
