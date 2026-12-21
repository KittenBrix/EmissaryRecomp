# iOS / iPadOS: what needs to be done

Branch `ios` of KittenBrix/EmissaryRecomp (off `master` at v0.7.14). Its partner is branch `ios` of
KittenBrix/brawlonline.net, whose `docs/ios.md` covers the launcher, the core and the servers. Written 2026-12-09 on
the Windows PC; the work resumes on a MacBook (Apple silicon), where Xcode, the iOS Simulator and real devices are.

`docs/mobile-handoff.md` section 5.B has the first, longer notes on the port; this file is the checklist. Where the
two disagree on branches, this file is right: everything is on `master` / `main` now (`android`, `android-release-
setup`, `android-launcher` and `android-platform` are retired).

**Status as of 2026-12-12: solo play works end to end on a real iPad** - the launcher boots, the embedded engine
starts from the real "Launch Project+" tap, reads the user's own disc, renders real frames through Metal and plays
real audio, with no crash, confirmed over a 2-minute autonomous XCUITest run. This file was last truly current
2026-12-09, before almost all of the checked-off work below happened; **trust the dated entries below over the
original unchecked boxes if anything looks inconsistent.** As of 2026-12-13 the on-screen touch controller works
on the iPad (an A press on it accepted Brawl's "Create a new save file?" prompt, and the game ran on into its intro
and a 4-player demo match; later a whole match was set up and played with it). Since 2026-12-13 the game also survives a trip to the background (Home, app switcher):
it used to be killed on the way out, when aurora released its Metal surface from the engine thread and SDL tore
its UIView down off the main thread; on iOS the surface is now kept and frames are skipped while away. Remaining
real gaps: live multiplayer (needs a second device/player), the sideload update-check, and CI.

## Goal

