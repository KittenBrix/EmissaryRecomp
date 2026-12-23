---
name: emissaryrecomp-ios-port
description: "Status and next steps for the BrawlOnline/EmissaryRecomp iOS port (branch `ios`): solo play incl. a whole match by touch, background survival, resizable/portrait window all work on iPad; multiplayer (2nd device), AppUpdate, CI, soak test remain"
metadata:
  type: project
---

Porting BrawlOnline (kittenbrix/emissaryrecomp, kittenbrix/brawlonline.net) to iOS/iPadOS on branch `ios` of
`/Users/brix/Desktop/code/emissaryrecomp`. Standing instruction: port every remaining Android-only feature to
Swift (first pass for all of them) before doing any more device testing — iterate on what doesn't work afterward.
Also standing: commit after every milestone, and keep testing on the connected iPad (reachable over the network via
`devicectl` even when not cabled - see [[emissaryrecomp-ios-build-notes]]).

**Why:** the engine itself (EmissaryRecomp) already boots and runs real gameplay on the user's real iPad (confirmed
2026-12-11: full HLE boot, Metal init on the A17 Pro GPU, live audio, past the title screen) via a standalone native
build. The remaining work ported here is the Android app shell's Java classes to Swift, so the **launcher app**
(`BrawlOnlineLauncher`, the Xcode/xcodegen project at `wiicompiled/ios/App`) has the same features. The engine is
not yet linked into that launcher app's process (`launchNetplayDolphin` deliberately throws ENOSYS) - that's the
next big milestone after the shell reaches parity, per docs/ios.md step 3/4.

## State as of 2026-12-11, commits `5c6e7ec` and `536bfcd` on branch `ios`

Every remaining Android app-shell feature now has a first pass ported, each built and run on the real iPad
(pid confirmed alive post-launch via `devicectl`), **none exercised end-to-end through the actual launcher UI by
hand yet** (no interactive on-device tapping this session - computer-use is off, see
[[emissaryrecomp-ios-build-notes]]):

- `GameCards.swift` (commit `5c6e7ec`) — the built-in games' generic SD-card assembly backend every game page in
  the launcher calls (not just Brawl): `android:cardAssemble` (pack.ts assembleCard: chunk-indexed card from a
  store pack or a plain card file), `android:cardAssembleFiles` (card_files.ts assembleFromFiles: card from a file
  list, pieces kept/copied-from-an-older-local-card/fetched), `android:cardFromZip` (games.ts fromSource: launcher
  file + card out of the makers' zip by HTTP Range requests, unpacked and hash-verified chunk by chunk),
  `android:copyFile`, `android:freeBytes`, `android:onlinePlugin`. All previously unhandled (ENOSYS); this was
  **the last structural gap** in the backend logic.
  - Concurrent chunk/piece downloads use raw `pread`/`pwrite` on a POSIX fd, not `FileHandle` seek+read/write:
    multiple worker threads touch the same file, and positional pread/pwrite (unlike a shared seek position) are
    safe for concurrent callers - mirrors Java's `FileChannel` positional I/O exactly.
- `showOpenDialog`'s Brawl disc image picker (commit `536bfcd`) — `LauncherViewController.pickFile()` presents a
  `UIDocumentPickerViewController` opened in place (not `asCopy: true` - a disc image is multi-GB) and blocks the
  calling bridge thread until the player picks or cancels, the iOS twin of Android's
  `LauncherActivity.pickFile`/`CompletableFuture`. A `static weak var current` lets `LauncherGame`'s handler (which
  only has the bridge, no view controller) reach one to present from, mirroring Android's `bridge.activity()`.
  `DiscImport.run` already expected a security-scoped URL from this picker (its doc comment said so, written
  before the picker existed); this finally produces one.
- Everything from the previous session (`Fat32Image.swift`, `WiiDisc.swift`/`DiscImport.swift`,
  `ProjectPlusDownload.swift`/`ProjectPlusSetup.swift`, `Online.swift`/`GameActivity.swift`) is unchanged in scope,
  but **three real pre-existing bugs in it were only now caught**, because the `.xcodeproj` had been stale and
  silently excluding half the `Sources` folder since before this port started (see "the xcodegen gotcha" below):
  a UTF16-from-raw-bytes decode bug and two `UInt64`/`UInt32` mismatches in `Fat32Image.swift`'s VFAT long-name and
  FAT-chain code, and a non-`override`-marked throwing initializer plus a buffer-exclusivity violation in
  `WiiDisc.swift`. All fixed in commit `5c6e7ec`.

**Not applicable to iOS (no port needed, confirmed again this pass):** `AppUpdate.java` (App Store handles
updates), `AppFilesProvider.java` (`UIFileSharingEnabled` already exposes Documents), `EmissaryPack.java` (engine
ships built-in, not downloaded), `DolphinEngine.java` (no Dolphin/JIT on iOS - the existing ENOSYS stubs in
`LauncherGame.swift` are the permanently-correct answer).

**Deliberately deferred, not a gap:** `TouchControls.java` (per docs/ios.md: MFi/game-controller input first,
touch later) and `GamePerformance.java` (Wi-Fi low-latency lock + sustained-perf mode "while a game is on screen" -
meaningless until the engine is actually linked into this launcher app's process and Play works, which hasn't
happened yet).

