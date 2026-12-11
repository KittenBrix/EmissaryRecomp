# iOS / iPadOS: what needs to be done

Branch `ios` of KittenBrix/EmissaryRecomp (off `master` at v0.7.14). Its partner is branch `ios` of
KittenBrix/brawlonline.net, whose `docs/ios.md` covers the launcher, the core and the servers. Written 2026-12-09 on
the Windows PC; the work resumes on a MacBook (Apple silicon), where Xcode, the iOS Simulator and real devices are.

`docs/mobile-handoff.md` section 5.B has the first, longer notes on the port; this file is the checklist. Where the
two disagree on branches, this file is right: everything is on `master` / `main` now (`android`, `android-release-
setup`, `android-launcher` and `android-platform` are retired).

## Goal

The BrawlOnline app on iPhone and iPad, at parity with Android: the same release version (`ios-v<VERSION>` next to
`android-v<VERSION>`, VERSION = upstream EmissaryRecomp's), the same Brawl Online core pin (`brawl_online.lock`), the
launcher UI in a web view, Project+ and the other built-in games online against desktop and Android players.

What makes it possible: EmissaryRecomp is ahead-of-time recompiled, so it needs no JIT (iOS forbids JIT for normal
apps), and aurora already draws through Metal (the macOS build). Dolphin needs a JIT, so **the Dolphin fallback is
not part of the iOS app**: games EmissaryRecomp can't run are not offered on iOS.

## On the Mac: setup

- [ ] Xcode (with the iOS SDK and an iOS Simulator runtime), `xcode-select --install`, Homebrew: `cmake ninja
      python@3.12 node@22 git gh`.
- [ ] Clone (plain `git` works on the Mac; the `git.exe` rule is only for the Windows PC):
      ```sh
      git clone -b ios https://github.com/KittenBrix/EmissaryRecomp.git emissary
      git clone -b ios https://github.com/KittenBrix/brawlonline.net.git brawlonline.net
      git -C emissary remote add upstream https://github.com/kalomaze/EmissaryRecomp.git
      git -C brawlonline.net remote add upstream https://github.com/sarahkittyy/brawlonline.net.git
      ```
- [ ] The user copies their own Brawl disc (and their P+ card) to the Mac. Never commit the disc, anything extracted
      from it, `sd.raw`, `user.json`, chat keys or passwords. The release keystore stays on the PC.
- [ ] Build and run the **macOS** program first, as a release does (`tools/release-macos.sh`, or `cmake -DGAME=<DATA>
      -DBUILD_DIR=build -DJOBS=8 -DBRAWL_ONLINE=lock -P build.cmake`), offline then online. This proves the toolchain,
      the disc and the translator output before any iOS work.

## 1. Native build for iOS (runtime + aurora + SDL3 + core)

Mirror `tools/android/build.ps1` as `tools/ios/build.sh`:
- [ ] Configure `wiicompiled/runtime` with `-G Xcode` (or Ninja plus a hand-made bundle) and `-DCMAKE_SYSTEM_NAME=iOS
      -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=17.0`; a `-Simulator` switch for
      `-DCMAKE_OSX_SYSROOT=iphonesimulator` (the Simulator on Apple silicon is arm64, so the same code runs there).
- [ ] `AURORA_SDL3_PROVIDER=vendor` (SDL3 built for iOS from source), aurora's Metal backend only (no Vulkan/D3D12
      on iOS). Check `aurora-main/cmake/AuroraSDL3Patches.cmake` and `lib/window.cpp` for macOS-only assumptions.
- [ ] Brawl Online's core built in, like Android: `BRAWL_ONLINE_ROOT` (the brawlonline.net checkout, with
      `tools/ios/brawl-online-core-ios.patch` applied, as `tools/android/build.ps1` applies
      `brawl-online-core-android.patch` for Android — not yet wired into `tools/ios/build.sh`, which doesn't link
      the core in at all yet), `BRAWL_ONLINE_APP_VERSION` from `brawl_online.lock`.
- [ ] The translated game code is large: check the link time and binary size limits (no `-fPIC` dylibs needed; one
      static executable is the iOS way). Strip symbols for release; keep a dSYM.

## 2. Platform code in the runtime (`#if TARGET_OS_IOS`, next to the `__ANDROID__` blocks)

- [ ] `main.cpp`: `SDL_main` with SDL3's UIKit app delegate (as on Android).
- [ ] `host_platform.cpp`: data folder = the app's `Documents/` (disc, `sd.raw`, `User/`, NetplaySave), `Sys/` from the
      bundle. `Info.plist`: `UIFileSharingEnabled` + `LSSupportsOpeningDocumentsInPlace`, so the Files app and Finder
      show the folder (iOS's equivalent of Android's `AppFilesProvider`, used by "Open Card Folder").
- [ ] No `fork`/`exec`, no second process: Android starts `GameActivity` in its own `:game` process; on iOS the game
      runs in the app's process, started from the launcher and returning to it when it quits (or the app relaunches
      into the launcher). Decide which early; the runtime's global state on quit is the risk.
