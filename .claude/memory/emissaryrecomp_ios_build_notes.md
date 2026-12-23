---
name: emissaryrecomp-ios-build-notes
description: "iOS cross-compile, provisioning and real-device testing gotchas for emissaryrecomp (not derivable by reading code)"
metadata:
  type: project
---

Hard-won build/test mechanics for the EmissaryRecomp iOS port ([[emissaryrecomp-ios-port]]), on this specific Intel
Mac with a connected iPad mini (A17 Pro). An earlier version of this note said the user turned `computer-use` off
for the session; superseded 2026-12-12 — the user re-enabled it and asked for autonomous taps on the *physical
iPad*, but `mcp__computer-use__*` only controls the Mac's own screen/mouse/keyboard (even via mirroring, which is
view-only) and cannot inject touches into a separate device's digitizer. **The real mechanism for autonomous taps
on the real device is XCUITest** — see the dedicated entry below. Still never call `mcp__computer-use__*` to try to
reach the iPad itself; it's the wrong tool for that regardless of whether it's enabled.

**iOS Simulator is a dead end for the native EmissaryRecomp engine/runtime on this Intel Mac** (the SDL/Dolphin
side, not the launcher). SDL's Metal GPU backend (`_deps/sdl-src/src/gpu/metal/SDL_gpu_metal.m`) requires
`MTLGPUFamilyApple3` for any non-macOS/visionOS Apple platform — a GPU family exclusive to Apple Silicon. The
Simulator's Metal device is backed by the host Mac's real (Intel) GPU, so this can never be satisfied regardless of
code changes. Always test actual gameplay/engine code on the real iPad.

**...but the launcher app shell (pure Swift/UIKit/WebKit, no engine linked in) builds and runs fine in the
Simulator** — confirmed 2026-12-11: `BrawlOnlineLauncher` launched on "iPad mini (A17 Pro)" Simulator
(`61A421B0-D454-425B-A7C5-F064F223E82E`), WKWebView loaded the real launcher JS, login screen rendered correctly.
Useful for fast iteration on launcher-only code (bridge endpoints, UIKit screens, GameCards/download logic) without
needing the iPad at all. One build blocker to fix first (see next entry): `DolphinBridge/libdolphinbridge.dylib`
only ships an arm64 (device) slice, so a stock Simulator build fails to link.

