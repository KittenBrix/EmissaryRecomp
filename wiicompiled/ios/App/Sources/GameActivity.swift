import Foundation

/// The game's own folders, as Android's GameActivity.dataDir/gameDir/runtimeDir (not GameActivity's actual job of
/// launching a separate `:game` process — iOS has no such thing; EmissaryRecomp runs in this process, per
/// docs/ios.md's note that the engine must be embedded rather than launched as a second app).
enum GameActivity {
    /// Android's dataDir: the files the app and the engine share (sd.raw, User/, the extracted disc). iOS keeps
    /// these in Documents so the Files app (UIFileSharingEnabled) can see sd.raw and the disc for the player to
    /// manage from a Mac/PC, as Android's app-specific storage does through a cable.
    static var dataDir: URL {
        let fm = FileManager.default
        return (try? fm.url(for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true))
            ?? fm.urls(for: .documentDirectory, in: .userDomainMask)[0]
    }

    /// Where the engine keeps its own files: Config.toml, Logs, NAND and the launch.env it reads at start
    /// (RuntimePlatform::ApplicationDataDirectory("WiiCompiled") = Library/Application Support/WiiCompiled). Android's
    /// engine data directory and dataDir are one folder; here they are two, so what the engine reads from its own
    /// (launch.env) has to be written here, and what lives in dataDir (sd.raw, the disc) is named by absolute path.
    static var engineDir: URL {
        let fm = FileManager.default
        let base = (try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true))
            ?? fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let dir = base.appendingPathComponent("WiiCompiled")
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    /// The extracted disc (DiscImport): dataDir/game/{sys,files}, plus ticket.bin/tmd.bin/cert.bin.
    static var gameDir: URL { dataDir.appendingPathComponent("game") }

    /// The runtime's own Config.toml/UserData, as EmissaryPack lays it out (not yet ported: the runtime is staged
    /// by hand today, per docs/ios.md's build.sh note).
    static var runtimeDir: URL { dataDir.appendingPathComponent("runtime") }
}