- [ ] Guest memory: Android uses `memfd_create` for MEM1/MEM2 mirrors (`guest_flat_memory.cpp`, `lean_window.cpp`);
      macOS falls back to `shm_open` or an unlinked temp file. Check that fallback works inside iOS's sandbox (shm_open
      may be refused: then a file in `tmp/`, or `mach_vm_remap`), and mind iOS's tight memory limit. Add the entitlements
      `com.apple.developer.kernel.increased-memory-limit` and `com.apple.developer.kernel.extended-virtual-addressing`
      (need the paid developer account; the Simulator doesn't enforce them).
- [ ] Fibers (`host_context.cpp`): libco or ucontext on arm64 Apple; check the stacks are valid with iOS's W^X.
- [ ] The launch environment: Android's `ApplyAndroidLaunchEnvironment` reads `launch.env`; do the same for iOS
      (per-game `sd.raw`, codes, boot file, `BRAWL_SD_VOLATILE_WRITES`).

## 3. The app shell (Swift or Objective-C, replacing the Java app)

The Java classes in `wiicompiled/android/app/src/main/java/net/brawlonline/emissary/` are the list of what the iOS
app needs:
- [ ] `LauncherActivity` + `LauncherBridge` + `LauncherEndpoints` → a `WKWebView` serving the launcher bundle from the
      app (a custom URL scheme handler, as Android serves an https origin), a `WKScriptMessageHandlerWithReply` as
      `AndroidLauncherBridge`'s twin (`invoke(callId, name, payloadJson)`, `resolve` / `reject` / `emit`).
- [ ] `LauncherHttp` (accounts API without CORS), `LauncherSettings`, `LauncherFiles` (fs bridge, inside the app's
      folders only), `LauncherGame` (start the game with the launch environment).
- [ ] `SetupActivity` / `WiiDisc` / `Fat32Image` / `Online` / `ProjectPlusDownload` / `EmissaryPack`: disc import
      (from the Files app with `UIDocumentPickerViewController`), the online card, NetplaySave, sign-in, P+ download.
      `Fat32Image` and `WiiDisc` are plain logic: port them, or move them into C++ shared by both apps.
- [ ] `AppUpdate`: App Store / TestFlight update themselves; for sideloaded `.ipa`s show "a new version is out" with
      the release link instead of installing.
- [ ] `TouchControls`: later. First input is MFi / Xbox / PlayStation controllers through SDL's gamepad API. The
      options menu needs a touch way to open it (iOS has no Back button): e.g. a three-finger tap routed like Escape
      in `settings_overlay.cpp`.
- [ ] `DolphinEngine`: not on iOS (no JIT).

## 4. Builds and releases (CI)

- [ ] `.github/workflows/ios.yml`, modelled on `android.yml`: a push to `master` builds an unsigned `.ipa` as an
      artifact; Run workflow with "Publish" makes release `ios-v<VERSION>[-<n>]` with
      `EmissaryRecomp-<tag>-iOS.ipa` and `SHA256SUMS`. Never `/releases/latest` (that stays desktop). Runs on the
      self-hosted `brawlmac` runner (`mac-ping.yml`) or `macos-15` (10x minutes on a private repo).
- [ ] The launcher bundle comes from brawlonline.net `main` as on Android (`BRAWL_LAUNCHER_REF`).
- [ ] Distribution, in order: (1) unsigned `.ipa` for AltStore / SideStore (free, players sign it with their own
      Apple ID); (2) if the user joins the Apple Developer Program: TestFlight via an App Store Connect API key
      (secrets `APPLE_*`), then maybe the App Store / EU marketplaces.
- [ ] `CFBundleShortVersionString` = VERSION, `CFBundleVersion` = the same number scheme as Android's versionCode.

## 5. Testing (on the Mac)

- [ ] iOS Simulator first (arm64, Metal): boots, setup screen, disc import, offline match, launcher pages.
- [ ] Online against the desktop build on the same Mac, then against the Android emulator / phone. Production only
      (there is no staging): use test accounts the user signs in with themselves.
- [ ] A real iPhone / iPad (free Apple ID signing lasts 7 days): speed with `NSMBW_LOG_FPS=1` (60 fps, game thread
      well under 16.7 ms), memory (no jetsam kills), thermals over 10 minutes.

## Order

1. macOS build works on the Mac.
2. Runtime + aurora boot in the Simulator with a hard-coded data folder (no launcher): the title screen.
3. Offline play, controller input, the options menu.
4. Core in, `APP_PLATFORM "ios"`, online Direct vs desktop (needs brawlonline.net `ios` changes and the mm feed).
5. The launcher in a WKWebView with the bridge; setup screen; sign-in.
6. CI `.ipa`, first release `ios-v<VERSION>`.
7. Real devices, then the other built-in games, then touch controls.