**Simulator build requires an x86_64 (or Simulator-arch) slice of `libdolphinbridge.dylib`, which isn't shipped.**
The checked-in dylib (`wiicompiled/ios/App/DolphinBridge/libdolphinbridge.dylib`, not tracked in git per its own
README — a hand-copied build artifact) is `arm64` only, built for `iphoneos`. Linking `BrawlOnlineLauncher` for
the Simulator (`x86_64` on this Intel Mac) fails with "symbol(s) not found for architecture x86_64" for every
`DolphinBridge_*` symbol `DolphinConfig.swift` calls. Dolphin itself can't run on iOS at all (no JIT) — this bridge
is only Dolphin's *config* surface (Settings screen, GFX backend list, etc.), so a real implementation isn't needed
to test the Simulator-viable rest of the app. Fix used: wrote a tiny stub `.c` file implementing all 15
`DolphinBridge_*` symbols from `brawlonline.net/dolphin/Source/iOS/bridge/DolphinBridge.h` as no-ops/returning
defaults, compiled it `-arch x86_64 -isysroot $(xcrun --sdk iphonesimulator --show-sdk-path)
-mios-simulator-version-min=17.0 -dynamiclib`, then `lipo -create <original-arm64-dylib> <x86_64-stub> -output
<combined>` and overwrote `DolphinBridge/libdolphinbridge.dylib` with the combined fat binary — this keeps the real
arm64 device slice intact (each slice carries its own platform tag, so dyld picks the right one) while adding a
Simulator-linkable slice. Not committed (the dylib isn't tracked anyway); redo this swap any time the real dylib
is refreshed from a `dolphinbridge` rebuild, or build a real `iphonesimulator`/x86_64 `dolphinbridge` via cmake
(see the dylib's own README for the device cmake invocation; swap `iphoneos`/`arm64` for `iphonesimulator`/`x86_64`)
if the stub's no-op behavior ever needs to be real for a Simulator test.

**No UI-automation tool is available for the Simulator this session** (only `mcp__claude-in-chrome__*`, which
controls Chrome tabs, not a native Simulator window) and **computer-use (`mcp__computer-use__*`) is turned off by
the user for this session** — don't call it or suggest enabling it. Simulator verification is therefore limited to
non-interactive checks: `xcodebuild -destination 'id=<simulator-udid>' build`, `xcrun simctl install/launch`, and
`xcrun simctl io <udid> screenshot <path>` (read the PNG back with the Read tool) to visually confirm a screen
rendered — same shallow "it didn't crash and painted something" ceiling as the real-device process-alive check
below, not a substitute for tapping through actual flows.

**Real-device provisioning without Xcode's GUI:** build the project's existing
`wiicompiled/ios/App/BrawlOnlineLauncher.xcodeproj` via `xcodebuild -scheme BrawlOnlineLauncher -destination
'id=<device-id>' -allowProvisioningUpdates build` once — this makes Xcode generate a real `embedded.mobileprovision`
(team `G3246VHLZD`, bundle id `net.brawlonline.emissary`). Reuse that profile + the same codesigning identity
(`Apple Development: lucas.a.phillips@icloud.com`) to manually sign any separately-built binary (`WiiCompiled.app`):
copy `embedded.mobileprovision` in, write a matching `entitlements.plist` (`application-identifier =
G3246VHLZD.net.brawlonline.emissary`, `com.apple.developer.team-identifier = G3246VHLZD`, `get-task-allow = true`),
set `Info.plist`'s `CFBundleIdentifier` to match exactly, then `codesign --force --deep --sign <identity>
--entitlements <plist> <app>`.

**Real-device dylib loading:** a binary's `LC_RPATH` pointing at an absolute build-machine path (e.g.
`_deps/png-build`) works fine on the Simulator (shares the host filesystem) but fails with `dyld: Library not
loaded` on a real device. Fix: copy the dylib into the app bundle's `Frameworks/` folder, then
`install_name_tool -delete_rpath <absolute path> -add_rpath @executable_path/Frameworks` on the executable, then
re-sign both the dylib and the whole app bundle.

**`xcrun devicectl` usage:** `device copy to/from --domain-type appDataContainer --domain-identifier <bundle-id>
--destination <relative-path>` (relative to the app's sandbox root); `device info files --subdirectory <path>` (not
`--path`) to list a container's contents; `device process launch [--console] --device <id> <bundle-id>` to launch.
`--console` streaming is unreliable/delayed in this setup — pull the app's own `Logs/brawl_<ts>_pid<pid>/console.log`
via `devicectl device copy from` instead when `--console` shows nothing despite the process clearly running (check
with `device info processes`). Every `devicectl` invocation prints a benign, ignorable boilerplate error
("Failed to load provisioning paramter list... No provider was found") — not a real failure signal.

**Build-directory staleness ("the copy gotcha"):** `tools/build.py` copies the whole `wiicompiled/` tree into
`build/<dir>/source/wiicompiled/` at the start of a build; CMake configures read from that copy, not the live repo.
Editing the live repo (including via `git merge`) has no effect on an existing build directory. Don't hand-copy
individual changed files into the build copy — fully regenerate the build directory from the live repo via
`tools/build.py`/`build.cmake` instead, especially after a merge that touches multiple files.

**`tools/build.py` needs Python 3.12 directly, not the pyenv shim:** pass
`-DPython3_EXECUTABLE=/Users/brix/.pyenv/versions/3.12.10/bin/python3.12` (found via `pyenv versions`) — CMake's
`find_package(Python3)` cannot run the `~/.pyenv/shims/python3.12` shim directly.

**`SDL_MAIN_HANDLED` must be excluded for iOS** in `wiicompiled/runtime/cmake/PublicProducts.cmake` (both the
`mkw_runtime_common` and per-product `target_compile_definitions` calls) — it neutralizes `SDL3/SDL_main.h`'s
`main()`→`SDL_main()` renaming macro, which iOS needs to reach `UIApplicationMain` through SDL's own UIKit app
delegate. Already fixed on branch `ios`; worth remembering if it ever regresses from an upstream merge, the way
`window_mac.mm`/AppKit did (see [[emissaryrecomp-ios-port]]).

**The `wiicompiled/ios/App/*.xcodeproj` is generated by XcodeGen, not committed** (`.gitignore`'d). Its
`project.yml` uses `sources: [{path: Sources}]` — a whole-folder reference, auto-discovering every file in
`Sources/` at generate time. **Discovered 2026-12-11: the checked-in `.xcodeproj` on disk had gone stale and was
silently missing every Swift file added since the last `xcodegen generate`** (half the app's own files -
`GameActivity.swift`, `Online.swift`, `ProjectPlusDownload.swift`, `Fat32Image.swift`, `WiiDisc.swift`,
`DiscImport.swift`, `ProjectPlusSetup.swift` - were never actually in the build target, so none of that code had
been compiled since it was written, despite being committed and described as "ported"). **Before building after
pulling or writing new Swift files, always run `xcodegen generate` from `wiicompiled/ios/App/` first**
(`xcodegen` is a Homebrew-installed binary at `~/.local/bin/xcodegen` on this Mac) — a build that "succeeds" without
it may just be skipping half the target. This is also why real pre-existing bugs (a UTF16-from-bytes decode, two
UInt64/UInt32 mismatches, a missing `override`, a buffer-exclusivity violation) sat undiscovered across multiple
commits: they were never actually compiled before 2026-12-11's full rebuild.

**`compression_stream()` (Apple's Compression framework) has no zero-arg init on iOS SDK 26.4** - `missing
arguments for parameters 'dst_ptr', 'dst_size', 'src_ptr', 'src_size', 'state' in call`. Older SDKs synthesized one
(code already shipping used `private var stream = compression_stream()` and presumably built fine on whatever SDK
it was last actually compiled against — see the xcodegen gotcha above for why that may never have been this SDK).
Fix: construct with dummy non-null pointers that get overwritten before every real use —
`compression_stream(dst_ptr: UnsafeMutablePointer<UInt8>(bitPattern: 1)!, dst_size: 0, src_ptr:
UnsafePointer<UInt8>(bitPattern: 1)!, src_size: 0, state: nil)` — since `compression_stream_init` only needs to set
up `state`, and `dst_ptr`/`src_ptr`/sizes are always assigned immediately before every `compression_stream_process`
call anyway.

**Reaching the iPad without a cable:** `xcrun xctrace list devices` lists it under "Devices Offline" when
disconnected, but `xcrun devicectl list devices` can still show it `available (paired)` reachable over the network
(Wi-Fi sync), with a `coredevice.local` hostname and its own UUID (different from the `xctrace`/pairing UUID used
for `-destination id=...` in `xcodebuild`). Use that devicectl UUID for `xcodebuild -destination 'id=<uuid>'`,
`devicectl device install app --device <uuid> <path-to-.app>`, and `devicectl device process launch --device
<uuid> <bundle-id>` — all work fine over the network, no cable needed, as long as devicectl lists it
`available (paired)`. Every `devicectl` call prints the same benign "Failed to load provisioning paramter list...
No provider was found" line first regardless of outcome — ignore it, check the actual command result below it.

**Confirming an app launched without `--console` or computer-use:** `devicectl device info processes --device
<uuid> | grep -i <bundle-name>` after `device process launch` and a couple seconds' `sleep` — if the pid is listed
and still there after a few seconds, the app didn't crash on launch. Not a substitute for actually exercising the
UI, but is a fast, scriptable smoke test after every rebuild when no on-device interaction is available.

**Autonomous tap-driving on the real iPad: XCUITest, not computer-use.** `xcodebuild test` against a real device
sends genuine touch events through Apple's own on-device testing infra (`testmanagerd`) — no mirroring or
screen-control tool needed, and it works even into the launcher's `WKWebView` content (brawlonline.net's own React
UI): XCUITest's accessibility bridge sees web buttons/links as ordinary `XCUIElement`s (`app.buttons["Play
unranked"]`, `app.links["Match history"]`, etc.) as long as the page exposes accessible roles/labels, which this
one does throughout (confirmed via a full tree dump 2026-12-12). The project already had a
`BrawlOnlineLauncherUITests` target (`project.yml`, `type: bundle.ui-testing`) wired into the `BrawlOnlineLauncher`
scheme — a prior session's throwaway `UITests/DolphinSettingsUITests.swift` demonstrated the pattern for native
UIKit elements only. Added `UITests/LauncherTapUITests.swift` 2026-12-12: a reusable two-test harness —
`testDumpTree()` dumps the whole accessibility tree (every element's type/label/value), `testTap()` walks a
hardcoded `kLabelChain` of labels, tapping each in sequence in one launch (**app state does not persist across
`XCUIApplication().launch()` calls** — `setUp` terminates the app every run, so a multi-step flow like "tap Launch
Project+, then tap the Confirm code dialog that opens" must be one `kLabelChain`, not two separate test runs).
Edit the constants and rerun; there's no way to parameterize a real device's XCTest process via environment
variables the way `XCUIApplication.launchEnvironment` can for the app-under-test, since the test process runs on
the device and does not inherit this Mac's shell environment.

**`print()` from a real-device XCTest process is not captured anywhere reachable** — not in `xcodebuild test`'s own
stdout, not in `xcresulttool get log --type console`, not in `xcresulttool get test-results activities`. Use
`XCTAttachment` instead (`XCTAttachment(string:)` for text, `XCTAttachment(screenshot: app.screenshot())` for
images; set `.lifetime = .keepAlways` and call `add(_:)`), then after the run: `xcrun xcresulttool export
attachments --path <run>.xcresult --output-path <dir> --test-id "<ClassName>/<testMethod>()"` (quote the test-id;
it ends in `()`) — writes each attachment plus a `manifest.json` mapping UUIDs to suggested names. Pass
`-resultBundlePath <path>.xcresult` to `xcodebuild test` to get a predictable path for this (otherwise it's under
`~/Library/Developer/Xcode/DerivedData/.../Logs/Test/...`, timestamped).

**Real-device UI testing needs `-allowProvisioningUpdates`** (no GUI Xcode involved) for the generated
`net.brawlonline.BrawlOnlineLauncherUITests.xctrunner` bundle id the first time, same as the app itself. Also: if
`xcodebuild test` fails with `Timed out while enabling automation mode`, the iPad's screen was very likely locked
at the moment the test tried to take over — ask the user to unlock it and leave it awake, then retry; this is not
a flaky/retry-blindly error.

**A stale on-device install can survive even a full clean rebuild, a forced `devicectl install app`, AND a verified
binary — the real cause is a stale `CFBundleVersion`, not a skipped reinstall step.** 2026-12-12: after fixing and
marker-verifying the `SDL_SetMainReady` bug (see [[emissaryrecomp-ios-port]]), the *old* crash kept reproducing on
every XCUITest tap of Launch, again and again, surviving every escalating workaround tried in order: (1) an
explicit `devicectl device install app` before testing — still crashed; (2) deleting DerivedData entirely and doing
a from-scratch clean build, then verifying with `grep -a -c "not built with video support"` and `nm | grep
SDL_SetMainReady` on the resulting binary *before* installing it (0 matches / present, i.e. genuinely the fixed
binary) — installed that exact, verified binary, and the very next `xcodebuild test` run crashed with the exact old
error again, from a binary at the exact same on-disk path, built at the exact same minute, that had just tested
clean seconds earlier (re-checking DerivedData immediately after confirmed it still had the fix). The real cause:
`project.yml`'s `CURRENT_PROJECT_VERSION` (`CFBundleVersion`) had never changed across any of this — it was hardcoded
to `'1'` the whole time. Something in the install path `xcodebuild test` uses internally (not plain `devicectl
install app`, which alone did appear to install correctly when checked by container UUID) evidently keys off the
bundle version rather than binary content to decide whether the already-installed app needs replacing, so it kept
re-deploying old bytes under a technically-"fresh" build. **Fix: bump `CURRENT_PROJECT_VERSION` in `project.yml`
(and re-run `xcodegen generate`) whenever a change must be guaranteed to actually reach the device** — don't trust
reinstalling alone, and don't trust a verified-clean DerivedData binary alone either; only a version bump reliably
forced every install path to treat it as new. If a fix mysteriously "regresses" after a clean rebuild that strings/nm
prove is correct, suspect this before anything else.

**2026-12-12, touch-controls bring-up: `wiicompiled/ios/App/EmissaryBridge/EmissaryBridge.h` is a separate
committed copy of the header from `wiicompiled/runtime/src/ios/EmissaryBridge.h` — the Xcode bridging header
imports the former, not the latter.** Editing only the `runtime/src/ios/` original and rebuilding
`libEmissaryRecomp.a` is not enough: Swift will fail with `Cannot find 'EmissaryBridge_Whatever' in scope` with no
hint why, because the declaration it sees is still the old committed copy. Any `EmissaryBridge.h` edit needs
`cp wiicompiled/runtime/src/ios/EmissaryBridge.h wiicompiled/ios/App/EmissaryBridge/EmissaryBridge.h` afterward —
do this *before* rebuilding the Swift app, every time.

**A Swift class can't have a stored property and a zero-arg method sharing a base name.** `let start =
Control(...)` (a GameCube Start-button control) alongside `func start() { ... }` (a lifecycle method) in the same
class is "Invalid redeclaration of 'start()'" — Swift's overload resolution doesn't disambiguate a nullary
property read from a nullary method call here. Rename one (e.g. `beginPolling()`); don't assume a property and a
method can always coexist just because their "shapes" differ.

**`LauncherBridge`'s `bridge.handle(...)` closures (reached from the launcher's WKWebView JS bridge — e.g.
`launchNetplayDolphin` → `LauncherGame.startEmissary`) do not run on the main thread.** Touching UIKit (creating a
`UIWindow`/`UIView`, anything view-related) synchronously from inside one doesn't reliably crash — it can just hang
silently instead: the app process stays alive but stops responding to anything (XCUITest reports "cannot request
screenshot data because it does not exist" even though `devicectl device info processes` still lists the pid), and
the only visible symptom in an `xcresult` is a vague "Multiple Runtime Warnings" entry, no crash log at all. Any
UIKit work triggered from inside a `bridge.handle` callback must be hopped with `DispatchQueue.main.async { ... }`
first — this is exactly the bug `TouchControls.attach(to:)` had (called straight out of `startEmissary`), fixed by
wrapping it, matching the pattern already used for `EmissaryBridge_Start`'s own exit callback.

**WiiCompiled's own per-session logs are the right first place to check for an *engine-level* failure — they catch
things the system crash reporter (`devicectl ... --domain-type systemCrashLogs`, `.ips` files) never sees at all.**
Each engine session writes to `Library/Application Support/WiiCompiled/Logs/brawl_<unix-ts>_pid<pid>/` in the
app's own sandbox (pull with `devicectl device copy from --domain-type appDataContainer --domain-identifier
net.brawlonline.emissary --source "/Library/Application Support/WiiCompiled/Logs/<dir>/console.log" --destination
<a FILE path, not a directory — devicectl errors "Is a directory" if given one for a single-file source>`) —
`console.log` always, plus `crash_terminate.txt` (an unhandled/non-std C++ exception) or `crash_dvd_root.txt` when
the engine itself terminates abnormally. 2026-12-12: spent three separate `systemCrashLogs` pulls (with
increasingly long delays, on the theory it just hadn't synced yet) chasing a phantom "crash" during touch-controls
bring-up before realizing the *engine's own* logs had the real answer the whole time, with zero sync delay — check
these first, before `systemCrashLogs`, whenever "Launch Project+" fails and the app process later shows up gone.
(Use `devicectl device info files --domain-type appDataContainer --domain-identifier net.brawlonline.emissary
--subdirectory "/Library/Application Support/WiiCompiled/Logs"` to list sessions and find the newest one by
timestamp — do NOT assume `Documents/Logs`, which doesn't exist; an earlier note's guess at that path was wrong.)

**A "crash" that reproduces identically across multiple fresh rebuilds, with no crash log anywhere, might not be
caused by whatever you're actively changing at all — check whether it reproduces on a build from *before* today's
work, via the engine's own log history, before assuming your code regressed something.** 2026-12-12: touch-controls
bring-up kept failing "Launch Project+" with the exact same `aurora::window`/SDL-video-init/`FATAL abort signal 6`
pattern across a main-thread-bug fix, a stale-install version bump, and a warm-vs-cold-shader-cache rule-out —
until checking the *oldest* WiiCompiled log session from that same day showed the identical failure in a build from
before any touch-controls code existed, and the most recent genuinely-successful boot was from the *previous day*.
This reframed the whole debugging session: it wasn't a touch-controls regression, it was a separate, pre-existing,
more severe bug (nothing can currently boot to gameplay on this device at all) that happened to start blocking
verification at the same time. Bisecting by timestamp against this per-session log history is cheap and decisive —
do it early next time a "crash" survives more than one unrelated fix attempt.

**`devicectl device uninstall app` is destructive and NOT an equivalent, harmless alternative to the
`CURRENT_PROJECT_VERSION` bump for ruling out stale-install caching — it wipes the app's entire data container,
both `Library` and `Documents`.** 2026-12-12: reached for a full uninstall (plus a version bump) as a "maximally
clean" test while chasing the SDL-video-init regression above, and it genuinely deleted the user's already-imported
~8 GiB Brawl disc image (`Documents/game/`) and sign-in data (`Documents/User/Online/user.json`) - both of which
took real one-time effort to set up (a legitimately-owned disc the user provided, and sign-in data from a separate
PC-side tool) and can't be fabricated or recovered by re-running anything locally. The established,
**non-destructive** fix for this exact caching bug is just bumping `project.yml`'s `CURRENT_PROJECT_VERSION` (as
already done twice before this, `1`->`2` and `2`->`3`) - try that alone and confirm it's actually insufficient
before ever reaching for a full uninstall again, and if a clean-slate test is ever genuinely needed, ask the user
first given it destroys locally-stored progress (disc import, sign-in) that only they can redo.

**Recovery from the above, 2026-12-12: the wiped Brawl disc image was successfully re-imported purely through
XCUITest automation, no human tapping.** The user said to use the in-app file picker and navigate to "downloads"
(then clarified "iCloud downloads" specifically) to re-select the disc. Key findings, useful for any future
picker-driving task:
- The in-app "Select" button (Settings > Game > Brawl Disc Image > Select) calls
  `LauncherViewController.pickFile()`, which presents a system `UIDocumentPickerViewController`. **This picker DOES
  appear in the same app's own `XCUIApplication()` accessibility tree** (no separate `XCUIApplication(bundleIdentifier:
  "com.apple.DocumentsApp")` needed - that bundle id was never running foreground during this). An early attempt
  that captured the tree too soon after tapping "Select" (no explicit wait) showed no change and no screenshot -
  purely a timing issue, not a cross-process one; waiting ~10s after the tap is enough for it to fully present.
- Picker structure: sidebar is a `CollectionView identifier: 'Browse View'` with cells like
  `DOC.sidebar.item.iCloud Drive`, `DOC.sidebar.item.Downloads` (label 'Downloads'), etc. The file grid itself is a
  **separate** `CollectionView identifier: 'File View'` - don't use `app.collectionViews.firstMatch` for the file
  grid, it matches the sidebar first; query `app.collectionViews["File View"]` by identifier instead.
  `app.collectionViews["File View"].swipeUp()` scrolls it to reveal more files (sorted alphabetically; the disc
  image, starting with "S", was past the first screen of ~19 items).
- The default "Downloads" shown (already selected in the sidebar, no need to tap "iCloud Drive" separately) was
  confirmed via the browsing-root container's own identifier - `DOC.browsingRoot Source:
  com.apple.CloudDocs.iCloudDriveFileProvider/<uuid>, Title: Downloads` - meaning the iPad's Downloads folder is
  natively iCloud-backed here, so "Downloads" and "iCloud Downloads" were the same folder; no separate navigation
  step was actually needed despite the user's two-part instruction.
- Tapping a file cell (`app.cells["<Name>, <ext>"]`, e.g. `"Super Smash Bros. Brawl (USA) (Rev 2).iso, iso"`) then
  `app.buttons["Open"]` returns the path to `pickFile()`'s delegate callback, which hands it to the bridge/JS layer
  that auto-starts `checkValidIso`/`DiscImport.run` immediately - no separate "start import" action needed.
- **XCTest tears down the app-under-test when a test method returns, which can interrupt a long-running import
  started inside that test** - a first attempt with only a fixed 20s post-"Open" sleep ended with the UI frozen at
  "Verifying... 87%" and the app process gone (confirmed via `devicectl device info processes`) immediately after.
  Fix: **poll for the actual completion signal instead of sleeping a fixed duration** - looped
  `app.staticTexts["Valid"].exists || app.staticTexts["Invalid"].exists` every 2s, up to a generous timeout (2
  minutes was plenty) - import of this 8.51 GB disc actually completes in well under 30s on this hardware once
  given the chance to finish uninterrupted. Confirmed success two ways: the UI's "final validation status: Valid"
  and directly via `devicectl device info files --domain-type appDataContainer --domain-identifier
  net.brawlonline.emissary --subdirectory "/Documents/game"` showing a fully-populated `sys/`/`files/` tree
  (`main.dol`, `boot.bin`, `ticket.bin`, etc.).
- The diagnostic test method written for this (`testDocumentPicker()` in `LauncherTapUITests.swift`) was reverted
  via `git checkout --` after use, per the established pattern of not accumulating one-off exploration code in that
  file - only the general-purpose `testTap()`/`testDumpTree()` harness remains committed.

**MAJOR, 2026-12-12: the "SDL not built with video support" engine-boot crash's real cause, after many hours and
multiple full rebuild/reinstall/retest cycles across `CURRENT_PROJECT_VERSION` 4→8, was *not* the engine's own SDL3
build at all - it was `wiicompiled/ios/App/DolphinBridge/libdolphinbridge.dylib` (Dolphin's separately pre-built
config-system bridge, see its own README above) leaking ~3000 of Dolphin's internal symbols from its dynamic export
table, including its own `SDL_InitSubSystem`/`SDL_SetError`/`SDL_GetError`/`SDL_Init` - Dolphin vendors its own SDL2
for `ControllerInterface/SDL` (controller input only, built without video support), and that FetchContent'd copy
compiles with default (visible) symbol visibility despite Dolphin's own project-wide `-fvisibility=hidden`.** Since
`libdolphinbridge.dylib` links into the same app executable as the engine's own, separately-built-and-merged SDL3
(`libEmissaryRecomp.a`), **ld64 prefers a linked dylib's exported symbol over a static archive's for the same
symbol name** - so every call the engine made into its own SDL3 (`SDL_InitSubSystem`, and in fact the entire
`SDL.c.o` translation unit - confirmed via `nm`, it was never even pulled into the final link) was silently
satisfied by Dolphin's unrelated, video-disabled SDL2 instead. This is why every earlier hypothesis checked out
clean and the crash still reproduced identically: the engine's own SDL3 build, object files, and merged archive
were never actually running.
- **How this was finally found:** `xcrun dyld_info -exports <dylib>` on the **arm64 slice specifically** (an
  earlier `nm -gU`/`xcrun dyldinfo -export` check without `-arch` had silently defaulted to the x86_64 slice, which
  only exports the intended 16 `DolphinBridge_*` functions - the arm64 slice, the one actually running on the
  iPad, had ~3000 exports). A Python raw byte search (`b'video support' in data`) on the final linked main
  executable conclusively proved the literal error string was absent there, while the same search on
  `libdolphinbridge.dylib` found it - the two facts only make sense together once you know a second, independent
  SDL copy is in the same process. `nm -u <executable> | grep SDL_InitSubSystem` showing it `U` (undefined/imported)
  rather than `T` (locally defined), despite the symbol being verifiably present and correctly defined inside
  `libEmissaryRecomp.a` itself (checked via `nm` on the archive directly), was the key piece of evidence that this
  was a link-time symbol-resolution issue, not a compile/build-config one.
- **Fix:** in `brawlonline.net/dolphin/Source/iOS/bridge/CMakeLists.txt`, added
  `target_link_options(dolphinbridge PRIVATE "-Wl,-exported_symbols_list,${CMAKE_CURRENT_SOURCE_DIR}/dolphinbridge.exp")`
  with a new `dolphinbridge.exp` listing exactly the 16 real `_DolphinBridge_*` symbols from `DolphinBridge.h` - an
  explicit linker export list is more robust than chasing down why `-fvisibility=hidden` wasn't reaching SDL2's own
  FetchContent'd target. Rebuilt per the dylib's own README instructions, confirmed via `dyld_info -exports` the
  new dylib's arm64 slice exports exactly those 16 symbols and zero `SDL_*` ones, then copied the rebuilt dylib
  into `wiicompiled/ios/App/DolphinBridge/libdolphinbridge.dylib` (still not tracked in git, per that folder's
  README) and bumped `CURRENT_PROJECT_VERSION`. **Downstream consequence of the fix actually linking the engine's
  own SDL3 for the first time:** the link then failed on missing CoreHaptics ObjC symbols from `SDL_mfijoystick.m.o`
  - `SDL_mfijoystick.m.o` (SDL's MFi-controller-haptics code) had never actually been pulled into any previous
  build either, since the broken dylib absorbed those symbol references too. Fixed by adding
  `- sdk: CoreHaptics.framework` to `wiicompiled/ios/App/project.yml` (SDL3's own CMakeLists.txt links it too,
  weakly, for the same MFi-rumble reason). **If any other SDL-related "missing symbol" link error appears after a
  dolphinbridge rebuild, suspect the same cause first: a piece of the engine's own SDL3 that was previously masked
  by the dylib's leaked symbols, now linking for real and needing a framework project.yml never had to list before.**
- **Confirmed fixed, 2026-12-12 (`CURRENT_PROJECT_VERSION` 8):** engine log shows `Graphics device: Apple A17 Pro
  GPU on metal`, successful swapchain/framebuffer setup, loads the actual game disc (RSBE01) - no
  "SDL not built with video support" anywhere. **First time this has booted past engine init on iOS.** It still
  crashes shortly after, in `settings_overlay::InitializeRuntimeSettings` → `aurora::window::set_display_mode` →
  `SDL_SetWindowFullscreenMode` → UIKit calls, with "Main Thread Checker: UI API called on a background thread" -
  a separate, narrower main-thread-violation bug (same underlying class of issue as the `aurora_initialize`
  dispatch fix below, just a different call site not yet covered by it) - see [[emissaryrecomp-ios-port]] for
  current status.
- A `dispatch_sync_f(dispatch_get_main_queue(), ...)` wrapper was added around `aurora_initialize` in
  `wiicompiled/runtime/src/main.cpp` (guarded `#if defined(__APPLE__) && TARGET_OS_IPHONE && defined(MKW_IOS_EMBEDDED)`)
  while chasing this bug, on the theory that SDL's own main-thread requirement for video init was the cause. It
  turned out NOT to be - the dylib symbol collision was - but it's architecturally correct and worth keeping
  regardless (`EmissaryBridge_Start` runs the whole engine on a detached background thread, and SDL's own source
  comment says "we initialize video on the main thread - on Apple platforms this is a requirement"). Kept and
  committed alongside the real fix. Don't rediscover this as a dead end if the video crash ever returns - check the
  dolphinbridge export list first.

**2026-12-12 (very late): `xcodebuild test` creates a brand-new Data-container UUID on every single invocation,
even with zero app/binary changes between runs - confirmed 3 times in a row.** Chasing the final DVD-root blocker
(see [[emissaryrecomp-ios-port]]), the app's Data container UUID (visible in the engine's own
`[runtime-config] /private/var/.../Containers/Data/Application/<UUID>/.../Config.toml loaded ...` log line, and in
`devicectl device info processes`' bundle path) changed on every `xcodebuild test` run: `1955BAE6-...` ->
`5C40A964-...` -> `D1CEBC0B-...` -> `EEFD1060-...`. **Despite this, every file already in the container (Config.toml,
a manually-transferred 8.5 GB `dvd.iso`, the seeded NAND tree) survived into the "new" container byte-for-byte** -
this looks like an in-place rename, not a real wipe, but **any `dvd_root` (or similar) value written as an
*absolute* path containing the old UUID goes stale on the very next test run even though the referenced file is
still right there** - this cost two wasted retries before the pattern was recognized. **Takeaway for any future
test involving a file manually placed in the container via `devicectl device copy to`: never reference it by an
absolute path baked into a config value if there's a relative-path alternative - prefer one, since the UUID is not
stable across `xcodebuild test` runs even when nothing else changes.**

**A plain `devicectl device process launch` does NOT retrigger `EmissaryBridge_Start` - it only reopens the
launcher's existing WKWebView UI at whatever screen it was last on.** This was wrongly assumed safe earlier (chosen
specifically to avoid `xcodebuild test`'s reinstall-and-new-container behavior above) - but the engine only starts
from the real UI tap chain (`"Launch Project+"` etc.), which requires XCUITest; a bare process relaunch leaves the
app sitting at its idle/menu screen with no new `brawl_<ts>_pid<pid>` log session ever appearing, even after
several minutes' wait. **If a relaunch needs to actually start gameplay (not just confirm the process doesn't
crash on cold boot), it must go through `LauncherTapUITests.swift`'s tap chain, accepting the container-UUID churn
noted above as the cost of doing so** - there is currently no way to both (a) drive the real UI tap sequence and
(b) avoid a fresh container UUID on this device/toolchain combination.

**A dramatically larger `console.log` than every previous attempt (e.g. 57 KB vs. the usual 8-20 KB for an
early-crash log) is itself a strong, cheap-to-check signal of real forward progress before even reading the
content** - worth checking file size first when triaging a new session's log during a long debugging arc.

- XCUITest `app.coordinate(withNormalizedOffset:)` maps against the launcher's portrait window, not SDL's landscape
  one, once the game runs - offsets land in the wrong place. Don't use SpringBoard coordinates instead (backgrounds
  the app, can tap home-screen icons). Engine crash artifacts: `Logs/<session>/crash_*.txt` in the app container;
  system ones via `devicectl device info files --domain-type systemCrashLogs`.
- macOS has no PIL; crop/rotate/shrink screenshots with `sips -c H W --cropOffset Y X`, `sips -r 180 -Z 700`.

## 2026-12-13 (afternoon) tooling notes
- `xcodebuild test` / UI tests start failing with "Timed out while enabling automation mode" after the app has been
  left running or the device has been busy for a while; the plain `devicectl install/launch` path keeps working.
  Terminate the app (`devicectl device process terminate --pid`) before retrying. Per
  [[feedback_dont_chase_test_tooling_bugs]], prefer engine-log evidence (`console.log`) over screenshots.
- Launch flags go after `--` in `devicectl device process launch ... -- -Flag`.
- A temporary launch-arg that triggers a bridge action (e.g. `-DiagPlay` calling launchNetplayDolphin) is the quickest
  way to drive the app without the UI test; remove it before committing.
- iOS kills an app silently (jetsam, no crash log) on memory growth: log `phys_footprint` via `task_info(TASK_VM_INFO)`.
- Changelog modal on the launcher blocks taps; `tap()` on its Close doesn't register, tap by coordinate.
