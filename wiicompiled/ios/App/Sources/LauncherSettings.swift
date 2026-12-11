import Foundation

/// The launcher's settings (launcher/src/settings), the iOS twin of Android's LauncherSettings.java: only what was
/// changed, in Library/launcher-settings.json, as {root keys..., "settings": {...}}; the page merges it over the
/// desktop's defaults (launcher/src/mobile/default_settings.ts's iOS branch).
final class LauncherSettings {
    /// launcher/src/settings/types.ts RootSettingsSchema: every other key lives under "settings".
    private static let rootKeys: Set<String> = [
        "accounts", "modBuilds", "modsController", "modRoomGames", "modsHashVersion", "previousVersion",
        "pendingUpdateVersion", "lastRunVersion", "changelogPending", "changelogSeenAt", "rendererStorageMoved",
    ]

    private let file: URL
    private var stored: [String: JSONValue]
    private let lock = NSLock()

    init(file: URL) {
        self.file = file
        if let data = try? Data(contentsOf: file),
           let any = try? JSONSerialization.jsonObject(with: data, options: []),
           case .object(let obj) = JSONValue(any: any) {
            stored = obj
        } else {
            stored = [:]
        }
    }

    func get() -> JSONValue {
        lock.lock(); defer { lock.unlock() }
        return .object(stored)
    }

    /// One root-level or nested setting's current stored value (nil when only the default applies).
    func value(_ key: String) -> JSONValue? {
        lock.lock(); defer { lock.unlock() }
        if LauncherSettings.rootKeys.contains(key) { return stored[key] }
        return stored["settings"]?.objectValue?[key]
    }

    /// SettingsManager.updateSettings: [{key, value}], each root-level or under "settings".
    func update(_ updates: [JSONValue]) throws {
        lock.lock(); defer { lock.unlock() }
        for update in updates {
            let key = try update.getString("key")
            let value = update["value"] ?? .null
            if LauncherSettings.rootKeys.contains(key) {
                stored[key] = value
            } else {
                var settings = stored["settings"]?.objectValue ?? [:]
                settings[key] = value
                stored["settings"] = .object(settings)
            }
        }
        try save()
    }

    func putRoot(_ key: String, _ value: JSONValue) throws {
        lock.lock(); defer { lock.unlock() }
        stored[key] = value
        try save()
    }

    private func save() throws {
        let partial = file.appendingPathExtension("partial")
        let data = Data(JSONValue.object(stored).toJSON().utf8)
        try data.write(to: partial)
        _ = try? FileManager.default.removeItem(at: file)
        try FileManager.default.moveItem(at: partial, to: file)
    }
}
