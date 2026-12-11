import Foundation
import MetricKit

/// The iOS twin of Android's CrashRecords.java: how this app's own crashes get into the bug report, since a player
/// can't attach a debugger or Xcode's device log. Android reads the system's own exit records
/// (ActivityManager.getHistoricalProcessExitReasons, including a native crash's tombstone); iOS has no equivalent
/// the app can read synchronously, so three sources feed the same "crash-records" folder, newest record last:
///
/// 1. MetricKit (MXCrashDiagnostic/MXHangDiagnostic from MXMetricManager): Apple's own crash/hang reports, but only
///    delivered at a later launch (sometimes the next one, sometimes a day or two later) - never the one that just
///    crashed. Good for "what actually happened" once it arrives, useless for "show it in this bug report".
/// 2. NSSetUncaughtExceptionHandler: an uncaught Swift/ObjC exception, written to disk immediately, before the
///    process dies - this is what a crash during normal use (not a signal) looks like.
/// 3. A signal handler (SIGABRT/SIGSEGV/SIGBUS/SIGILL/SIGFPE/SIGTRAP): a lower-level crash. Only async-signal-safe
///    calls are used in the handler itself (write(2) on a pre-opened fd, no Swift string formatting that could
///    allocate), matching the standard crash-handler constraint.
enum CrashRecords {
    private static let maxRecords = 12
    private static let maxTextBytes = 200_000

    private static var recordsDir: URL {
        let fm = FileManager.default
        let support = (try? fm.url(for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true))!
        let dir = support.appendingPathComponent("crash-records")
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    /// Call once at launch (AppDelegate), before anything else that could crash.
    static func install() {
        MXMetricManager.shared.add(MetricKitSubscriber.shared)
        installUncaughtExceptionHandler()
        installSignalHandlers()
    }

    /// Every stored record, newest first, as Android's CrashRecords.text appends to logcat.txt.
    static func text() -> String {
        var out = "\n\n========== iOS crash records (MetricKit, uncaught exceptions, signals) ==========\n"
        let fm = FileManager.default
        let files = ((try? fm.contentsOfDirectory(at: recordsDir, includingPropertiesForKeys: [.contentModificationDateKey, .fileSizeKey])) ?? [])
            .filter { (try? $0.resourceValues(forKeys: [.fileSizeKey]))?.fileSize ?? 0 > 0 }
            .sorted {
                let a = (try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                let b = (try? $1.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                return a > b
            }
            .prefix(maxRecords)
        if files.isEmpty { out += "(none recorded)\n" }
        for file in files {
            guard var text = try? String(contentsOf: file, encoding: .utf8) else { continue }
            if text.utf8.count > maxTextBytes {
                text = String(text.prefix(maxTextBytes)) + "\n... (cut)"
            }
            out += "\n--- \(file.lastPathComponent) ---\n" + text + "\n"
        }
        return out
    }

    private static func writeRecord(_ name: String, _ text: String) {
        let file = recordsDir.appendingPathComponent(name)
        try? Data(text.utf8).write(to: file)
    }

    // MARK: - MetricKit

    private final class MetricKitSubscriber: NSObject, MXMetricManagerSubscriber {
        static let shared = MetricKitSubscriber()

        func didReceive(_ payloads: [MXDiagnosticPayload]) {
            for payload in payloads {
                for crash in payload.crashDiagnostics ?? [] {
                    record("crash", payload.timeStampEnd, crash.metaData, crash.callStackTree.jsonRepresentation())
                }
                for hang in payload.hangDiagnostics ?? [] {
                    record("hang", payload.timeStampEnd, hang.metaData, hang.callStackTree.jsonRepresentation())
                }
                for cpuException in payload.cpuExceptionDiagnostics ?? [] {
                    record("cpu-exception", payload.timeStampEnd, cpuException.metaData, cpuException.callStackTree.jsonRepresentation())
                }
            }
        }

        private func record(_ kind: String, _ at: Date, _ meta: MXMetaData, _ callStackJSON: Data) {
            let formatter = ISO8601DateFormatter()
            var text = "MetricKit \(kind): \(formatter.string(from: at))\n"
            text += "App version: \(meta.applicationBuildVersion)\n"
            text += "OS version: \(meta.osVersion)\n"
            text += "Device: \(meta.deviceType)\n"
            text += "Region: \(meta.regionFormat)\n"
            if let json = String(data: callStackJSON, encoding: .utf8) {
                text += "\nCall stack tree:\n\(json)\n"
            }
            CrashRecords.writeRecord("metrickit-\(kind)-\(Int(at.timeIntervalSince1970)).txt", text)
        }
    }

    // MARK: - Uncaught exceptions

    private static func installUncaughtExceptionHandler() {
        NSSetUncaughtExceptionHandler { exception in
            var text = "Uncaught exception: \(exception.name.rawValue)\n"
            text += "Reason: \(exception.reason ?? "(none)")\n"
            text += "Call stack:\n" + exception.callStackSymbols.joined(separator: "\n") + "\n"
            CrashRecords.writeRecord("exception-\(Int(Date().timeIntervalSince1970)).txt", text)
        }
    }

    // MARK: - Signals

    /// A pre-opened fd (not FileManager/URL, which aren't async-signal-safe) the handler writes to directly.
    private static var signalLogFD: Int32 = -1

    private static func installSignalHandlers() {
        let pending = recordsDir.appendingPathComponent("signal-pending.txt")
        // A previous run's pending file, if the process never got to move it (the crash itself, or being killed
        // before the next install() ran): keep it as a permanent record before starting a fresh pending file -
        // otherwise O_TRUNC below would erase the one crash this whole mechanism exists to catch.
        if let attrs = try? FileManager.default.attributesOfItem(atPath: pending.path), (attrs[.size] as? Int ?? 0) > 0 {
            let stamp = Int((attrs[.modificationDate] as? Date ?? Date()).timeIntervalSince1970)
            try? FileManager.default.moveItem(at: pending, to: recordsDir.appendingPathComponent("signal-\(stamp).txt"))
        }
        signalLogFD = open(pending.path, O_WRONLY | O_CREAT | O_TRUNC, 0o644)
        guard signalLogFD >= 0 else { return }
        for sig in [SIGABRT, SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGTRAP] {
            signal(sig, CrashRecords.handleSignal)
        }
    }

    private static let handleSignal: @convention(c) (Int32) -> Void = { sig in
        // async-signal-safe only: no Swift string building, no FileManager - a fixed C string (digits filled in by
        // hand, not snprintf/String(format:), which aren't guaranteed signal-safe either) and backtrace_symbols_fd,
        // the standard documented way to get a backtrace out of a signal handler on Apple platforms.
        var label = [UInt8]("Signal   : (see backtrace below)\n".utf8)
        label[7] = UInt8(48 + (sig / 10) % 10)
        label[8] = UInt8(48 + sig % 10)
        label.withUnsafeBufferPointer { _ = write(CrashRecords.signalLogFD, $0.baseAddress, $0.count) }

        var frames = [UnsafeMutableRawPointer?](repeating: nil, count: 64)
        let count = backtrace(&frames, 64)
        backtrace_symbols_fd(frames, count, CrashRecords.signalLogFD)
        close(CrashRecords.signalLogFD)

        // Re-raise with the default handler so the OS still produces its own crash report/termination.
        signal(sig, SIG_DFL)
        raise(sig)
    }
}
