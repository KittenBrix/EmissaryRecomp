import UIKit

/// The iOS twin of Android's AppUpdate.java. The app is sideloaded with SideStore (docs/ios.md, "Builds and
/// releases"): .github/workflows/ios.yml publishes each build as the GitHub release ios-v<VERSION>[-<n>] with an
/// unsigned EmissaryRecomp-<tag>-iOS.ipa, which SideStore signs with the player's own Apple ID. iOS doesn't let an
/// app install another build of itself, so where Android downloads and installs the update, this one asks: "Install
/// with SideStore" hands the .ipa's URL to SideStore (its sidestore://install link), which downloads, signs and
/// installs it over this copy, keeping the app's data.
///
/// Whenever the launcher comes to the front (at most every `checkEvery`), the releases are read. A newer one (the
/// versionCode from its tag, as ios.yml makes it, against this app's CFBundleVersion) is offered once per release
/// each time the app runs. While a game runs nothing is shown: the check waits for the launcher.
///
/// As on Android, matchmaking holds the app to the desktop's newest release. When there is no newer release, the
/// check also reads the desktop's feed: while the desktop is ahead, the player is told once per desktop version why
/// online play waits, and the releases are read again every `checkSoon` while the launcher shows.
final class AppUpdate {
    static let shared = AppUpdate()

    private let checkEvery: TimeInterval = 15 * 60
    /// While the desktop is ahead of this app: its iOS build is on its way.
    private let checkSoon: TimeInterval = 2 * 60
    private let desktopFeed = URL(string: "https://brawlonline.net/updates/launcher/latest.yml")!
    /// The repository ios.yml publishes to: the app's EmissaryUpdateRepo Info.plist key (project.yml's
    /// EMISSARY_UPDATE_REPO), or EMISSARY_UPDATE_FEED in the environment, a whole feed URL to test with.
    private var feed: URL? {
        if let url = ProcessInfo.processInfo.environment["EMISSARY_UPDATE_FEED"], !url.isEmpty {
            return URL(string: url)
        }
        let repo = (Bundle.main.object(forInfoDictionaryKey: "EmissaryUpdateRepo") as? String) ?? ""
        guard repo.contains("/") else { return nil }
        return URL(string: "https://api.github.com/repos/\(repo)/releases?per_page=30")
    }

    struct Release {
        let tag: String
        let versionCode: Int
        let ipa: URL
        let size: Int
        let page: URL?
        var version: String { String(tag.dropFirst("ios-v".count)) }
    }

    private var checking = false
    private var lastCheck: Date?
    private var desktopAhead: String?
    private var offered: Set<String> = []  // the releases offered while the app runs
    private var soon: Timer?

    /// The launcher is in front (the scene became active).
    func launcherShown() {
        guard !checking, !EmissaryBridge_IsRunning() else { return }
        let every = desktopAhead != nil ? checkSoon : checkEvery
        if let lastCheck, Date().timeIntervalSince(lastCheck) < every { return }
        check()
    }

    private func check() {
        guard let feed else { return }
        checking = true
        lastCheck = Date()
        Task.detached { [self] in
            var found: Release?
            var read = false
            do {
                found = try await newest(feed)
                read = true
            } catch {
                NSLog("EmissaryUpdate: releases unread (\(feed)): \(error)")
            }
            let ahead = found == nil && read ? await desktopIsAhead() : nil
            await MainActor.run {
                checking = false
                desktopAhead = ahead
                if let found { offer(found) }
                if let ahead { told(desktop: ahead) }
            }
        }
    }

