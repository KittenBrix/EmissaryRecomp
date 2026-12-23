---
name: tauri-ios-migration
description: "iOS launcher moved to upstream's Rust/Tauri launcher (2026-12-19); worktrees, build steps, what works, what's left"
metadata:
  type: project
---

User decided (2026-12-19) that the iOS app follows upstream onto Tauri (upstream rewrote the launcher in launcher/src-tauri). Android stays on the TypeScript WebView backend; it does not need Tauri.

- Worktrees: brawlonline.net-ios-tauri (branch ios-tauri; merge origin/main into it to update), emissaryrecomp-ios-tauri (branch ios-tauri; merge origin/master, which is the Android fork's engine pinned by android.lock).
- Xcode project: launcher/src-tauri/app/gen/apple (xcodegen from project.yml; gen/apple is committed). scripts/build-rust.sh builds the Rust lib.
- New app id net.brawlonline.launcher, installed beside the old net.brawlonline.emissary. The user trusted the dev cert on the iPad 2026-12-19; sign-in works on device.
- Device build: in launcher/, gen/apple/scripts/build-page.sh (the page, stamped with android.lock's appVersion; plain npm run build shows v0.1.0) and npm run stage:plugin first (Xcode copies release/app/dist and release/plugins into the bundle), then xcodebuild -sdk iphoneos -configuration release DEVELOPMENT_TEAM=G3246VHLZD -allowProvisioningUpdates, then devicectl install.
- Versions must match upstream (user's rule): launcher = android.lock appVersion (build-rust.sh exports PPO_APP_VERSION and TAURI_CONFIG), engine = EmissaryRecomp VERSION (v0.7.31 on 2026-12-19) with core appVersion via build-engine.sh -AppVersion.
- Engine: PATH=~/.pyenv/versions/3.12.10/bin:$PATH tools/ios/build-engine.sh -Game ~/Desktop/code/emissaryrecomp/build/macos/disc -BuildDir build/ios -AppVersion 0.2.63 (pyenv shims fail). Copy libEmissaryRecomp.a, .json and engine-assets/ from wiicompiled/ios/App/EmissaryBridge to gen/apple/Externals/emissary. The app needs engine-assets (dsp_coef.bin, wii_bootstrap, fonts) and Dolphin's Sys, or the engine aborts at start.
- In-app engine: crates/dolphin/src/in_app.rs hook; app/src/mobile/emissary.rs seeds a fake install and starts the engine through Swift glue. iOS is built "packaged" (PPO_PACKAGED=1).
- Plugin toolchain: the mirror has no Intel Mac kuribo-llvm, so it was compiled from source in ~/Desktop/code/toolchain-src (DotKuribo/llvm-project 377c67c, clang+lld, PowerPC). elf2rel was built with its Boost use replaced (Homebrew has no Intel bottles). brawlonline.net-ios-tauri/toolchains links to them. The user chose this over accepting Docker's license.
- iOS skips game-asset extraction (needs DolphinTool), as Android does.
- Releases (2026-12-19): brawlonline.net .github/workflows/ios.yml on the fork (kittenbrix/brawlonline.net, branch ios-tauri, pushed). Unsigned .ipa for SideStore as release ios-v<appVersion>[-n], SideStore source on release ios-source. ios.lock pins the EmissaryRecomp commit (bump it after engine changes are pushed to the emissaryrecomp fork's ios-tauri). Encrypted caches: the engine per pin, the engine build folder, Rust. Publish via Run workflow on ios-tauri (tag runs can't see branch caches). The local ios-tauri branch tracks origin/main: push with `git push origin ios-tauri:ios-tauri`, never a bare push.
- Testing on the iPad: XCUITest times out enabling automation, so window.rs has an uncommitted hook (PPO_IOS_CLICK, PPO_IOS_CLICK_THEN, PPO_IOS_CLICK_DELAY; PPO_IOS_STOP_AFTER, PPO_IOS_CYCLES, PPO_IOS_GAP for launch/quit cycles; env at devicectl launch) that clicks page buttons and logs to main.log. Never commit it. The engine's own log is netplay/emissary-recomp/UserData/Logs/<run>/console.log.
- Works on device 2026-12-19: Launch boots Project+ with PPOnline; Play unranked starts the game and hands it the room. Touch controls hide while a gamepad is connected. Quitting and relaunching works (fixed 2026-12-19: Rust exit callback off the main thread; engine per-session state must be reset in EmissaryBridge_EndSession since sessions share one process). Left: a real online match. Replays work too (2026-12-20); a replay on Final Destination drew its edges pure magenta (255,0,255), cause unknown, asked the user. Spectating works (2026-12-20): Watch starts the playback engine, which follows the live stream; its engine logs are in netplay/emissary-recomp/playback/UserData/Logs, not the netplay one.

Related: [[emissaryrecomp-ios-port]]

## PRs (opened 2026-12-20, for the user to run by Tom before merging; do not merge)
- KittenBrix/brawlonline.net#3 (ios-tauri → main) and KittenBrix/EmissaryRecomp#4 (ios-tauri → master, on the fork, not kalomaze). gh is at ~/.local/bin/gh, logged in as KittenBrix.
- Both had two /code-review high passes, with fixes. ios.lock pins engine d5401bf.
- After that: a new branch to mirror Android's publishing (desktop-watch / auto-release / promote / track) for iOS.
- Path rule after updates: settings paths move only if they are in this app's own earlier data folder (Library/Application Support/.brawl-online-containers), or if the old folder is gone and the same place exists here.

## Status 2026-12-20 03:20
- Merged: brawlonline.net#3 and #4 (iOS releases follow Android: ios-auto-release / ios-promote / ios-track, app icon, docs/TODO.md), and EmissaryRecomp#4.
- The repo variable IOS_AUTO_RELEASE is "on" (set by the user on 12-14): robot iOS builds release to SideStore without a device test.
- Blocker: desktop 0.2.64 changes .github/workflows/client.yml, and Android auto-release's push is refused (GITHUB_TOKEN can't push workflows). PR #5 lets the robot push with secret WORKFLOW_PUSH_TOKEN; the user has to create that token and secret.
- docs/TODO.md holds the user's TODO items (spectate menu button on mobile, Dakota's big-screen controller UI, D-pad quick chat in games).
- Seeing the iPad's screen: no screenshot tool is installed (devicectl has none). Test-only Swift in EmissaryGlue.swift (never committed; kept as a patch, which the scratchpad may lose) does it: PPO_IOS_SNAPSHOT="30" draws the scene's windows to Documents/snap-30.png with drawHierarchy, sorted by windowLevel (otherwise SDL's window covers the overlay), and PPO_IOS_ESCAPE_AT pushes Escape. Copy the PNG off with devicectl copy from, then shrink it with sips -Z 1200.
- PR #6 (Menu button in replays and spectating): checked on the iPad 2026-12-20; Escape opens the Options menu with Quit Game.

## Upstream sync 2026-12-20
- The brawlonline worktree has remote `upstream` = sarahkittyy/brawlonline.net (push URL DISABLED). Dolphin lives in that repo's dolphin/; Android builds it, iOS never has Dolphin.
- PRs: brawlonline.net#8 (sync-upstream-0.2.64: upstream main merged, Android Ranked Opponent + Show in replays, iOS hides Dolphin settings, locks to EmissaryRecomp f2def48) and EmissaryRecomp#5 (v0.7.33 merged); merge #5 first.
- ios-v0.2.63 was released by the robot at 07:58 (SideStore source: releases/download/ios-source/sidestore.json). Issues are disabled on the repo, so the robots' "needs a person" issues can't be opened.
- The user's own gh login can push workflow-file changes; GITHUB_TOKEN can't (PR #5).
- 2026-12-20 10:56: android-v0.2.64 (10:43) and ios-v0.2.64 (10:56) released; SideStore source lists 0.2.64. PRs #6, #7, #8 merged; #5 open (optional token). The Android watcher's queued runs didn't restart the robots, so they were started by hand. ANDROID_AUTO_RELEASE is on too: robot builds go straight to Latest.
- Open question to the user: magenta edges on Final Destination in an iOS replay.

## 2026-12-20 afternoon
- brawlonline.net#10 (ios-iphone-corners): page padded by safe-area insets in the theme colour (body padding via viewport.js --ppo-safe-*), phones 1.125x. Built and installed on the iPhone, not yet looked at (phone was locked). User said: not black, use the theme colour.
- Shading setting: upstream PR kalomaze/EmissaryRecomp#49 (opened 2026-12-20 at the user's request), branch shading-setting on KittenBrix/EmissaryRecomp (worktree emissaryrecomp-shading, one squashed commit, force-pushed as it changes). Screenshots live on fork branch shading-pr-images (raw URLs in the PR body). Modes: Anime = simplified textures + models' own shading + sharp two-tone (user: 'looks really good, keep as is'); Minimal = simplified textures with hue-based palette, no shading at all; Minimal 3DS outline profile (index 17, darker shade of the colour under it); capes outlined (translucent draws that write depth + double-sided shells). Menu values title case (user asked; don't use all caps). Capture script: scratchpad ipad-test.sh <tag> <shading> <outlines> <snaps> <profile> — run loops under bash, zsh won't split args.
- Engine config on the iPad: netplay/emissary-recomp/UserData/Config.toml; the playback engine copies it per replay. In zsh, unquoted $X doesn't split: wrap devicectl calls in bash -c.
- The user's iPad can run resolution_multiplier 4 for tests.
- 2026-12-20: the iPad has a clean build (no test hooks): launcher branch ios-iphone-corners (main incl. PRs #6/#7/#8 + corners #10) with engine branch ios-shading in emissaryrecomp-ios-tauri (sync-upstream-v0.7.33, same tree as fork master e511728, + the shading commit; local, not pushed). The launcher test hooks (click/snapshot, window.rs + EmissaryGlue.swift) were removed from the tree and saved as scratchpad launcher-test-hooks.patch: `git apply` it before running ipad-test.sh, and remove it again before a build for the user. A test run leaves the app running inside a replay; reinstall or kill it after testing.

## 2026-12-20 night
- Engine minimum is iOS 17.0 (build-engine.sh), but the app/ipa/SideStore source say 15.0. Trial iOS 15 build in emissaryrecomp-ui-tweak/build/ios15 (IOS_DEPLOYMENT_TARGET / IOS_EXTRA_FLAGS env added to build-engine.sh, uncommitted). Nobody has an iOS 15/16 device to test on.
- A user's iPad 9 (A13, iPadOS 17.6, installs through TrollStore) crashed at every game start on 0.2.63 / Emissary v0.7.31 (the touch controls show, then the app is gone). Told to update to 0.2.64; awaiting the result and a crash report. The released ios-v0.2.64 ipa was verified to contain engine 0.7.33.
- Shading PR kalomaze/EmissaryRecomp#49: preload fix pushed as 6741168 (the subagent's worktree is emissaryrecomp-shading-ios). The user said to skip the code review and let the maintainers review it.
- Release queue (Tom, 2026-12-21): changes meant for the next robot release go into brawlonline.net's `<phones' version>x` branch (0.2.64x now). android-auto-release.yml's queue.sh merges it into the next Android release (changelog from its .github/android-changelog/next.md); the iOS robot then builds from that release. After merging a launcher PR to main, also merge main into the current x branch (temp worktree, explicit refspec push). Android takes KittenBrix EmissaryRecomp master unless the queue's android.lock pins another commit.