The BrawlOnline app on iPhone and iPad, at parity with Android: the same release version (`ios-v<VERSION>` next to
`android-v<VERSION>`, VERSION = upstream EmissaryRecomp's), the same Brawl Online core pin (`brawl_online.lock`), the
launcher UI in a web view, Project+ and the other built-in games online against desktop and Android players.

What makes it possible: EmissaryRecomp is ahead-of-time recompiled, so it needs no JIT (iOS forbids JIT for normal
apps), and aurora already draws through Metal (the macOS build). Dolphin needs a JIT, so **the Dolphin fallback is
not part of the iOS app**: games EmissaryRecomp can't run are not offered on iOS.

## On the Mac: setup

- [x] Xcode (with the iOS SDK and an iOS Simulator runtime), `xcode-select --install`, Homebrew: `cmake ninja
      python@3.12 node@22 git gh`, plus `xcodegen` (the `.xcodeproj` itself is generated, not committed).
- [x] Clone (plain `git` works on the Mac; the `git.exe` rule is only for the Windows PC).
- [x] The user's own legitimately-owned Brawl disc image is on the Mac
      (`/Users/brix/Desktop/Super Smash Bros. Brawl (USA) (Rev 2).iso`) and imported on-device through the real
      in-app picker (Settings > Game > Brawl Disc Image).
- [x] The macOS program builds and runs first, offline and online - proven well before any iOS work started.

## 1. Native build for iOS (runtime + aurora + SDL3 + core)

The actual shape that emerged is different from the plan below in one key way: there is no separate `ios/build.sh`
or Xcode-generated-bundle step for the engine itself. Instead `wiicompiled/runtime` builds as a **static library**
(`MKW_IOS_EMBEDDED` CMake option, `PublicProducts.cmake`) merged by hand (`libtool -static`) into one
`libEmissaryRecomp.a`, which the Swift Xcode project links like any other static archive. This sidesteps needing a
whole second top-level build pipeline:

- [x] `-DCMAKE_SYSTEM_NAME=iOS -DCMAKE_OSX_ARCHITECTURES=arm64 -DCMAKE_OSX_DEPLOYMENT_TARGET=15.0` (the launcher's and the .ipa's minimum; `IOS_DEPLOYMENT_TARGET` overrides it, `IOS_EXTRA_FLAGS=-Wunguarded-availability` lists any API newer than it). No Simulator
      variant was pursued for the engine itself (see [[emissaryrecomp-ios-build-notes]]: Simulator Metal is backed
      by the host Mac's own Intel GPU on this machine, which can't satisfy SDL's `MTLGPUFamilyApple3` requirement -
      a permanent dead end on Intel Macs regardless of code changes, only the launcher shell itself was verified
      there).
- [x] `AURORA_SDL3_PROVIDER=vendor`, Metal-only. One real SDL/platform bug found and fixed along the way: a
      separate dylib (Dolphin's config bridge) was leaking its own internal, video-disabled SDL2 symbols and
      shadowing the engine's real SDL3 calls at link time - see the `dolphinbridge.exp` export-list fix in
      [[emissaryrecomp-ios-build-notes]], not an aurora/window.cpp bug at all despite looking like one for a long
      time.
- [x] Brawl Online's core (`BRAWL_ONLINE_ROOT`, `brawl-online-core-ios.patch`, `BRAWL_ONLINE_APP_VERSION`) **is**
      wired in and linked - confirmed via `nm` on the merged `libEmissaryRecomp.a`: real `BrawlOnlineCore::*`
      symbols (`DrivesLoop`, `StageCreate`, `TracePresent`, etc.) are present, and `LauncherGame.swift`'s
      `Online.prepareLaunch()` (commit `c98b471`) already writes the online `launch.env` the engine's core reads.
      **What's still unexercised is not the wiring, it's actually *playing* online** - no real matchmaking/Direct
      session has ever been attempted, since that needs a second signed-in player/device (see section 5).
- [x] Link time and binary size turned out fine in practice (merged 1639 objects into one archive, builds and links
      on a real device without issue) - no special handling was needed beyond the `-force_load` fix below.

## 2. Platform code in the runtime (`#if TARGET_OS_IOS` / `MKW_IOS_EMBEDDED`, next to the `__ANDROID__` blocks)

- [x] `main.cpp`: not `SDL_main`/`UIApplicationMain` as originally planned - `UIApplicationMain` can only run once
      per process, and the launcher already owns it. Real design: a new `EmissaryBridge_Run`/`EmissaryBridge_Start`
      entry point (`wiicompiled/runtime/src/ios/EmissaryBridge.cpp`) that runs the engine's own main loop on a
      detached background thread inside the launcher's existing process, handed the launcher's own `UIWindowScene`
      via `Aurora_SetIOSHostWindowScene` (`window.cpp`). Video/window creation specifically still has to happen on
      the main thread per SDL's own Apple-platform requirement - done via `dispatch_sync_f` hops at the two call
      sites that needed it (`aurora_initialize`, `set_display_mode`).
- [x] `host_platform.cpp`: data folder is the launcher's own `Documents/` (disc, `sd.raw`, `User/`); `Sys/`-type
      fixed assets (`dsp_coef.bin`, the WC24/NAND bootstrap payload) ship as plain bundled resources instead,
      copied into place via XcodeGen `sources:`/`postCompileScripts:` entries (see
      [[emissaryrecomp-ios-build-notes]] for why a plain folder resource wasn't enough for the NAND payload).
      `UIFileSharingEnabled` + `LSSupportsOpeningDocumentsInPlace` are set.
- [x] No fork/exec: confirmed required, not just preferred - the game runs in the launcher's own process on a
      background thread, `EmissaryBridge_Stop` (pushing `SDL_EVENT_QUIT`) is the cooperative shutdown path back to
      the launcher, reusing the same path a standalone window's close button already used.
- [x] Guest memory: builds and runs correctly in iOS's sandbox with no changes needed beyond what macOS already
      does; no jetsam kills observed in solo play once the real bugs below were fixed. The
      increased-memory-limit/extended-virtual-addressing entitlements question was never hit in practice.
- [x] Fibers: no iOS-specific issue found or fixed - macOS's existing mechanism carried over without changes.
- [x] `launch.env`: `ApplyIOSEmbeddedLaunchEnvironment()` mirrors `ApplyAndroidLaunchEnvironment` almost verbatim.

## 3. The app shell (Swift, replacing the Java app)

- [x] `LauncherActivity`/`LauncherBridge`/`LauncherEndpoints` → `WKWebView` + a `WKScriptMessageHandlerWithReply`
      bridge, serving the real launcher bundle.
- [x] `LauncherHttp`, `LauncherSettings`, `LauncherFiles`, `LauncherGame` (calls `EmissaryBridge_Start`/`_Stop`
      directly now that the engine is linked in, rather than throwing `ENOSYS`).
- [x] `WiiDisc`/`Fat32Image`/`Online`/`ProjectPlusDownload`/`GameCards`/`EmissaryPack`(not applicable - ships
      built-in): all ported to Swift, each with real bugs found and fixed only once the stale-`.xcodeproj` issue
      (see [[emissaryrecomp-ios-build-notes]]) was caught and they actually started compiling.
- [ ] `AppUpdate`: still genuinely not ported. Low priority - doesn't block solo or online play, only matters once
      there's a real sideloaded-IPA distribution channel to check against.
- [x] `TouchControls`: ported as a floating overlay window (`TouchControls.swift`/`TouchControls.swift`'s
      `TouchControlsView`) above the engine's own SDL window in the same scene, not MFi-first as originally
      planned (MFi/physical-controller support was never separately pursued; the touch overlay was built directly).
      **Confirmed on the iPad 2026-12-13**, after fixing a bug that kept it from ever appearing: the overlay window
      was held only by a `weak` static, and a `UIWindowScene` does not retain its windows, so it was freed as soon as
      `attach` returned. With a strong reference it draws over the game, re-lays out to landscape, and a held
      (0.3 s) press on A at `layoutLandscape`'s A position accepted the game's save-file prompt. A bare XCUITest
      `tap()` is shorter than one pad poll and the game never sees it; a real thumb, or `press(forDuration:)`,
      is fine. **The stick is confirmed too** (later the same day): overlay presses got from the intro through the
      title into the main menu and Group, and holding the stick right then down moved the game's own menu
      selection from Brawl to Rules to Tourney. Not yet tried: a fighter in a match the player starts.
      Note for testing: once the game runs, `app.coordinate(withNormalizedOffset:)` is measured against the
      launcher's portrait window and misses; offsets against the game's landscape window
      (`app.windows` with width > height) land exactly on the controls.
- [x] **Resizable windows (iPadOS windowed apps) and portrait, 2026-12-13.** `UIRequiresFullScreen` is gone: with
      it, iPadOS showed the game as a scaled-down window whose bottom (START, the D-pad) ran off the screen. In a
      tall window the game now takes the top third and the controls the rest, as Android's
      `GameActivity.fitSurface` does: `TouchControls` resizes SDL's own `UIWindow` to that band (SDL sizes its view
      from its window's bounds and reports a resize, which aurora follows), paints the controls' area black and
      keeps its touches (the launcher's window is under it). Only while the touch controls show; with a controller
      the game keeps the whole window. Verified on the iPad held in portrait (a 668x1018-pt window): the game
      renders in its band, and A presses and the stick walked it to the character select.
- [x] **A whole match by touch, 2026-12-13.** In portrait, with only the overlay: A presses from the intro to the
      Brawl character select, the stick onto Zelda and A to pick her, the stick onto P2's "NONE" and A to make it a
      CPU ("READY TO FIGHT!"), START to the stage select, A to a stage; in the match, the stick walked Zelda right
      (off the edge - she lost a stock) and back left, and A attacked. Touch play works end to end.
- [x] `DolphinEngine`: confirmed still correctly not applicable (no JIT on iOS).

## 4. Builds and releases (CI)

- [ ] `.github/workflows/ios.yml` does not exist yet. Genuinely not started - would need a real macOS CI runner
      (self-hosted `brawlmac` or GitHub's `macos-15`) and isn't needed for continued on-device iteration.
- [ ] Launcher-bundle-from-`brawlonline.net`-`main` CI wiring: not started, same reason as above.
- [ ] Distribution (unsigned `.ipa` / AltStore / TestFlight): not started. Every build/install so far has been a
      local `xcodebuild`/`devicectl` cycle straight onto the one paired development device.
- [ ] `CFBundleShortVersionString`/`CFBundleVersion` versioning scheme: not addressed - `project.yml`'s
      `CURRENT_PROJECT_VERSION` has instead been used as a plain incrementing counter to force fresh device
      installs during development (see the stale-install note in [[emissaryrecomp-ios-build-notes]]), not yet tied
      to any real release-versioning scheme.

## 5. Testing (on the Mac)

- [x] iOS Simulator: the launcher shell (no engine - see the Intel-GPU dead-end note above) boots and renders the
      real launcher UI cleanly. Engine/gameplay testing happens only on the real device.
- [ ] Online against the desktop build / Android: the core is wired in and linked (see section 1), but no real
      session has been attempted - there's no second signed-in device/player available (the one other paired Apple
      device, "Lucas's iPhone", has stayed `unavailable` in `devicectl list devices` every time it's been checked).
- [x] A real iPad (free/paid Apple ID signing): boots, disc import, offline play via "Launch Project+"/"PLAY
      OFFLINE" all confirmed working and crash-free over a real multi-minute run, including real Metal frame
      presentation and real AX/DSP audio processing. FPS/thermals over a full 10-minute session were not formally
      measured (no `NSMBW_LOG_FPS`-style instrumentation run yet) - the longest confirmed clean run so far is the
      ~2-minute XCUITest window; a longer soak test is a reasonable next step but not yet done.

## Order

The original plan's ordering (macOS -> Simulator title screen -> offline play -> core/online -> launcher/WKWebView
-> CI -> real devices) ended up happening in a different order in practice - the launcher/WKWebView shell and the
engine were both built out substantially in parallel, and real-device testing started well before CI or online
play were ever reached. As of 2026-12-12, the actual remaining order is:

1. **Live multiplayer**, once a second device/player is available (the core itself is already wired in and linked -
   see section 1 - this is purely a "need another signed-in player" gap, not a code gap).
2. Lower priority, not blocking anything above: `AppUpdate`, CI (`ios.yml`), real distribution.

**Soak test, 2026-12-13** (iPad mini A17 Pro, portrait window, 10 minutes of the attract loop's 4-fighter demo
matches): thermal state nominal throughout; the idle timer stays disabled while the game runs (SDL's
`SDL_DisableScreenSaver`, aurora calls it - the iOS twin of Android's `FLAG_KEEP_SCREEN_ON`); 110 slow frames
(> 16.7 ms) in about 36,000, never trending up, clustered at scene loads (49 of them during disc reads; the two
worst, 566 and 183 ms, both in `end_frame` on a loading frame). Android's other `GamePerformance` pieces (a
low-latency Wi-Fi lock, sustained performance mode) have no public iOS API.
