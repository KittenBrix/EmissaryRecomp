import UIKit
import Foundation
import Network

/// Project+ for the launcher, as the desktop's start-up install (dolphin/manager.ts installDolphin, getProjectPlus):
/// Project+'s SD card and netplay save template with Brawl Online's plugin (ProjectPlusDownload), its progress the
/// launcher's own (DOWNLOAD_START, DOWNLOAD_PROGRESS with the phases the Play button names, DOWNLOAD_COMPLETE). The
/// iOS twin of Android's ProjectPlusSetup.java. One download at a time: a second caller waits for the one running.
/// At start-up only on an unmetered network (the card is 1.7 GB); Play and Settings > Mod Versions' download start
/// it on any.
enum ProjectPlusSetup {
    private static let lock = NSLock()
    private static var runningGroup: DispatchGroup?
    private static var runningError: Error?
    private static var cancelFlag = false

    static func ready() -> Bool { Online.hasOnlineCard() && Online.hasNetplaySave() }

    static func canDownload() -> Bool { ProjectPlusDownload.available() }

    /// At start-up: whether the download may start by itself (an unmetered network). NWPath.isExpensive is iOS's
    /// equivalent of Android's ConnectivityManager.isActiveNetworkMetered (cellular/personal hotspot are expensive).
    static func automatic() -> Bool {
        let monitor = NWPathMonitor()
        let sem = DispatchSemaphore(value: 0)
        var expensive = true
        monitor.pathUpdateHandler = { path in
            expensive = path.isExpensive
            sem.signal()
        }
        let queue = DispatchQueue(label: "pplus-setup-path")
        monitor.start(queue: queue)
        _ = sem.wait(timeout: .now() + 2)
        monitor.cancel()
        return !expensive
    }

    /// Downloads Project+ unless it is here (or joins the download running); throws why it failed.
    static func ensure(_ bridge: LauncherBridge) throws {
        if ready() { return }
        guard canDownload() else { throw LauncherBridgeError.failed("ENOSYS", "This build of the app cannot download Project+.") }
        var mine = false
        var group: DispatchGroup!
        lock.lock()
        if runningGroup == nil {
            group = DispatchGroup()
            group.enter()
            runningGroup = group
            runningError = nil
            cancelFlag = false
            mine = true
        } else {
            group = runningGroup
        }
        lock.unlock()
        if mine {
            do {
                try download(bridge)
            } catch {
                lock.lock(); runningError = error; lock.unlock()
            }
            lock.lock(); runningGroup = nil; lock.unlock()
            group.leave()
        }
        group.wait()
        lock.lock(); let error = runningError; lock.unlock()
        // A second caller sees the same failure the download itself threw.
        if let error { throw error }
    }

    /// Starts the download without waiting (Play): a failure is told in a dialog (Android's toast), and done
    /// likewise, since Play's own button shows progress only while the launcher is on screen.
    static func start(_ bridge: LauncherBridge) {
        DispatchQueue.global(qos: .utility).async {
            do {
                try ensure(bridge)
                tell("Project+ is ready", "Play starts it.")
            } catch {
                NSLog("[BrawlOnlineLauncher] Project+ download failed: %@", "\(error)")
                tell("Project+'s download failed", "\((error as? LocalizedError)?.errorDescription ?? "\(error)")")
            }
        }
    }

    private static func tell(_ title: String, _ text: String) {
        DispatchQueue.main.async {
            _ = AppUpdate.shared.show(UIAlertController(title: title, message: text, preferredStyle: .alert).withOK())
        }
    }

    static func downloading() -> Bool {
        lock.lock(); defer { lock.unlock() }
        return runningGroup != nil
    }

    private static func download(_ bridge: LauncherBridge) throws {
        // iOS suspends an app whose screen locks, and the card is ~1.8 GB: left alone, the iPad auto-locked a few
        // minutes in and the download stopped there. The screen stays on until it's done (SDL does the same for a
        // game).
        DispatchQueue.main.async { UIApplication.shared.isIdleTimerDisabled = true }
        defer { DispatchQueue.main.async { UIApplication.shared.isIdleTimerDisabled = EmissaryBridge_IsRunning() } }
        event(bridge, ["type": .string("DOWNLOAD_START")])
        var lastShown: TimeInterval = 0
        do {
            let partial = try ProjectPlusDownload.run(progress: { text, done, total in
                let now = Date().timeIntervalSinceReferenceDate
                if now - lastShown < 0.25 && total > 0 && done < total { return }
                lastShown = now
                let phase = text.hasPrefix("Putting") ? "prepareSdCard" : "downloadProjectPlus"
                event(bridge, ["type": .string("DOWNLOAD_PROGRESS"), "progress": .object([
                    "current": .int(Int(done)), "total": .int(Int(total)), "phase": .string(phase),
                ])])
            }, cancel: { lock.lock(); defer { lock.unlock() }; return cancelFlag })
            event(bridge, ["type": .string("DOWNLOAD_PROGRESS"), "progress": .object([
                "current": .int(0), "total": .int(0), "phase": .string("prepareSdCard"),
            ])])
            _ = try ProjectPlusDownload.adoptCard(partial)
            guard ready() else { throw LauncherBridgeError.failed("EIO", "Project+'s card has no Brawl Online plugin.") }
        } catch {
            event(bridge, ["type": .string("DOWNLOAD_COMPLETE"), "dolphinVersion": .string("")])
            throw error
        }
        event(bridge, ["type": .string("DOWNLOAD_COMPLETE"), "dolphinVersion": .string("")])
    }

    private static func event(_ bridge: LauncherBridge, _ fields: [String: JSONValue]) {
        var withType = fields
        withType["dolphinType"] = .string("netplay")
        bridge.emit("dolphin_dolphinEvent", .object(withType))
    }
}