**Also confirmed 2026-12-11 (same day, user asked to also test in the Simulator):** the launcher shell builds and
boots clean in the iOS Simulator too, not just the real iPad — `BrawlOnlineLauncher` launched on "iPad mini (A17
Pro)" Simulator, WKWebView rendered the real launcher UI (login screen), zero error-level log lines over several
seconds idle. Needed one local-only fix first (not committed, dylib isn't tracked in git): the checked-in
`libdolphinbridge.dylib` only had an arm64 (device) slice, so Simulator linking failed on every `DolphinBridge_*`
symbol; fixed by `lipo`-combining it with a stub x86_64 slice (see [[emissaryrecomp-ios-build-notes]] for the exact
steps - redo this after any real dylib refresh). This means the Simulator is now a legitimate fast-iteration option
for launcher-only code (GameCards, bridge endpoints, UIKit screens) going forward, even though it's still a dead
end for the actual engine/gameplay (Metal/Apple-Silicon-only, see build notes) — but there's still no UI-automation
tool for it this session (computer-use is off, and claude-in-chrome only reaches Chrome tabs), so this was a
build+launch+log-check smoke test, not interactive tapping.

## How to pick this up

The backend-logic porting pass (the user's "first pass for everything" instruction) is now believed complete for
every Android feature that's applicable pre-engine-link. Next:

1. **Device-test what's ported so far**, per the user's standing instruction. This session confirmed each build
   boots (process alive post-launch on the iPad; clean boot + no error logs in the Simulator) - nobody has tapped
   through Settings > Game > Brawl Disc Image, a built-in game's download/assemble flow, or Project+'s download by
   hand yet, on either the device or the Simulator. If computer-use is available in a future session, use it to
   drive the launcher UI directly; otherwise reason about correctness from the Swift source and keep relying on
   build success + process-alive/log checks, flagging anything that needs a human tap.
2. **Link EmissaryRecomp into the launcher app's process** (docs/ios.md step 3/4): `launchNetplayDolphin` and
   `android:playback` currently throw ENOSYS on purpose. This is the actual remaining parity gap for *playing* a
   match, as opposed to the launcher shell around it. Likely the single biggest remaining task.

   **The real blocker, found 2026-12-11 and not yet fixed:** confirmed by reading
   `_deps/sdl-src/src/video/uikit/SDL_uikitappdelegate.m` in the already-working standalone build
   (`build/ios-device/native/WiiCompiled.app` / `build/ios-sim/native/WiiCompiled.app`, built straight from
   `wiicompiled/runtime`'s own CMake, no launcher involved) - on iOS, `SDL_RunApp` calls `UIApplicationMain(argc,
   argv, nil, name)` directly, and `wiicompiled/runtime/src/main.cpp`'s iOS branch (`#include <SDL3/SDL_main.h>`,
   which renames `main` to `SDL_main`) lets SDL3 own the *entire* process's UIApplication lifecycle from its own
   `main()`. `UIApplicationMain` can only be called once per process, so the engine as it stands cannot be dropped
   into the launcher's own process (which already calls it, as any normal iOS app does) - this is not a CMake
   target-type problem (flipping `add_executable(WiiCompiled ...)` to `add_library(... SHARED ...)` the way Android
   already does for `MKW_PLATFORM_ANDROID` is necessary but not sufficient).
   - **The actual fix is engine-side, in `wiicompiled/runtime/src`, not launcher-side:** on an iOS "embedded"
     build variant, skip the `SDL3/SDL_main.h` include/macro in `main.cpp` entirely (so the engine doesn't define
     the process's `main` at all) and skip `SDL_RunApp`. Instead write new glue that does what
     `SDL_uikitappdelegate.m`/`SDL_uikitwindow.m` do internally when SDL owns the app, but attached to a
     `UIViewController`/`UIView` (with a `CAMetalLayer`) the *launcher* creates and presents, not one SDL creates
     for itself - check `SDL_uikitwindow.m`/`SDL_uikitmetalview.h` for whether `SDL_CreateWindowWithProperties`
     already supports wrapping an existing native UIKit window/view (there is real precedent for this pattern in
     other SDL3-embedding projects); if not, the glue needs to call `SDL_Init`/engine init directly and drive the
     frame loop off a `CADisplayLink`/timer that Swift owns and ticks through a new C-ABI entry point (same shape
     as `DolphinBridge.h`'s pattern: `EmissaryBridge_CreateViewController(...)`, `_Resume`, `_Pause`, `_Stop`),
     rather than off SDL's own run loop.
   - This also answers docs/ios.md's "no fork/exec, no second process - decide early, the runtime's global state on
     quit is the risk" open question: in-process is required (not a choice iOS allows otherwise), so that global
     state risk is real and will need actual handling (teardown/reinit) once this is implemented, not deferred.
   - **Design validated 2026-12-11, commit `8e7ae31`:** read `SDL_uikitwindow.m` - SDL3's UIKit window creation
     already supports `SDL_PROP_WINDOW_CREATE_WINDOWSCENE_POINTER` (a `UIWindowScene*` passed in via window-create
     properties), meaning SDL can create its window *inside an existing scene* instead of always making its own
     `UIWindow`/`UIApplication`. `wiicompiled/aurora-main/lib/window.cpp` already builds its window entirely
     through `SDL_CreateWindowWithProperties(props)` with a generic, already-extensible `props` object - so handing
     the launcher's own `UIWindowScene` through is a small, surgical addition at that one call site, not a deep
     rewrite. Added the first scaffolding piece in commit `8e7ae31`: a new `EmissaryBridge_Run(argc, argv)` entry
     point in `main.cpp`, guarded behind a `MKW_IOS_EMBEDDED` macro that's never defined by any CMake target yet -
     so it's dead code today, zero risk to the standalone build, but the design is now proven out, not just
     theorized. **Not yet done (the real remaining work, roughly in this order):**
     1. `Aurora_SetIOSHostWindowScene(void*)` in `window.cpp` - a setter aurora's `SDL_CreateWindowWithProperties`
        call checks (iOS-only, inert elsewhere) before creating its window, so it uses the handed-in scene when one
        was provided.
     2. A CMake target that actually defines `MKW_IOS_EMBEDDED` and builds the engine as a library (static, most
        likely - avoids dylib codesigning/rpath complications) the Swift launcher's Xcode project can link, the
        iOS analogue of `MKW_PLATFORM_ANDROID`'s `add_library(WiiCompiled SHARED ...)` branch in
        `PublicProducts.cmake` (~line 449) - but STATIC, not SHARED, since there's no JNI-style dynamic loading
        reason to need a dylib on iOS and a static lib avoids the `@rpath`/codesigning dance `DolphinBridge.dylib`
        already has to do (see [[emissaryrecomp-ios-build-notes]]).
     3. A new `EmissaryBridge.h`/`.cpp`, the iOS twin of `DolphinBridge.h` (C ABI, `DOLPHIN_BRIDGE_EXPORT`-style
        visibility): `EmissaryBridge_Run` needs to run on its own thread (it blocks until the game session ends,
        same as `RuntimeMain` always has), so the bridge needs thread lifecycle management plus a way to pass the
        `UIWindowScene` pointer and the launch environment (disc path, `sd.raw`, etc. - same `launch.env` shape
        `ApplyAndroidLaunchEnvironment` reads) across before starting that thread.
     4. Swift side: a new `GameViewController` (or similar) that creates/owns the `UIWindowScene` the engine should
        render into (likely the launcher's own, if single-window, or a dedicated one), calls into
        `EmissaryBridge_Run` on a background thread via the new bridge, and replaces `LauncherGame.swift`'s
        `launchNetplayDolphin`/`android:playback` ENOSYS stubs.
     - This now has a concrete, de-risked path - no longer blocked on an open design question, just on the
       implementation work above. Safe to pick up incrementally since every piece so far is additive/inert until
       wired together.
     - **Step 2 done and real-build-verified, commit `83d8a53`:** added `option(MKW_IOS_EMBEDDED ...)` to
       `PublicProducts.cmake` (~line 446) - when ON, the existing `WiiCompiled` target itself becomes
       `add_library(WiiCompiled STATIC ${MKW_BASE_REGISTRATION_SOURCES})` and defines `MKW_IOS_EMBEDDED` on
       `mkw_runtime_common`, instead of a whole separate parallel target - reuses `mkw_configure_product` and the
       existing huge link-library list as-is, same pattern Android's `SHARED` branch and Windows'
       `MKW_ENGINE_MODULE` branch already use. OFF by default, so standalone builds are unaffected.
       **Found and fixed a real bug this surfaced:** the post-build expansion-gate check
       (`cmake/expansion_gate.py`, objdump-based host/guest instruction ratio) assumed a single linked Mach-O/ELF
       image and crashed ("start address should be less than stop address") against the new unlinked `.a` archive
       - fixed by skipping that `add_custom_command` for a `STATIC_LIBRARY`-typed target (the real check for that
       case belongs on the final linked binary once something actually links `libWiiCompiled.a` in, which doesn't
       exist yet). Verified via a real `cmake -DMKW_IOS_EMBEDDED=ON .` reconfigure + `ninja WiiCompiled` in
       `build/ios-device/native` (remember to sync `PublicProducts.cmake` into the build copy alongside
       `main.cpp`/`window.cpp` - this file needed it too, easy to forget): failed on the gate bug first, then
       linked `libWiiCompiled.a` successfully after the fix. **Reconfigured `build/ios-device/native` back to
       `-DMKW_IOS_EMBEDDED=OFF`** afterward, so that build dir is back to producing the standalone
       `WiiCompiled.app` - don't leave it stuck building a `.a` between sessions.
     - **docs/ios.md step 2's launch.env item done too, commit `11668b5`:** `EmissaryBridge_Run` now calls a new
       `ApplyIOSEmbeddedLaunchEnvironment()` (mirrors `ApplyAndroidLaunchEnvironment` almost verbatim) before
       `RuntimeMain` - reads `NAME=value` lines from `launch.env` in `ApplicationDataDirectory()`. Also
       build-verified under `-DMKW_IOS_EMBEDDED=ON`.
     - **Step 3 done and real-build-verified, commit `59b7dcf`:** `wiicompiled/runtime/src/ios/EmissaryBridge.h`/
       `.cpp` (new directory, modeled on `src/android/android_bridge.cpp`'s precedent - globbed into `SOURCES`
       automatically, no CMakeLists change). `EmissaryBridge_Start(window_scene, on_exit)` hands the
       `UIWindowScene` to `Aurora_SetIOSHostWindowScene` and runs `EmissaryBridge_Run` on a detached background
       thread (never blocks the caller - this is the one thing a plain blocking call couldn't do, since the
       launcher's UI thread must keep running), calling `on_exit(exit_code)` once that thread returns; an atomic
       compare-exchange flag (`EmissaryBridge_IsRunning`) stops a second session starting while one's live.
       Compiled out entirely unless `MKW_IOS_EMBEDDED` is on, same as every other piece so far.
     - **`wiicompiled/ios/App/EmissaryBridge/` scaffolded, commit `137bf49`:** `WiiCompiled` (built
       `-DMKW_IOS_EMBEDDED=ON`) merged with all ~80 static libraries it depends on (`libtool -static -filelist`,
       **not** a plain argument list - zsh doesn't word-split an unquoted multi-line variable the way bash does,
       so the naive version silently merges almost nothing; the directory's README documents the working command
       and this gotcha) into one `libEmissaryRecomp.a`, the same role `DolphinBridge/libdolphinbridge.dylib`
       already plays for Dolphin's config bridge - not committed (gitignored, hand-copied per the README), but
       `EmissaryBridge.h` is. Verified real: `lipo -info` → arm64, `ar -t | wc -l` → 1639 objects, `nm -g` shows
       `EmissaryBridge_Start`/`_IsRunning` defined and `Aurora_SetIOSHostWindowScene` both defined and referenced
       in the one archive.
     - **THE BIG MILESTONE, done 2026-12-11, commit `572b19b`: it links, and it runs.** Wired `project.yml`
       (`HEADER_SEARCH_PATHS`/`LIBRARY_SEARCH_PATHS` += `EmissaryBridge`, a plain `framework:` dependency on
       `EmissaryBridge/libEmissaryRecomp.a` with no `embed`/`codeSignOnCopy` - it's a static archive, merges
       straight into the executable, nothing to embed), added `EmissaryBridge.h` to the bridging header beside
       `DolphinBridge.h`. First build attempt failed fast with a real, cheap-to-fix bug: `EmissaryBridge.h` used
       C++'s `bool` with no `<stdbool.h>`, and the bridging header is parsed as plain Objective-C, not C++
       ("unknown type name 'bool'") - `DolphinBridge.h` had sidestepped this by using `int` everywhere; fixed
       with `#include <stdbool.h>`. **After that fix: `xcodebuild ... build` for the real device (arm64)
       succeeded** - all ~80 merged static libraries linked into the launcher alongside `DolphinBridge.dylib`
       with zero duplicate-symbol errors (the single biggest open risk flagged in `137bf49`, now resolved).
       Installed and launched on the real iPad via `devicectl` - the process stays alive, confirming the combined
       binary (launcher UI + the entire embedded engine) doesn't crash on startup.
     - **`launchNetplayDolphin` now actually calls `EmissaryBridge_Start`, done 2026-12-11, commits `366cd68`,
       `07bfafb`:** no `GameViewController` was needed - the handler itself (in `LauncherGame.swift`) checks
       `DiscImport.imported()`, writes a minimal offline-only `launch.env` (the online/netplay path -
       `Online.prepareLaunch`'s `BRAWL_ONLINE_CORE`/codes/NAND-swap - is NOT ported, this is solo play only for
       now), takes `LauncherViewController.current.view.window.windowScene` directly (the launcher's own scene,
       not a separate one) and calls `EmissaryBridge_Start` on it. `gameRunning()` now forwards to
       `EmissaryBridge_IsRunning()`so the page's existing poll-based `android:gameRunning` check (it does not
       listen for a push/close event - launcher/src/mobile/game.ts) sees the real state with no further wiring.
       `android:closeGame` is still a no-op: `EmissaryBridge` has no Stop call, so a session only ends from
       inside the game (menu -> quit) - same gap Android's back-button path would have.
     - **This is the point where "BUILD SUCCEEDED" (`572b19b`) turned out to have proven less than it looked
       like:** nothing called the bridge yet at that point, so the linker never needed to pull in any of
       `libEmissaryRecomp.a`'s actual symbols - the "biggest open risk" it resolved was real (archive-merge
       symbol clashes) but a different, smaller risk than "does the whole thing link and run." Once
       `launchNetplayDolphin` actually called in, three more link bugs surfaced, all now fixed:
       1. **Missing system frameworks/libs** - libtool's raw archive merge keeps every object file but drops the
          CMake-level `INTERFACE_LINK_LIBRARIES` that would normally carry SDL3's iOS framework list along
          automatically. Added as plain `sdk:` dependencies in `project.yml`: AVFoundation, CoreMedia,
          AudioToolbox, GameController, CoreBluetooth, CoreMotion, QuartzCore, CoreVideo, libz, libbz2, libiconv,
          libc++ (source of truth: `_deps/sdl-src/CMakeLists.txt`'s uikit block).
       2. **`___executable_start` and 9 other weak/intentionally-undefined symbols** - `PublicProducts.cmake`
          already has a `foreach(weak_symbol ...) target_link_options(... "LINKER:-U,_${weak_symbol}")` loop for
          exactly these (the linker-script symbol, the PGO runtime hook, EABI-translation stubs a vanilla build
          leaves out) - but it only runs on `WiiCompiled`'s own link step, which doesn't exist for a static
          library. Mirrored the same 10 `-Wl,-U,_<symbol>` flags into `BrawlOnlineLauncher`'s own `OTHER_LDFLAGS`
          in `project.yml`, since that's the link that matters now.
       3. **`ENABLE_DEBUG_DYLIB: NO`** - turned out not to be the actual fix for #2 (same errors persisted with it
          off), but left in anyway since a `.debug.dylib`-behind-a-stub build has no real reason to match the
          standalone `WiiCompiled.app`'s assumptions, and it's one less variable.
       Also folded in: the Documents-vs-Application-Support `ApplicationDataDirectory` fix (`366cd68`, written
       just before this - without it the build would have linked fine but found no disc/sd.raw at runtime).
     - **Result: BUILD SUCCEEDED for the real device, installed and launched via `devicectl` - launcher boots
       fine with the real engine linked AND called into.** What's NOT yet verified: actually tapping Play in the
       launcher's WKWebView UI to confirm a game boots to its title screen inside the app, rather than crashing
       or showing a black screen, the moment `EmissaryBridge_Start` really runs end-to-end. **That on-device Play
       tap is the single remaining step to call this full parity with Android** - everything else in this whole
       multi-session effort has led up to it.
     - **Blocked on test data, not code, as of 2026-12-11:** checked the iPad's actual Documents folder via
       `devicectl device copy from --domain-type appDataContainer ... --source /Documents` - only `User/` exists,
       no `game/` folder, meaning no Brawl disc has ever been imported on this device. `launchNetplayDolphin`
       throws `EINVAL`/prompts for a disc import before it ever reaches `EmissaryBridge_Start`, so there is no
       way to exercise the actual Play path without a legitimately-owned Brawl disc image to import through
       Settings > Game > Brawl Disc Image first - not something to fabricate or source myself. **Next session
       action, if the user has a disc image available: import it (either by hand on the iPad, or ask whether
       they want it imported via a file transfer), then tap Play and watch for a crash/black screen/title
       screen.** Absent that, there is genuinely nothing further to verify end-to-end from this side.
     - **`Online.prepareLaunch` ported, done 2026-12-11, commit `c98b471`:** `account()`/`signedIn()`/`enabled()`/
       `missing()`/`active()` (reads `user.json` the same way Android does: `uid`+`playKey` present = signed in -
       sign-in itself, the HTTP flow against brawlonline.net's accounts API, is NOT ported, a separate bigger
       piece, so this always reads "missing: a signed-in account" for now), `installCodes()`/`geckoConfigOf()`
       (Project+ codeset only - no mod support on iOS), `swapNand()` (NAND <-> NAND.offline, NetplaySave copied
       in fresh), `prepareUserFolder()`/`setGameConfig()`/`setTomlValue()` (Logger.ini, Dolphin.ini [Online],
       Config.toml widescreen/aspect_mode - byte-for-byte what Android writes). `launchNetplayDolphin` now calls
       `Online.prepareLaunch()` for its `launch.env` instead of a bare header comment. Build-verified; NOT yet
       exercised at runtime (blocked on both the missing disc image above, and sign-in, which is still unported -
       this is forward progress that will matter the moment both land, not independently testable yet).
     - **Correction, checked 2026-12-11: `Online.java`'s `signIn`/`signOut` are dead code on Android** - grepped
       every `.java` file under `wiicompiled/android/app/src/main/java/`: nothing calls them. Sign-in happens by
       a PC/desktop script (`tools/android/online.ps1`, per `Online.java`'s own class doc comment) pushing a
       correct `user.json` onto the device via adb - the Android *app* itself never shows a sign-in screen.
       Porting one to iOS would NOT be catching up to Android (there is no such screen to catch up to) - it would
       be a new feature beyond parity. The right iOS equivalent of adb-push is already in place: `GameActivity`'s
       `dataDir` is `Documents/`, already exposed over a cable via `UIFileSharingEnabled` - a `User/Online/
       user.json` file dropped there (by a future desktop tool, or by hand) is all `Online.account()` needs.
       **Do not spend a future tick building sign-in UI** unless the user explicitly asks for one specifically
       (that would be a product decision, not a parity gap).
     - **`android:playback` (replays/spectating) implemented, done 2026-12-11:** was a stale ENOSYS stub left
       over from before the engine was linked in ("isn't linked into this build... yet" - no longer true).
       Factored `launchNetplayDolphin`'s EmissaryBridge_Start sequence out into `LauncherGame.startEmissary
       (replayComm:)`, shared by both handlers; `android:playback` adds Android's own security check (the comm
       file must resolve under the app's own files directory, `LauncherPaths.filesDir()` here vs. Android's
       `getFilesDir()`) before calling it. `Online.prepareLaunch(replayComm:)` now adds
       `BRAWL_ONLINE_REPLAY_COMM` to `launch.env` when online and a non-empty comm path is given, matching
       `Online.java`'s own `playback` flag.
     - **Done, commit `8a8e0b1`, build + boot verified on-device.** Also scanned every remaining ENOSYS stub in
       `LauncherGame.swift`/`LauncherFiles.swift`/`ProjectPlusSetup.swift`: `removePPlusRelease`/
       `configureDolphin`/`openDolphinSettingsFolder`/`emissary_remove` are all genuinely permanent (Dolphin-only
       or "ships with the app, can't be removed") - not stale, nothing else to fix there. `showOpenDialog`'s
       ENOSYS for non-disc-image pickers is a real, separately-scoped gap (wants a file *path* the page can read,
       which a picked document is not) unrelated to the engine - not blocking parity on Play itself.
     - **`EmissaryBridge_Stop` added, done 2026-12-12, commit `23798e0`:** closed the `android:closeGame` gap
       flagged above. Pushes an `SDL_EVENT_QUIT` (SDL's event queue is documented thread-safe to push to from any
       thread) - the exact same event `aurora-main/lib/window.cpp`'s existing `SDL_EVENT_QUIT` case already turns
       into `AURORA_EXIT` when a standalone window's close button is clicked, so this reuses an already-proven
       shutdown path rather than inventing a second one. Cooperative, not a forced kill (unlike Android's literal
       `killProcess` on the separate `:game` process, which iOS has no equivalent of - there's only one process
       here). `android:closeGame` now calls it instead of being a silent no-op.
     - **Re-merging `libEmissaryRecomp.a` after an engine-source change (anything under
       `wiicompiled/runtime/src/ios/` or touching code the engine links): remember the exact order from
       `wiicompiled/ios/App/EmissaryBridge/README.md` - `cmake ON`, `ninja WiiCompiled`, `cmake OFF`, *then* grep
       `build.ninja` for the archive list, *then* `libtool -filelist`.** Got this backwards once more this
       session (grepped before switching back to OFF) and silently got a 1-entry archive list instead of 80 -
       there is no `WiiCompiled.app/WiiCompiled:` link rule in `build.ninja` while `WiiCompiled` is a static
       library (`MKW_IOS_EMBEDDED=ON`), only once switched back to a real executable target. No error, no
       warning that stands out - only `wc -l /tmp/archives.txt` catches it (expect 80, watch for 1).
     - **The one real remaining gap for full iOS/Android parity is still the on-device Play verification,
       blocked on the user having a Brawl disc image to import** (Settings > Game > Brawl Disc Image) - nothing
       to fabricate or source. Everything upstream of that (link, boot, `EmissaryBridge_Start`/`_Stop` calls,
       `prepareLaunch`'s online/offline/playback paths) is now real, wired, and build-verified. Remaining honest
       small polish if this comes back up without a disc: the `showOpenDialog` gap for non-disc-image file
       pickers (wants a readable path, which a picked document is not).
     - **Step 1 done and real-build-verified, commit `fa6d239`:** `Aurora_SetIOSHostWindowScene` in `window.cpp`,
       used by `create_window` via `SDL_PROP_WINDOW_CREATE_WINDOWSCENE_POINTER` when set (stays null/no-op today).
       Both this and `8e7ae31`'s `EmissaryBridge_Run` are now confirmed to actually compile, not just "should
       compile by inspection": hand-synced just these 2 edited files into the shared build copy
       (`build/macos/source/wiicompiled/...` - the "copy gotcha" copy every `build/<dir>/native` config reads from,
       see [[emissaryrecomp-ios-build-notes]]) and ran `ninja aurora-build/CMakeFiles/aurora_core.dir/lib/window.cpp.o`
       and `ninja CMakeFiles/mkw_runtime_common.dir/Unity/unity_runtime_6_cxx.cxx.o` (the Unity translation unit
       that happens to `#include` `main.cpp`) from `build/ios-device/native` - both compiled clean for the real
       arm64 iOS target. This was a hand-sync of just 2 files for a fast incremental sanity check, **not** a
       substitute for a real `tools/build.py` full resync+build before the next actual on-device test - do that
       resync first if picking this up again.
3. Lower priority, explicitly deferred above: touch controls, game-performance mode once Play works.

See [[emissaryrecomp-ios-build-notes]] for the iOS cross-compile/provisioning/device-testing mechanics, including
**the xcodegen gotcha** discovered this session (read it before the next build-from-scratch) and how to reach the
iPad over the network via `devicectl` without a cable.

## 2026-12-12: the on-device Play blocker from above is now resolved - two real bugs found and fixed, commits
## `23b2229` and `4725421`

The user provided their own legitimately-owned Brawl disc image and imported it, unblocking the "Play tap"
verification that was the single remaining parity gap noted above. That surfaced two real, previously-invisible
bugs, both now fixed and confirmed on the real iPad:

1. **Disc import OOM-killed the app (`23b2229`):** `WiiDisc.swift`'s cluster-decrypt loop (~266k iterations) and
   per-file extract loop (thousands of files) never wrapped their bridged `Data`/`NSData` work in
   `autoreleasepool {}`, so the whole ~8 GiB import accumulated unfreed memory past iOS's per-process limit -
   Jetsam-killed mid-"Verifying" with no crash log (only a `JetsamEvent-*.ips`, found via
   `devicectl ... --domain-type systemCrashLogs`). Fixed by wrapping both hot loops in `autoreleasepool {}`.
2. **Every Play/Launch button instantly quit the app, no crash log at all (`4725421`):** `EmissaryBridge_Run`
   deliberately skips SDL3's usual `main()->UIApplicationMain->SDL_main` chain (the launcher already owns
   `UIApplicationMain`), but never called `SDL_SetMainReady()` - required whenever that chain is bypassed. Without
   it, `SDL_Init` (inside `aurora_initialize`) failed immediately with "did you include SDL_main.h in the file
   containing your main() function?", a clean exit with zero crash/Jetsam signal - only visible in the engine's own
   `console.log` under `Library/Application Support/WiiCompiled/Logs/brawl_<ts>_pid<pid>/` on this device (**not**
   `Documents/Logs` as an earlier fix assumed - this discrepancy is still unreconciled, just not blocking). Fixed
   with `SDL_SetMainReady()` + `#define SDL_MAIN_HANDLED` + `#include <SDL3/SDL_main.h>` right before
   `EmissaryBridge_Run`.

**Verified end-to-end via a new autonomous XCUITest harness** (`UITests/LauncherTapUITests.swift`, see
[[emissaryrecomp-ios-build-notes]] for the mechanics) - no human tapping needed: tapping "Launch Project+" now
reaches the in-game "Choose a connect code" dialog instead of killing the process, confirming the engine actually
starts. Hit a real stale-install trap finding this (see build notes) - the first XCUITest attempt still reproduced
the old crash because the device had an old build installed; an explicit `devicectl device install app` reinstall
of the just-verified binary fixed that, and resolved the question for good.

**New, separate, smaller issue surfaced immediately after** (not yet investigated): tapping "Confirm code" in that
dialog produces a toast reading roughly "Could not reach the ... (timed out)." with a "RETRY" option - a
connectivity/matchmaking-backend issue, unrelated to the crash bugs above (those are both genuinely fixed). Next
session: investigate what "Confirm code" is actually trying to reach (likely a connect/matchmaking endpoint) and
whether it's a real backend-reachability problem, a missing bridge/online wiring gap on iOS specifically, or
something environmental (the iPad's own network). This is now the actual remaining step toward a fully playable
match, not the engine-launch crash which is done.

## 2026-12-12 (later the same day): both of the above turned out to be red herrings - the real crash cause was
## different, and "Confirm code" isn't a bug at all. Commit `462f9c1`

**The "stale install" fix above was incomplete.** The exact same SDL crash kept recurring on later taps, surviving
an explicit `devicectl device install app` reinstall, a full DerivedData wipe + from-scratch clean rebuild, and a
`grep -a`/`nm`-verified binary proven (right before installing it) to both lack the crash's error string and
contain `SDL_SetMainReady`. The real cause: `project.yml`'s `CURRENT_PROJECT_VERSION` was hardcoded to `'1'` across
every one of these rebuilds - some install path `xcodebuild test` uses internally evidently keys off the bundle
version, not binary content, to decide whether to actually replace what's on the device, so it kept silently
redeploying old bytes under a technically-fresh build. **Fix: bumped `CURRENT_PROJECT_VERSION` to `'2'`** - this is
the fix that actually stuck; every tap since has been crash-free. See [[emissaryrecomp-ios-build-notes]] for the
full blow-by-blow (useful precedent: "a clean rebuild that strings/nm prove is correct, still regressing" -> suspect
this before anything else).

**"Confirm code"'s timeout toast is not a bug to fix here - it's brawlonline.net's own backend correctly rejecting
a request, surfaced by test automation that kept reusing the same code.** The connect-code field auto-fills from
the display name ("KITT", from account "kittenbrix") on every fresh attempt; `POST /v1/me/netplay` for an
already-taken code answers `409` (confirmed in ~4s via a pulled debug log, not a timeout) - the account can only
hold one connect code, and "KITT" was already claimed by an earlier attempt. The toast text is generic (any
non-2xx/network failure says "could not reach...(reason)"), which is why it reads like a connectivity problem when
it's actually a normal validation conflict. The iOS HTTP bridge itself (`LauncherHttp.swift`) is confirmed working
correctly for both GETs and this exact POST shape - temporary request-tracing diagnostics added to verify this were
removed again once confirmed (never committed in the first place). Separately, the backend/endpoint did once show a
genuine 15s client-side timeout on a retry with no response at all logged - worth knowing this specific endpoint can
be slow/flaky sometimes, but that's `brawlonline.net`'s backend, not this codebase, and not something to "fix" here.

**Current state: the full launcher flow up through "Play unranked"/"Play ranked" is reachable and crash-free** -
Play screen loads, shows real account/match-history/leaderboard data, "Launch Project+" boots the engine without
crashing, and the connect-code dialog (when the account doesn't already have a code) is a normal, working web
dialog. Tapped "Play unranked" directly (2026-12-12): no crash, no new engine process spun up (expected -
`EmissaryBridge_Start` only fires from the actual in-game launch path, not from queuing), UI showed "0 in queue"
both before and after with no visible state change in a single screenshot+tree capture.

**Hit the real ceiling of single-device testing here.** Real matchmaking (`Play unranked`/`ranked`/`2v2`) needs
another actual player queued at the same time to produce any observable state change or to ever reach a real match
- there is no way to verify "does queuing/matchmaking/joining actually work end-to-end" from one iPad alone, the
same way the connect-code and engine-boot bugs could be found and fixed. This is not a gap in the port; it is an
inherent limit of solo on-device testing. If the user can get a second account/device (even the existing Android
app on another phone) queued at the same time, that would be the way past this ceiling - otherwise this is about as
far as autonomous single-device verification can responsibly go without more signal to chase.

**Overall parity assessment as of 2026-12-12:** every Android app-shell feature has a first-pass Swift port
(GameCards, disc import, Project+ download, Online/connect-code, playback/replay launch, close-game), the engine is
linked into the launcher's own process and both starts (`EmissaryBridge_Start`) and stops
(`EmissaryBridge_Stop`/`SDL_EVENT_QUIT`) cleanly, and the full pre-match UI flow (sign-in via `user.json`, Play
screen, public rooms list, rulesets/leaderboard/match-history/replays/spectate tabs, connect-code setup, Launch
Project+) is confirmed reachable and crash-free via autonomous XCUITest taps. `docs/ios.md`'s own checklist (all
boxes still literally unchecked `[ ]`) is a stale planning doc from before most of this work started, not an
accurate tracker - don't take its unchecked state at face value; trust this memory file's commit-by-commit history
instead. The explicitly-deferred items (`TouchControls`/MFi gamepad input, `GamePerformance` low-latency mode,
`AppUpdate`'s own-update-check for sideloaded installs, CI `.github/workflows/ios.yml`) remain genuinely not done
and are reasonable next targets *if* the user wants to keep pushing scope - none of them block "does the game play."
The one true remaining unknown is live multiplayer gameplay itself once matched, which needs a second player to ever
exercise.

**"Match history" tab tap-tested (2026-12-12): works cleanly** - real per-match rows (mode, date/time, score,
opponent name+tag, rank-delta), search-players box, All/Ranked/Unranked/Rooms filter tabs, no crash. One more
confirmed-working screen beyond the Play flow itself.

**"Leaderboard" tab tap-tested (2026-12-12): also works cleanly** - real ranked-player rows (rank, country flag,
tag, main character, rating, rank delta), own position highlighted and scrolled into view, All/Friends filter,
search box, no crash. Single-device tap sweep now covers: Play, connect-code dialog, Launch Project+ (engine boot),
Match history, Leaderboard - every one renders real data with zero crashes. Untapped but visible in screenshots:
Rulesets, Replays, Spectate, Games, the Settings gear icon (top-left, icon-only - would need its accessibility
label identified via testDumpTree first since it has no visible text).

**A second Apple device exists:** `xcrun devicectl list devices` lists "Lucas's iPhone" (iPhone 14 Pro Max,
EC5B6F54-155B-5D3B-A941-0755ABBFEA2D) alongside the iPad, currently `unavailable`. If it ever comes online, it is
the way past the matchmaking/live-multiplayer testing ceiling (install the launcher on it too, queue both devices
at once) - worth a periodic `devicectl list devices` check, but not worth pestering the user about repeatedly.

## 2026-12-12 (later): touch controls ported (commit `fec3665`) - build/link/boot-verified, but blocked on a
## separate, more severe regression discovered along the way: Play currently cannot complete engine boot at all

**`TouchControls.java` (the on-screen GameCube controller, explicitly deferred above) now has a first Swift
port.** Engine side: `TouchPad::SetEnabled`/`SetPad` factored out of the JNI-only handlers in
`runtime/src/hle/input/touch_pad.cpp` so Android's JNI and new `EmissaryBridge_SetTouchEnabled`/`_SetTouchPad`/
`_TouchSelected` exports (`EmissaryBridge.h`/`.cpp`) share one implementation. iOS side: `TouchControls.swift`, a
floating `UIWindow` above the engine's own SDL-created window in the same `UIWindowScene`, using
`point(inside:)`/`hitTest` returning `nil` outside every control's bounds so an untouched tap falls through to the
game below with no manual touch-forwarding needed (Android's `SDLActivity.onNativeTouch` plumbing has no iOS
counterpart by design, not an oversight). Portrait mode mirrors Android's button geometry only - it does not also
shrink the engine's own render surface to the top third the way Android's `GameActivity` does; revisit only if
portrait iPhone play becomes a real target. See [[emissaryrecomp-ios-build-notes]] for the two real bugs found
bringing this up on-device (a main-thread UIKit violation, and the dual-`EmissaryBridge.h`-copy gotcha) and for the
stale-install note (`CURRENT_PROJECT_VERSION` bumped `2` -> `3`).

**Not yet done, and currently can't be done on this device: interactive/visual confirmation that the overlay
actually fires correctly during a live match.** GameCube face buttons/stick aren't labeled accessibility elements,
so the existing label-based XCUITest harness (`LauncherTapUITests.swift`) can't drive them the way it drives
"Launch Project+"/"Confirm code"/etc. - would need either raw-coordinate `XCUICoordinate` taps (computable from
`TouchControlsView.layoutLandscape`'s own formula, since the geometry is known exactly) against a real loaded match,
or a human playing a round and confirming by eye. Blocked for now regardless, by the next finding:

**MUCH MORE IMPORTANT, found while bringing up touch controls: "Launch Project+" currently cannot complete engine
boot on this iPad at all, independent of touch controls** - a severe regression from the fully-working state
documented just above. Confirmed via the engine's own per-run logs (`Library/Application Support/WiiCompiled/Logs/
brawl_<ts>_pid<pid>/console.log`, **not** the system crash reporter, which never sees this - see build notes):
`aurora::window` fails `SDL_Init`'s video subsystem ("SDL not built with video support" or "Application didn't
initialize properly, did you include SDL_main.h...") then `[runtime] FATAL abort signal 6`, killing the process.

**CORRECTION (this entry originally misread the timeline as "yesterday 4:19 PM -> today 10:45 AM" and blamed
commit `3e5d64c` - that was wrong, from misreading the WiiCompiled log directory names' Unix timestamps against
wall-clock time. Cross-checking against real git commit timestamps fixed this.** All of today's (2026-12-12) early
failures (e.g. the 10:45 AM-ish one) are fully explained by two bugs that were *already known and already fixed
later the same day*: the missing `SDL_SetMainReady()` (commit `4725421`, fixed 13:28) and the `CURRENT_PROJECT_VERSION`
stale-install bug (commit `462f9c1`, fixed 14:13) - neither is evidence of a separate lingering issue.

**The real open question was: does the engine still boot cleanly strictly after both of those fixes (post-14:13)?**
A log at 13:56 (pre-14:13, so expected to still fail) didn't settle it, and no log exists between 14:13 and when
touch-controls testing began (~15:56) - a 2-hour gap with no recorded session. The timing suspect by elimination was
merge `a48ce35` ("Merge upstream master (0.2.45, Android controller fixes, engine bugfixes) into ios", today 13:45 -
landing between the two fixes), touching `frame_interpolation.cpp`, `runtime/CMakeLists.txt`,
`brawl_online_core_side.cpp`, `g3d_native.h/.cpp`, `gx_lighting.cpp`, `os_time.cpp` (checked in detail - an unrelated
guest-code timing patch for `OSGetTime`, not the cause), and a new `host_fma.cpp`.

**Resolved via an actual bisect test, 2026-12-12 ~17:50-17:56: `a48ce35` is CLEARED.** Built the engine from commit
`4725421` (the commit immediately before `a48ce35`) in an isolated git worktree, merged it into a standalone
`libEmissaryRecomp.a`, and ran it against today's launcher (with `TouchControls.swift` and its two call sites
temporarily set aside, since that older engine predates the touch-controls bridge exports - restored immediately
after). **Result: the SAME failure** - `[aurora::window] Error initializing SDL: SDL not built with video support`
-> `FATAL abort signal 6` - occurred even in this pre-`a48ce35` engine. This conclusively rules out `a48ce35` (and
by extension `3e5d64c`, and touch controls) as the cause.

**Likely real root cause found, 2026-12-12 ~18:40: not a regression in any commit at all - a pre-existing
architectural bug in how the engine is started, present since the embedded design was first built (`59b7dcf`/
`572b19b`, 2026-12-11 ~9 PM).** Checked every embedded-engine WiiCompiled log session pulled from the device today
(spanning 12:14 PM through 5:55 PM, across many different commits including both sides of the bisect) - **all of
them** show the identical `SDL not built with video support` failure, with no exceptions found. That error string
comes from `_deps/sdl-src/src/SDL.c` (~line 395-418): right before calling `SDL_VideoInit`, SDL records
`SDL_VideoThreadID = SDL_GetCurrentThreadID()` and, on Apple platforms, asserts
`SDL_assert(SDL_VideoThreadID == SDL_MainThreadID)` - **SDL requires video (and so Metal/UIKit window/surface
creation) to be initialized on the app's main thread.** `wiicompiled/runtime/src/ios/EmissaryBridge.cpp`'s
`EmissaryBridge_Start` runs the entire engine - `EmissaryBridge_Run` -> `RuntimeMain` -> `aurora_initialize` ->
`SDL_Init(SDL_INIT_VIDEO)` - inside `std::thread([...]{ ... }).detach()`, i.e. **never on the main thread.** This is
a real, direct violation of SDL's own documented/asserted Apple-platform requirement, and a plausible complete
explanation for why bisecting by commit found zero code-level difference: this was never about *which* engine
commit is linked in, it's about *which thread* runs it, and that thread choice hasn't changed across any of the
commits tested. (The earlier "boots the engine without crashing"/"reaches connect-code dialog" success reports
from 2026-12-12 earlier that day may not actually be in conflict with this - the connect-code dialog is rendered by
the launcher's own WKWebView, not the engine, so reaching it does not by itself prove the engine's SDL video init
ever succeeded; this should be re-checked against that session's own WiiCompiled console.log, not just UI state,
next time this is picked up.)

**IMPORTANT, 2026-12-12 ~19:24: a diagnostic `devicectl device uninstall app` done to rule out stale-install caching
wiped the app's Brawl disc image import and sign-in data from the iPad.** Confirmed via `devicectl device info
files ... --subdirectory /Documents`: `Documents/game/` (the imported disc) and `Documents/User/Online/user.json`
(sign-in) are both gone - only `User/Config/Dolphin.ini`, `User/Online/` (empty), `User/Replays/` (empty) remain.
This makes "Launch Project+" itself unreachable now (`LauncherTapUITests` failed with "No element labeled 'Launch
Project+' appeared within 20s" - the UI shows a different, earlier screen without a disc imported). **This needs the
user to re-import their disc image (Settings > Game > Brawl Disc Image) before any further on-device engine-boot
testing can happen at all** - not something to fabricate or recover automatically. Flagged to the user directly
when found. Lesson for next time: `devicectl device uninstall app` is a real, hard-to-reverse data-destroying action
on this device (wipes the full container, not just re-triggering a fresh install) - don't reach for it as a
stale-install workaround again; a `CURRENT_PROJECT_VERSION` bump alone (already the established, non-destructive fix
for this exact caching bug, done here too - bumped `3` -> `4` in this same diagnostic, kept) should be tried and
confirmed insufficient first, before ever reaching for a full uninstall.

**Not yet fixed, not yet re-verified on-device - this is the concrete next step:** the real fix is almost certainly
to stop running `EmissaryBridge_Run`/`SDL_Init` on a detached `std::thread` and instead ensure video/engine init
happens on the main thread - e.g. have `EmissaryBridge_Start` dispatch its *initialization* (not necessarily the
whole blocking run loop) onto the main thread/queue, or restructure around a main-thread-owned `CADisplayLink`-style
tick the way the original design notes above (`EmissaryBridge_CreateViewController`/`_Resume`/`_Pause`/`_Stop`)
already anticipated before the simpler blocking-thread version was built instead. This has NOT been attempted or
tested yet - it is a real code change to `EmissaryBridge.cpp`/`.h` and possibly `main.cpp`'s `RuntimeMain` call
shape, worth planning carefully (the engine's main loop still needs to block *somewhere* without blocking the
launcher's UI - the earlier `GameViewController`/`CADisplayLink` sketch from before `EmissaryBridge_Start` was
simplified down to a detached thread is the right starting reference). Once attempted, re-verify via the same
console.log check used throughout this investigation (`Library/Application Support/WiiCompiled/Logs/.../console.log`,
looking for `Display mode: borderless fullscreen` with no `SDL not built with video support` line) before trusting
any UI-level "it didn't crash" signal again. This remains the single most important open item - it blocks all
live-gameplay verification on iOS.

## 2026-12-12 (later still): the wiped Brawl disc image was re-imported - data loss from the uninstall above is
## fully recovered. Next: actually fix the main-thread SDL bug above.

Re-imported the user's "Super Smash Bros. Brawl (USA) (Rev 2).iso" purely via XCUITest automation (no human
tapping), per the user's instruction to use the in-app picker and navigate to (iCloud) Downloads. Confirmed
success two ways: the Settings UI's own "Valid" status, and directly via `devicectl device info files
--subdirectory "/Documents/game"` showing a fully-populated extracted disc tree (`sys/main.dol`, `sys/boot.bin`,
`ticket.bin`, etc.). See [[emissaryrecomp-ios-build-notes]] for the full picker-automation mechanics (accessibility
tree structure of `UIDocumentPickerViewController`, the `File View` vs `Browse View` collection-view gotcha, and
the "poll for completion instead of a fixed sleep" fix for XCTest tearing down the app mid-import). Sign-in data
(`Documents/User/Online/user.json`) is still gone and was not part of this recovery - per the existing note above
("`Online.java`'s `signIn`/`signOut` are dead code on Android"), this isn't needed for solo Play testing and
restoring it would need the user's own PC-side tool or a hand-placed file; not pursuing it unless asked.

**Next concrete action, now that the disc is back: implement the main-thread SDL-init fix described directly
above** (`EmissaryBridge_Run`/`SDL_Init` currently runs on a detached `std::thread`, violating SDL's own asserted
Apple-platform main-thread requirement for video init - this is the blocker for ALL engine-boot testing, touch
controls included). Not yet attempted this session.

## 2026-12-12 (still later): MAJOR MILESTONE - the real cause of the SDL engine-boot crash was never the engine's
## own code at all. Fixed; engine now boots past Metal init and loads the game disc for the first time on iOS.

**The main-thread theory above was a reasonable, well-evidenced hypothesis, but it was wrong about the root cause
(though not wrong about main-thread requirements in general - see the new, separate bug below).** Added the planned
`dispatch_sync_f(dispatch_get_main_queue(), ...)` wrapper around `aurora_initialize` in `main.cpp` and rebuilt/
retested - the identical crash still reproduced, byte-for-byte, with no deadlock (confirming the dispatch genuinely
ran on the main thread, cleanly, and still failed). This ruled out thread-affinity as the cause and triggered a much
deeper investigation (object-file/`nm`/`dyld_info` level) that found the real answer: **a completely separate
dylib, `wiicompiled/ios/App/DolphinBridge/libdolphinbridge.dylib` (Dolphin's own config-system bridge, unrelated to
the engine), was accidentally exporting ~3000 of Dolphin's own internal symbols - including its own,
video-disabled `SDL_InitSubSystem`/`SDL_SetError`/`SDL_GetError`/`SDL_Init` (Dolphin vendors its own SDL2 for
controller input only) - and `ld64` was silently preferring those over the engine's own, separately-built SDL3 for
every SDL call, system-wide, the whole time.** This explains why the engine's own SDL3 build, rebuilt and verified
clean dozens of times across this whole investigation (stale-install bumps, from-scratch SDL3 rebuilds, binary
string searches), was never actually the problem - it was never running. Full forensic detail, the fix
(`dolphinbridge.exp` linker export-list restricting the dylib to its real 16-function API), and the downstream
`CoreHaptics.framework` link fix it required are in [[emissaryrecomp-ios-build-notes]] - read that entry in full
before touching this area again, since the "how it was found" section documents several non-obvious verification
techniques (checking the right CPU slice's export table, `nm -u` vs `-T`, raw byte search vs `strings`) worth
reusing for any future "a build I've verified clean still fails identically" situation, on this project or others.

**Confirmed fixed on-device, `CURRENT_PROJECT_VERSION` 8, commit `2686870` (emissaryrecomp) + the dolphinbridge fix
in the sibling `brawlonline.net` checkout (commit `7ef28b6a3`, "Restrict dolphinbridge's exports to its real
DolphinBridge_* C API"):** engine log now shows `Graphics device: Apple A17 Pro GPU on metal`, successful
swapchain/framebuffer setup (`Render target 1804x1488 for a 2266x1488 surface`, `Using framebuffer size 1804x1488
scale 2`), and loads the actual game disc (RSBE01 = Super Smash Bros. Brawl USA) - **the first time the embedded
engine has gotten past SDL/graphics init on iOS, let alone loaded a disc.** The `dispatch_sync_f` main-thread wrap
around `aurora_initialize` was kept (architecturally correct per SDL's own documented requirement, harmless, and
relevant to the next bug below) even though it wasn't the fix for this specific crash.

**New blocker, found immediately after (same test run): a second, genuine main-thread-UIKit violation, this time in
`aurora::window::set_display_mode`, not `aurora_initialize`.** Crash signature: `settings_overlay::
InitializeRuntimeSettings` -> `aurora::window::set_display_mode` -> `SDL_SetWindowFullscreenMode` ->
`SDL_UpdateFullscreenMode` -> `UIKit_SetWindowFullscreen`/`UIKit_UpdateWindowBorder`, logged as "Main Thread Checker:
UI API called on a background thread: -[UIWindow screen]" followed by "[Assert] Modifying properties of a view's
layer off the main thread is not allowed" (on `SDL_uikitmetalview`), ending in "[runtime] Unhandled non-std C++
exception." `set_display_mode` is called from `settings_overlay::InitializeRuntimeSettings`, itself called from
`RuntimeMain` - still on `EmissaryBridge_Start`'s detached background thread, same as `aurora_initialize` was before
being wrapped. **This is the actual next step: find every other UIKit-touching aurora/SDL call reachable from
`RuntimeMain`'s startup path (not just `aurora_initialize`) and either wrap each one the same way, or - likely
better long-term - wrap the whole startup sequence up through initial window/display-mode setup in one
`dispatch_sync_f` block, then let the steady-state frame loop continue on the background thread as it does now**
(per SDL's own window.cpp comment: video *creation*/mode-setting needs the main thread; the render loop itself does
not). Not yet attempted. This is now the single most important open item blocking all live-gameplay verification on
iOS - closer than ever (engine boots, loads the disc) but still one more main-thread-discipline bug away from a
playable frame.

## 2026-12-12 (continued, late): the set_display_mode fix landed, then THREE more real bugs found and fixed in
## rapid succession - furthest this port has ever gotten, now blocked only on transferring the user's disc image

**`set_display_mode` main-thread fix, commit `ee972a4`:** wrapped the whole function body in `wiicompiled/
aurora-main/lib/window.cpp` in a `dispatch_sync_f` hop to the main queue, guarded by `pthread_main_np()` (the
standalone, non-embedded build already runs this on the real main thread, so dispatching unconditionally would
deadlock - same pattern as the earlier `aurora_initialize` wrap). Confirmed on-device: that crash is gone.

**Next crash, found immediately after: the translated-function registry was essentially empty on iOS - 317
entries where ~120,362 were expected.** The engine crashed with "No translated function registered at address
0x8000403c" (`kDefaultEntryAddress` in `system_bridge.h` - this is RSBE01's real DOL entry point `__start`, not a
crt0/_init artifact despite the numeric overlap with the `_init` section's loaded range). Root cause, confirmed via
a temporary diagnostic log in `abi_bridge.cpp`'s `Finalize()` printing `Registry().size()`: **ld64 was silently
dropping ~107 of the recompiler's generated `registration_NN_*.cpp` shard object files from `BrawlOnlineLauncher`'s
final link.** Each shard's only effect is an unreferenced global C++ constructor calling
`TranslatedFunctionRegistry::Register()` for every function in it; with nothing else in the object file ever
referenced, ld64 treats `libEmissaryRecomp.a` as an ordinary static archive and prunes those members before they
ever run - classic Apple-linker behavior (object files from a static library link only if some symbol from them is
needed elsewhere). The function *was* correctly compiled, registered, and present in the archive the whole time
(confirmed via the generated JSON, `nm` on the archive) - this was purely a final-link pruning issue, invisible at
every earlier verification step. **Fix: `-Wl,-force_load,$(SRCROOT)/EmissaryBridge/libEmissaryRecomp.a`** added to
`BrawlOnlineLauncher`'s `OTHER_LDFLAGS` in `project.yml` - forces every object file in that one archive to link
unconditionally. Confirmed on-device: 120,680 functions registered, crash at the entry point gone. Committed
together with the next fix as `961d1d1`.

**Immediately next crash: `Runtime error: Missing bundled Wii DSP coefficient ROM (dsp_coef.bin)`.** The engine's
AX/DSP audio HLE (`ax_mix.cpp`'s `FindDspCoefficientRom`) looks for `dsp_coef.bin` next to the running executable -
true for the standalone `WiiCompiled.app` (CMake copies it there via `PublicProducts.cmake`) but never arranged for
this embedded build. **Fix:** added it as a plain Xcode resource in `project.yml` (`path: ../../runtime/assets/dsp/
dsp_coef.bin`, `buildPhase: resources`) - iOS app bundles are flat (no `Contents/Resources` split like macOS), so a
plain file resource lands in the same directory as the executable, same as the standalone build. Confirmed landed
correctly via `find` on the built `.app` before even testing on-device. Committed as `961d1d1` alongside the
`-force_load` fix.

**Next crash: `Unable to initialize managed NAND`.** Same missing-bundled-resource pattern again: `nand_path.h`'s
`BootstrapPayloadPath()` looks for a `wii_bootstrap/shared2/wc24/...` folder next to the executable, to seed a
fresh managed NAND's WC24 files on first run - CMake copies `runtime/assets/wii` there as `wii_bootstrap` for the
standalone build, never arranged here. **First attempted fix (did NOT work, worth remembering): a plain `sources`
folder entry with XcodeGen's `name:` field**, trying to rename the bundled folder from `wii` to `wii_bootstrap`
without duplicating the asset tree on disk - confirmed empirically via `find` on the built `.app` that `name:` only
changes the Xcode-navigator display label, not the actual bundle copy destination (the folder still landed named
`wii`). **Real fix: a `postCompileScripts` build-phase script** (`cp -R "${SRCROOT}/../../runtime/assets/wii"
"${CODESIGNING_FOLDER_PATH}/wii_bootstrap"`) that copies-and-renames directly - confirmed via `find` that
`wii_bootstrap/shared2/wc24/misc.bin` etc. land correctly before testing on-device. Confirmed on-device: NAND
initializes ("using managed NAND root"), crash gone. Committed as `7dc02c4`.

**Current/furthest-ever state, same test run that confirmed the NAND fix:** the engine now runs the game's real
guest PowerPC OS-init code end to end - exception/interrupt init, EXI/SI init (stubbed), `OSGetConsoleType`,
`IPCCltInit`, `__OSInitSTM_HLE`, boots into the Wii kernel ("Revolution OS", firmware `53.22.31`, memory arena
report, `RVL_SDK - OS`/`RVL_SDK - SC`/`RVL_SDK - NWC24` release-build banners) - by far the deepest real guest-code
execution this port has ever reached. The NAND SYSCONF open failure logged right after (`NANDOpen: FAILED to open
'/shared2/sys/SYSCONF'`) is expected/non-fatal (nothing seeds that file yet, just a trace log) - the actual next (and
likely last remaining) blocker is:

**`[dvd] ERROR: No DVD root is configured`** - NOT a code bug. The static recompiler only translates guest *code*;
the actual game assets (textures, models, stages, audio - everything on the disc beyond code) must come from the
player's own legally-owned disc dump, same as Dolphin. The user already has one on their Mac, confirmed to be the
exact right revision and already used for this same engine's macOS testing: `/Users/brix/Desktop/Super Smash Bros.
Brawl (USA) (Rev 2).iso` (8,511,160,320 bytes, RSBE01 rev 2 - `build/macos/native/UserData/Config.toml` already has
`dvd_root` pointing straight at this exact file for macOS builds). **In progress as of this writing:** transferring
this disc image onto the iPad via `devicectl device copy to` (an 8.5 GB transfer, run as a long background task) and
setting the on-device `Config.toml`'s `[paths]` `dvd_root` to the on-device destination path, then relaunching via
`devicectl device process launch` (NOT `xcodebuild test`, which appears to always trigger a fresh install/new
sandboxed container - reinstalling after the transfer would strand the just-copied 8.5 GB file in an orphaned old
container). If this works, the engine should load real disc data and may reach an actual title screen, menus, or
gameplay for the first time ever on iOS - the biggest possible milestone of this entire porting effort. **Check the
very next session/log entry (or [[emissaryrecomp-ios-build-notes]]) for the outcome** before assuming this is still
open - it may already be resolved by the time this is read.

## 2026-12-12 (very late): RESOLVED - THE DVD-ROOT BLOCKER IS FIXED. The engine now reads the real disc, renders
## real frames, and plays real audio on iOS for the first time ever. No code was wrong; the device config needed a
## relative path. This is the single biggest milestone of the whole porting effort to date.

**What actually happened, in order:** the 8.5 GB disc transfer via `devicectl device copy to` (described above)
landed fine (confirmed 7.93 GB on-device, matching the source exactly) and the `dvd_root` Config.toml edit was
pushed - but a plain `devicectl device process launch` (chosen specifically to avoid `xcodebuild test`'s assumed
reinstall) turned out not to re-trigger the engine at all: it just reopens the launcher's existing WKWebView UI
at whatever screen it was last on. The engine only ever starts via the real "Launch Project+" tap chain
(`settings_overlay`/`EmissaryBridge_Start`), which this device has no way to drive except through
`LauncherTapUITests.swift`'s XCUITest harness. So the UI tap chain had to run anyway.

**New, important build/test-mechanics finding: `xcodebuild test` creates a brand-new Data-container UUID
*on every single invocation*, confirmed three times in a row with zero app changes between them** (UUIDs
`1955BAE6-...` -> `5C40A964-...` -> `D1CEBC0B-...` -> `EEFD1060-...`, one new UUID per `xcodebuild test` run).
Despite the UUID changing, **every file already in the container (Config.toml, dvd.iso, the seeded NAND tree)
carries over byte-for-byte into the "new" container** - this looks like an in-place container-rename, not a true
wipe-and-recreate; only the UUID label is different, not the bytes. This matters because a `dvd_root` value
written as an *absolute* path (e.g. `/private/var/.../Containers/Data/Application/<UUID>/Library/Application
Support/WiiCompiled/dvd.iso`) goes stale on the very next test run even though the referenced file is still
sitting right there under the new UUID - this cost 2 wasted retries before the real pattern was recognized (each
retry's log showed `[dvd] ERROR: Configured DVD root is not an extracted DATA directory: <stale path>` even
though `dvd.iso` was confirmed present in the container via `devicectl device info files` moments before).

**The actual fix: use a *relative* `dvd_root` value, not an absolute one.** `RuntimeConfigFile::ResolvedDvdRoot()`
(`wiicompiled/runtime/include/runtime_config.h`, backed by `ResolveRelativeTo`) already resolves a relative
configured path against the Config.toml file's own directory - this mechanism already existed, unused by every
previous attempt. Since `dvd.iso` lives right next to `Config.toml` (`Library/Application Support/WiiCompiled/`),
setting `[paths] dvd_root = "dvd.iso"` (just the filename, no path at all) makes the setting immune to future
container-UUID churn entirely. Pushed via `devicectl device copy to`, then re-ran the UI tap chain.

**Result, confirmed via the engine's own console.log (`brawl_1797146923_pid3887`, 57 KB - 3-7x every previous
crash log's size, itself a strong signal before even reading it):**
- `[dvd] disc image: iso RSBE01 revision 2, 5319 files` / `disc index: 5314 disc file(s)` / `published 5525 FST
  entries` - **the real Brawl disc is now read and indexed correctly.**
- Real game asset files loading by name: `sound/smashbros_sound.brsar`, `system/common2_en.pac` through
  `common5_en.pac`, `menu/strap/StrapEn.pac` - actual shipped Brawl data, not stubs.
- NAND cache writes happening (`/tmp/<hash>` files via `NANDOpen`/`NANDWrite`/`NANDClose`) - normal runtime
  behavior, not an error.
- **Real frame presentation**: repeated `[aurora] Presentation hitch: ... ms (late at dequeue ..., acquire ...,
  encode ..., submit ..., schedule wait ..., present ...)` lines and `[vi] slow frame ... ms` timing lines - the
  GX thread is drawing and presenting actual frames to the Metal swapchain, continuously, for the whole run.
- **Real audio processing**: `[audio] axfx AXFXReverbHiExpCallback: calls=5000 native=4999 ...` and
  `AXFXDelayCallback` lines - the AX/DSP audio mix is running continuously (thousands of calls), not stubbed.
- **No crash of any kind**: no `crash_*.txt` artifact written for this session (every previous blocked attempt
  left one, named for its specific fatal category) and no `mem1.bin` memory dump either.
- **The XCUITest itself passed** (`result: "Passed"`, `testTap()`, duration 2m 4s) - the full
  `["SKIP SETUP", "Launch Project+", "PLAY OFFLINE"]` tap chain completed and the engine kept running
  continuously for the entire 2-minute test window with no sign of stopping on its own.

**This means the iOS port now does everything the Android port does for solo play**: boots the launcher shell,
links and starts the embedded engine, reads the user's real disc, renders real frames via Metal, plays real audio
- the full pipeline this whole multi-session effort has been building toward. The only remaining known gaps are
the ones already flagged as explicitly deferred/out-of-scope above (`TouchControls` interactive verification,
`GamePerformance` low-latency mode, live-multiplayer-with-a-second-device, `AppUpdate`'s sideload update-check) -
none of which block solo gameplay itself.

**Forward-looking note for when the real disc-import feature (`DiscImport.swift`/`WiiDisc.swift`,
`Settings > Game > Brawl Disc Image`) is next touched: check what it writes into `dvd_root`.** A quick grep this
session found **no Swift file currently writes `dvd_root` at all** - the production on-device import flow doesn't
exist yet (this session's fix only touched Config.toml by hand, for testing). On Android, `GameActivity.java`
writes an *absolute* path (`gameDir(context).getAbsolutePath()`) - safe there because Android's app-internal
storage path is stable across the app's life, unlike iOS's per-install container UUID. **When iOS's own
disc-import flow is eventually built, write a relative path (just the filename, resolved by the already-existing
`ResolveRelativeTo` mechanism) instead of an absolute one, exactly mirroring this session's fix** - otherwise a
real user could hit the identical staleness bug after any iOS app update that gets a fresh container UUID
(unconfirmed whether a normal App Store/TestFlight update rotates the container the way `xcodebuild test` does,
but there is no reason to risk it when a relative path is just as correct and strictly safer).

No source code changed for this fix (the on-device Config.toml edit is a per-device runtime setting, not a
tracked file) - nothing to commit for the dvd_root/container-UUID finding itself. See
[[emissaryrecomp-ios-build-notes]] for the `xcodebuild test`-reinstalls-every-time and `devicectl device process
launch`-doesn't-retrigger-the-engine findings, both worth remembering for all future on-device test cycles on
this project.

## 2026-12-13: docs/ios.md brought up to date (commits `b5d7652`, `528343f`) - and a new, real, OPEN finding:
## touch input into the engine's native "First time settings" dialog could not be confirmed working

**`docs/ios.md` was stale** (written 2026-12-09, every box still unchecked despite nearly everything below it being
done) - rewrote it to reflect actual status, checking off real progress and correcting the plan where the actual
implementation diverged (engine runs in-process on a background thread rather than via `SDL_main`/
`UIApplicationMain`; touch controls are a floating overlay, not MFi-first). **First pass wrongly claimed the Brawl
Online core wasn't wired into the iOS build** - caught and corrected one commit later (`528343f`) after actually
checking with `nm` on `libEmissaryRecomp.a`: real `BrawlOnlineCore::*` symbols are present, and
`Online.prepareLaunch()` already writes the online `launch.env` (commit `c98b471`). **The core is fully wired in
and linked - the only real online gap is "no second player/device to test with," not a code or build gap.** Lesson:
don't write a status doc from memory/assumption even when it sounds plausible - check the actual binary/symbols
before asserting something isn't done.

**New finding while exploring the DVD-root milestone's own screenshots: `app.screenshot()` captures the ENTIRE app
upside-down on this device** (confirmed on both the engine's native ImGui view and the ordinary WKWebView launcher
UI - the status bar/clock render at the bottom of the PNG instead of the top in every screenshot checked this
session) - a capture-pipeline artifact, not a real rendering bug players would see. Also discovered via these
screenshots: the engine reaches its own **native, non-WKWebView "First time settings" dialog** after "PLAY OFFLINE"
(ImGui-rendered: Frame rate/Resolution/Display dropdowns, an OK button, "FOR BRAWL ONLINE" header) - further
real-UI progress than previously confirmed by log alone.

**Initially unresolved after three coordinate guesses, then RESOLVED (the touch-delivery half, not the exact
coordinate): SDL does deliver finger events to the engine correctly - this is purely a coordinate-mapping problem,
not a touch-input wiring gap.** Tried three `XCUICoordinate` taps at the computed "OK" button position first: (1)
screenshot-direct normalized offset, (2) the 180°-inverted offset, (3) dead-center as a neutral sanity check - all
three produced zero visible change. Rather than guess a fourth coordinate, added a temporary diagnostic
(`Log.info("DIAG: imgui::process_event got a finger event, type={}", ...)` in `wiicompiled/aurora-main/lib/
imgui.cpp`'s `process_event`), rebuilt `libEmissaryRecomp.a` (`-DMKW_IOS_EMBEDDED=ON`/`ninja WiiCompiled`/
`-DMKW_IOS_EMBEDDED=OFF`/re-merge, `CURRENT_PROJECT_VERSION` -> `14`), and ran one more tap at screen center.
**The log showed `DIAG: ... type=1792` then `type=1793` (SDL_EVENT_FINGER_DOWN then _UP) - confirmed, with direct
evidence, that XCUITest's synthetic touch is delivered all the way to the engine's own event loop as a real finger
event.** So `TouchControls.swift`'s overlay isn't swallowing it, SDL's iOS backend *is* generating finger events
from this window, and `ImGui_ImplSDL3_ProcessEvent` *is* receiving them - the only remaining unknown is the
precise coordinate transform from XCUITest's `normalizedOffset` space to wherever SDL/ImGui places the cursor,
which three guesses (two opposite orientation hypotheses plus center) failed to nail. Diagnostic removed afterward
(confirmed via `git diff` showing no change to `imgui.cpp`), archive rebuilt clean.

**Follow-up attempt, same day: tried to empirically derive the transform by logging SDL's own
`event.tfinger.x/y` for 3 taps at distinct known `normalizedOffset` points - inconclusive, only 1 of 3 taps
registered.** Tapped (0.1,0.1), (0.9,0.1), (0.1,0.9) in sequence (2s apart) on the First-time-settings screen with
a new diagnostic (`Log.info("DIAG: finger down at normalized ({}, {})", event.tfinger.x, event.tfinger.y)` in
`imgui.cpp`'s `process_event`, logging SDL's own documented (0,0)-top-left/(1,1)-bottom-right window-relative
touch coordinate). **Only ONE `DIAG: finger down` line appeared in the whole log** (`(0.15255377, 0.710041)`,
presumably from the first tap) - the second and third taps produced no logged finger-down at all, for reasons
not yet understood (possibly SDL/iOS touch debouncing in quick succession, possibly the test's `.tap()` on the
*same* `XCUIApplication` coordinate object behaving differently for rapid repeats - not investigated further this
round). With only one data point, the transform could not be solved (need at least 2-3 independent points for a
2D affine fit). **A promising-looking but ultimately FALSE lead followed:** right after that single logged tap,
the console.log showed new one-time Metal shader-compilation warnings and the per-frame "game" timing jumping from
~1.7ms to ~10ms - both signals that would normally indicate the screen advanced into a new render path (e.g. real
gameplay). **Directly screenshot-verified this was a false lead: a before/after screenshot of the exact same tap
sequence showed the identical "First time settings" dialog, completely unchanged**, by every visible detail (same
Frame rate/Resolution/Display values, same "FOR BRAWL ONLINE" header, same OK button) - so the shader-compile/
frame-timing change must have an unrelated cause (most likely background asset streaming or lazy shader
compilation for the settings UI itself, unrelated to any tap) and does **not** indicate the dialog was dismissed.
Diagnostic removed again (confirmed via `git diff`), archive rebuilt clean again.

**Current status: dismissing "First time settings" via a raw `XCUICoordinate` tap remains unsolved** - touch
delivery is confirmed working (SDL receives finger-down/up), but the exact coordinate transform/landing position
for "OK" is still unknown, and the one single-point data sample gathered doesn't cleanly fit a simple direct,
180°-inverted, single-axis-flip, or transpose hypothesis on its own (x~0.15 is roughly plausible for several of
these, y~0.71 doesn't cleanly fit any of them against an input of (0.1,0.1), (0.9,0.1) or (0.1,0.9)). **Next
step, if this is picked up again: get a REAL, reliable multi-point calibration** - e.g. increase the delay between
taps further (iOS/SDL touch coalescing across rapid taps is a real candidate to rule out first), or do each tap in
its own separate test-method invocation (one fresh app launch per data point) rather than 3 in a row within one
launch, to guarantee each one is independently captured. Until a clean multi-point fit is obtained, further blind
single-coordinate guesses for "OK" are not worth more test cycles - this needs a reliable calibration method first.
**Do not treat this as "touch controls don't work"** - this is specifically about one coordinate-mapping detail
for raw `XCUICoordinate` taps in automated testing, not a player-facing input gap: a real player's finger lands
exactly where they look at it, with no screenshot-capture layer in between. `TouchControls.swift`'s shipped,
already-merged in-game GameCube overlay (section 3 of `docs/ios.md`) is a separate, still-also-unverified-
interactively item, unaffected by any of this.

## 2026-12-13: TOUCH CONTROLS CONFIRMED WORKING on the iPad (commit `1e60f66`)

The user said to stop chasing the XCUITest coordinate problem and move to touch-controls verification
(see [[feedback-dont-chase-test-tooling-bugs]]). Path that worked:
- **Skip the "First time settings" box with config, not taps:** `first_time_settings_shown = true` under `[video]`
  in the device's `Library/Application Support/WiiCompiled/Config.toml` (read by `FirstTimeSettingsWanted()` in
  `runtime/src/settings_menu.inc`; env `BRAWL_FIRST_TIME_SETTINGS=0` also works). It is set on the iPad now.
- **Real bug found and fixed:** `TouchControls.window` was `private static weak var`; a `UIWindowScene` does not
  retain its windows, so the overlay was freed the moment `attach` returned (never drawn, never touched). Made it
  strong. Found by NSLog-ing `scene.windows` 20 s in: the overlay window was simply absent.
- **Verified:** overlay draws above SDL's window (level normal+1), re-lays out portrait->landscape (1133x744 pt),
  a 0.3 s `press(forDuration:)` at `layoutLandscape`'s A (normalized (0.803, 0.660), maps directly - no flip
  needed for the overlay) accepted Brawl's "Create a new save file?" prompt; the game then played its intro and
  a 4-player attract-mode demo match (Diddy/Yoshi/Dedede/Pikachu) with the overlay over it.
- **Gotcha:** a bare XCUITest `tap()` on an overlay button is shorter than one pad poll and the game never sees
  it - use `press(forDuration: 0.3)`.
- NSLog/stderr from the app lands in the engine's console.log, so Swift-side diagnostics need no engine rebuild.
- Not yet done: steering a fighter with the stick in a player-started match (title -> character/stage select).
  That's the next parity step; then live multiplayer (needs a second device).

## 2026-12-13 (later): background crash fixed (commit `1882484`); touch menu-walk findings

- **Real crash fixed:** going to the background (Home/app switcher) killed the game. `aurora_begin_frame` ->
  `gpu::release_surface` -> `SDL_ReleaseWindowFromGPUDevice` -> SDL destroys its Metal UIView on the ENGINE thread
  (EmissaryBridge_Start's std::thread, not main) -> UIKit assertion -> "Unhandled non-std C++ exception" ->
  `crash_terminate.txt`. Fix in `aurora-main/lib/aurora.cpp`: under `SDL_PLATFORM_IOS`, keep the surface and skip
  the frame while not presentable. Verified: Home, back after 8 s, no crash, main-thread heartbeat continuous,
  game kept rendering. Other engine-thread UIKit calls remain (Main Thread Checker warnings at startup for
  `connectedScenes`/`addInteraction`/etc. from SDL window creation) - harmless so far, but the same class of bug.
- **Touch menu walk:** overlay presses drive the real menus (START skips intro -> "Press any button" title; a
  press knocks the attract demo back to the title). The "4 ways to play!" screen is part of the title's attract
  loop, not a prompt.
- **XCUITest coordinate root cause found (harness only, not players):** `app.coordinate(withNormalizedOffset:)`
  maps against the LAUNCHER window, which stays portrait (744x1133) under SDL's landscape window - so the offset
  computed for START (0.5, 0.93) actually landed on A at (862, 562), and A's (0.803, 0.66) landed clamped at the
  right edge (1132, 256). Earlier "A accepted the save prompt" was really the START-offset press hitting A.
- **Never press via SpringBoard coordinates** (`XCUIApplication(bundleIdentifier: "com.apple.springboard")`):
  it backgrounds the app (that's what exposed the crash) and could tap the user's home-screen icons.
- `XCUIDevice.shared.press(.home)` + `app.activate()` is the safe background test; `app.state` right after can
  read `.runningBackground` even though the app did come back (flaky once, fine on rerun) - trust the app's own
  lifecycle NSLogs over it.
- Next for stick-in-match: aim presses through an element whose frame is landscape (e.g. the SDL/overlay window
  via `app.windows`), or give overlay controls accessibility elements so XCUITest can press them by label.

## 2026-12-13 (later still): STICK CONFIRMED (docs commit `0441eb7`) + windowed-apps finding

- **Aiming XCUITest at the overlay, solved:** use the game's landscape window, not the app:
  `app.windows.allElementsBoundByIndex.first { $0.frame.width > $0.frame.height }` then
  `.coordinate(withNormalizedOffset:)` with `layoutLandscape`'s positions - A landed at (909.9, 490.9) vs the formula's
  (909.8, 491.0). Stick: `press(forDuration: 0.1, thenDragTo:, withVelocity: .fast, thenHoldForDuration: 1.0)` from
  centre (0.158, 0.640) to e.g. (0.250, 0.640) for right.
- **Verified:** A presses walked intro -> title -> main menu -> Group; stick right then down moved Group's selection
  Brawl -> Rules -> Tourney (help text changed to match). Buttons + stick both confirmed reaching the game.
- **Windowed apps (real, next to fix):** `Info.plist` has `UIRequiresFullScreen` = true; on this iPad (windowed
  multitasking on - wallpaper and dock visible around the game in every screenshot) iPadOS shows the game as a
  ~0.657x scaled window at (0, 323, 744x488) in screen points, its bottom running off-screen: START (y 0.93) and the
  D-pad (y 0.88) are unreachable there. Plan: drop `UIRequiresFullScreen`, make SDL/aurora + the overlay follow
  scene size changes (overlay already re-lays out on bounds change; aurora has native-resize handling).
- Remaining order (docs/ios.md): 1 windowed apps, 2 a fighter in a player-started match, 3 live multiplayer
  (second device), 4 AppUpdate/CI/distribution/soak test.

## 2026-12-13 (night): resizable window + portrait fit (commit `f881e79`)

- Dropped `UIRequiresFullScreen`. The iPad is held in PORTRAIT with windowed apps on: the app now gets a
  668x1018-pt window at (38, 58). In a tall window `TouchControls.fitGameWindow()` resizes SDL's UIWindow (found by
  root VC class `SDL_uikitviewcontroller`) to the top third (668x339), as Android's `GameActivity.fitSurface`;
  re-applied on layout and on every 0.25 s selection poll. The overlay paints outside the game black and claims
  touches there (else the launcher showed through and its buttons were tappable). Only while touch is selected.
- Verified: game renders in its band; portrait overlay positions (from `layoutPortrait`, 668x1018): A (0.777,
  0.613), stick (0.288, 0.613), full tilt +-0.115 x / +-0.076 y, aimed via the TALL window
  (`app.windows` height > width). 4 A presses: intro -> title -> menu -> Group -> Brawl CHARACTER SELECT; stick
  moved P1's hand cursor.
- Screenshots: `XCUIScreen.main.screenshot()` = whole screen (still 180-rotated); `app.screenshot()` captures only
  the key window's rect, mirrored - wrong strip. Game band in the full capture: crop 1336x678 px at offset (y 1472,
  x 76), then `sips -r 180`.
- Next: pick a fighter (A on a portrait), add a CPU, start a match, move the fighter. Then multiplayer (2nd device).

## 2026-12-13 (night, later): WHOLE MATCH BY TOUCH confirmed (docs `287a9ac`); playback fix `ea7f9a4`

- `ea7f9a4`: no touch overlay for a replay/spectated game (`startEmissary(replayComm:)` attaches only when
  `replayComm == nil`), as Android. Build-verified only (no replay file to try).
- Full match by touch in portrait: after 4 A presses (intro, title, menu, Group) the Brawl character select is up;
  stick up 0.4 s = P1 hand onto Zelda (hand moves ~fast: 0.4 s crosses most of the roster's height), A picks;
  right 0.3 s + down 0.4 s = onto P2's NONE, A -> CPU (Random), "READY TO FIGHT"; START (portrait (0.5, 0.376))
  -> stage select; A -> random stage; match. Stick right/left moved Zelda (ran off an edge), A attacked.
- Step-driven test pattern that worked (reverted after): `kSteps` list of ("a"/"b"/"start"/"up"/..., hold, wait),
  stick via `press(forDuration: 0.05, thenDragTo:, withVelocity: .fast, thenHoldForDuration: hold)`, full-screen
  capture after each; helper script crops the game band. Rebuild from this note if needed again.
- `xcodebuild test` sometimes fails at once with "Device is busy (Connecting to ...)" - just rerun; devicectl
  shows it connected.
- Remaining: live multiplayer (needs a 2nd device), AppUpdate, CI, distribution, FPS/thermal soak test. Latent:
  SDL window creation calls UIKit off the main thread (Main Thread Checker warnings) - same class as the
  background crash; works so far.

## 2026-12-13 (early morning): soak test done (docs `5658515`)

10 min attract-loop demo matches: thermal nominal (0) throughout, `isIdleTimerDisabled` true (SDL's
DisableScreenSaver via aurora window.cpp - covers Android FLAG_KEEP_SCREEN_ON), 110 slow frames of ~36k, no
upward trend, clustered at scene loads (worst 566/183 ms in end_frame on disc-read frames). Android
GamePerformance's Wi-Fi low-latency lock + sustained perf mode: no public iOS API. Method: temporary 30 s NSLog
heartbeat (timestamps) + awk bucketing of the engine's untimestamped "[vi] slow frame" lines between heartbeats.
Remaining: multiplayer (2nd device), AppUpdate, CI, distribution.

## 2026-12-13 (afternoon): SideStore/AppUpdate/CI built; Project+ finally boots on the iPad (commits ef4f510, 3d1ada4,
## a223880, b5248e8, cae4578). EVERYTHING TESTED BEFORE THIS WAS PLAIN BRAWL, NOT PROJECT+

- Distribution: `tools/ios/{build-engine.sh,package-ipa.sh,sidestore_source.py}` + `.github/workflows/ios.yml` (tag
  `ios-v*`, unsigned IPA, SideStore source JSON on the `ios-source` prerelease). Unsigned IPA re-signed locally and run
  on the iPad = works. **The workflow itself is untested (needs a push); brawlonline.net's local `ios` branch has an
  unpushed commit the CI needs.** `AppUpdate.swift` checks GitHub releases + the desktop feed (verified: alert shown).
- **Wrong-folder bug (b5248e8)**: app files live in Documents (`GameActivity.dataDir`), engine files in
  `Library/Application Support/WiiCompiled` (`GameActivity.engineDir`); on Android they are one folder. launch.env,
  debug.env, Codes/, Config.toml now go to engineDir; launch.env names the card with `BRAWL_SD_IMAGE=<abs path>`.
  Verified in the engine log: "[sd] SD card inserted ... (2000 MiB)", "[gecko] 12763 code lines", 852 functions patched.
  **Not yet seen on screen.** Old frame-rate/soak/"whole match" results were plain Brawl: redo on Project+.
- **Project+ download (cae4578)**: killed by iOS jetsam at ~90% (footprint 3.3 GB, no crash report) because of one
  1.8 GB request + no autoreleasepool on the background queue. Now 16 MB ranges, pool per range, flat 78 MB, ~4 min.
  Needs `Resources/PPOnline.rel` + `PPOnline.json` in the app (gitignored; pulled from the Android APK's
  assets/plugins since kuribo-llvm has no Intel-mac build). Download failures/success are now shown in a dialog (2ac9ef7).
- `Online.swapNand` now swaps the engine's NAND in engineDir (2ac9ef7); online swap itself untested (needs 2nd device).
- TODO: engine
  patch for 0.2.45 (`brawl-online-core-android.patch` upstream fails on one hunk); iPhone needs USB once (tunnel
  unavailable) before any multiplayer test.

## 2026-12-15: in-process quit/relaunch (commit 603f560)
- Hold Start 0.8 s opens the engine menu (Escape); the touch overlay claims every touch while shown and forwards non-control touches as SDL mouse events; menus read the touch pad (TouchPad::GetHeld).
- Quit no longer exits the app: `EmissaryBridge_EndSession` resets once-per-process engine state (ResetDataSections, DVDResetForNewSession, VIResetForNewSession, GuestFiberManager::AbandonForNewSession, BrawlOnlineUiResetForNewSession, GuestCodePatch::ResetForNewSession, SdCard::Shutdown resets g_tried, aurora_shutdown on main, GX worker g_stop cleared, imgui textures kept across shutdown) and parks its thread; launcher shows again.
- Test with no touches: launch with env `BRAWL_AUTOCYCLE=<n>` (+`BRAWL_AUTOCYCLE_SECONDS`) via `devicectl device process launch --environment-variables '{...}'`; log lines `[autocycle]` in WiiCompiled/Logs. XCUITest on the iPad fails with "Timed out while enabling automation mode" even when unlocked (unresolved).
- Debug recipe that worked: in-app thread dump (mach task_threads + fp walk) symbolicated with `atos -l <base+slide>`, plus `devicectl device copy from --domain-type systemCrashLogs --source /` for .ips crash reports.
- Still open: launcher's "UNHANDLED gameSwitchRequest" spam, Logs folder ~1 GB on iPad, iPhone needs USB once, core-patch 0.2.45 hunk, ios.yml untested.

- 2026-12-15: user confirmed by hand on the iPad that hold-Start, Exit, Play resumes Emissary correctly (commit 603f560). Remaining: multiplayer/NAND swap (iPhone over USB), gameSwitchRequest log spam, prune iPad Logs (~1 GB).

- 2026-12-15 (714bb5c, next commit): launcher gameSwitchRequest/prepareSearchGames now answered (no spam); app prunes Logs to newest 5 at launch; NSLocalNetworkUsageDescription added (build 15). Online mode is already active on the iPad (launch.env has BRAWL_ONLINE_CORE, PPOnline plugin loads). Multiplayer next step needs a 2nd client: iPhone over USB, or a replay played on the iPad (single-device online-core check).