    /// The newest ios-v* release with an .ipa, when it is newer than this app; else nil.
    private func newest(_ feed: URL) async throws -> Release? {
        var request = URLRequest(url: feed, timeoutInterval: 20)
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        let (data, response) = try await URLSession.shared.data(for: request)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else {
            throw URLError(.badServerResponse)
        }
        guard let releases = try JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            throw URLError(.cannotParseResponse)
        }
        var best: Release?
        for r in releases {
            if r["draft"] as? Bool == true || r["prerelease"] as? Bool == true { continue }
            guard let tag = r["tag_name"] as? String, let code = Self.versionCode(tag),
                  code > (best?.versionCode ?? 0) else { continue }
            for a in r["assets"] as? [[String: Any]] ?? [] {
                guard let name = a["name"] as? String, name.hasSuffix("-iOS.ipa"),
                      let url = (a["browser_download_url"] as? String).flatMap(URL.init(string:)),
                      url.scheme == "https" else { continue }
                best = Release(tag: tag, versionCode: code, ipa: url, size: a["size"] as? Int ?? 0,
                               page: (r["html_url"] as? String).flatMap(URL.init(string:)))
            }
        }
        let installed = Self.installedVersionCode
        NSLog("EmissaryUpdate: newest release \(best.map { "\($0.tag) (\($0.versionCode))" } ?? "none"), this app \(installed)")
        guard let best, best.versionCode > installed else { return nil }
        return best
    }

    /// ios.yml's versionCode of a release tag: major*1000000 + minor*10000 + patch*100 + build (Android's scheme).
    static func versionCode(_ tag: String) -> Int? {
        guard let m = tag.wholeMatch(of: /ios-v(\d{1,3})\.(\d{1,2})\.(\d{1,2})(?:-(\d{1,2}))?/) else { return nil }
        return Int(m.1)! * 1_000_000 + Int(m.2)! * 10_000 + Int(m.3)! * 100 + (m.4.flatMap { Int($0) } ?? 0)
    }

    static var installedVersionCode: Int {
        Int(Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? "") ?? 0
    }

    /// major.minor.patch at the start of `version` as one number (major*10000 + minor*100 + patch); 0: not one.
    static func versionNumber(_ version: String) -> Int {
        guard let m = version.prefixMatch(of: /(\d+)\.(\d+)\.(\d+)/) else { return 0 }
        return Int(m.1)! * 10_000 + Int(m.2)! * 100 + Int(m.3)!
    }

    /// The desktop's version when it is newer than this app's (its CFBundleShortVersionString), else nil.
    private func desktopIsAhead() async -> String? {
        do {
            let (data, _) = try await URLSession.shared.data(for: URLRequest(url: desktopFeed, timeoutInterval: 20))
            let text = String(decoding: data.prefix(1 << 16), as: UTF8.self)
            guard let m = text.firstMatch(of: /(?m)^version:\s*["']?(\d+\.\d+\.\d+)/) else { return nil }
            let desktop = String(m.1)
            let mine = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
            NSLog("EmissaryUpdate: desktop \(desktop), this app \(mine)")
            let d = Self.versionNumber(desktop), me = Self.versionNumber(mine)
            return d > 0 && me > 0 && d > me ? desktop : nil
        } catch {
            NSLog("EmissaryUpdate: desktop feed unread: \(error)")
            return nil
        }
    }

    // --- telling the player ---------------------------------------------------------------------------------------

    private func offer(_ r: Release) {
        guard !offered.contains(r.tag) else { return }
        let size = r.size > 0 ? " (\(ByteCountFormatter.string(fromByteCount: Int64(r.size), countStyle: .file)))" : ""
        let alert = UIAlertController(
            title: "BrawlOnline \(r.version) is out",
            message: "Install it with SideStore\(size): it signs the update with your Apple ID and installs it over "
                + "this copy, keeping your settings and games.",
            preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Install with SideStore", style: .default) { _ in
            Self.openInSideStore(r)
        })
        if let page = r.page {
            alert.addAction(UIAlertAction(title: "Open the release", style: .default) { _ in
                UIApplication.shared.open(page)
            })
        }
        alert.addAction(UIAlertAction(title: "Later", style: .cancel))
        if show(alert) { offered.insert(r.tag) }
    }

    /// SideStore's install link; without SideStore (the link opens nothing), the release's page.
    static func openInSideStore(_ r: Release) {
        var link = URLComponents(string: "sidestore://install")!
        link.queryItems = [URLQueryItem(name: "url", value: r.ipa.absoluteString)]
        UIApplication.shared.open(link.url!) { opened in
            if !opened, let page = r.page { UIApplication.shared.open(page) }
        }
    }

    private func told(desktop: String) {
        soon?.invalidate()
        soon = Timer.scheduledTimer(withTimeInterval: checkSoon, repeats: false) { [weak self] _ in
            guard UIApplication.shared.applicationState == .active else { return }
            self?.launcherShown()
        }
        let key = "AppUpdate.toldDesktop"
        guard UserDefaults.standard.string(forKey: key) != desktop else { return }
        let shown = show(UIAlertController(
            title: "Brawl Online \(desktop) is out",
            message: "Matchmaking takes this device again once BrawlOnline \(desktop) for iOS is out. It's on its "
                + "way: the app tells you as soon as it's published.",
            preferredStyle: .alert).withOK())
        if shown { UserDefaults.standard.set(desktop, forKey: key) }
    }

    /// Presents `alert` over the launcher; false (not shown) while a game runs.
    @discardableResult
    private func show(_ alert: UIAlertController) -> Bool {
        guard !EmissaryBridge_IsRunning(), let launcher = LauncherViewController.current,
              launcher.viewIfLoaded?.window != nil else { return false }
        var top: UIViewController = launcher
        while let presented = top.presentedViewController { top = presented }
        top.present(alert, animated: true)
        return true
    }
}

private extension UIAlertController {
    func withOK() -> UIAlertController {
        addAction(UIAlertAction(title: "OK", style: .default))
        return self
    }
}
