import Foundation

/// The player's Brawl disc image into the app's extracted disc (GameActivity.gameDir: sys/, files/ and the data
/// partition's ticket, TMD and certificates), which EmissaryRecomp (and, eventually, an embedded Dolphin) both
/// boot. Only an unmodified NTSC-U Rev 1 or Rev 2 (WiiDisc.problem, and every cluster against its hashes while
/// extracting). The disc already there is replaced only once the new one is extracted in full. The iOS twin of
/// Android's DiscImport.java, used by the launcher's Settings > Game > Brawl Disc Image
/// (LauncherGame.showOpenDialog/checkValidIso) through a security-scoped URL from UIDocumentPickerViewController.
enum DiscImport {
    typealias Progress = (_ title: String, _ revision: Int, _ done: Int, _ total: Int, _ path: String) throws -> Void

    static func imported() -> Bool {
        FileManager.default.fileExists(atPath: GameActivity.gameDir.appendingPathComponent("sys/main.dol").path)
    }

    static func run(url: URL, progress: @escaping Progress) throws {
        let target = GameActivity.gameDir
        let partial = GameActivity.dataDir.appendingPathComponent("game.partial")
        Online.deleteRecursively(partial)
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }
        guard let handle = try? FileHandle(forReadingFrom: url) else {
            throw WiiDisc.DiscError("cannot open the file")
        }
        do {
            let disc = try WiiDisc(fileHandle: handle)
            defer { disc.close() }
            let problem = disc.problem()
            guard problem.isEmpty else { throw WiiDisc.DiscError(problem) }
            try disc.extract(outDir: partial) { done, total, path in
                try progress(disc.title, disc.revision, done, total, path)
            }
            try disc.writePartitionFiles(partial)
        } catch {
            Online.deleteRecursively(partial)
            throw error
        }
        Online.deleteRecursively(target)
        try FileManager.default.createDirectory(at: target.deletingLastPathComponent(), withIntermediateDirectories: true)
        try FileManager.default.moveItem(at: partial, to: target)
    }
}
