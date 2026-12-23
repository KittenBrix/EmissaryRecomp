---
name: ui-tweak-controller-mode
description: "ui-tweak branch (2026-12-20): Dakota's controller-mode launcher UI merged onto our main; iOS reads controllers through EmissaryRecomp's input; test setup"
metadata:
  type: project
---

Started 2026-12-20. Dakota (n0rth-dakota/brawlonline.net-ui-tweak, remote `dakota` in the brawlonline worktrees, push DISABLED) made a controller mode for the launcher: bottom pill nav, gamepad/spatial nav (use_gamepad_nav.ts), a desktop USB GameCube adapter reader (gamecube_adapter.rs, nusb) that sends the page a `ppo-gamecube-adapter` event.

- Worktrees: brawlonline.net-ui-tweak (branch ui-tweak = origin/main + merge of dakota/main), emissaryrecomp-ui-tweak (branch ui-tweak from e511728, ios.lock's pin). Neither is pushed yet.
- User's decisions: controllers come from **EmissaryRecomp's own input functions** (aurora PADRead: adapter, SDL pads, player's mappings), not Dakota's reader, on our launchers. Desktop keeps Dakota's nusb reader (gated cfg(desktop); nusb has no iOS backend). Test on the **iPad with a simulated controller**, not the Simulator.
- Engine: pad.h PADMenuInputBegin/Pump/End + PADGetKind; EmissaryBridge_MenuInputBegin/Read/End (JSON in Dakota's event shape plus kind, fast, source "emissary"). Start calls End. Session-end SDL_Quit left stale handles in aurora's controller list; Begin clears them. aurora g_config.userPath dangles after a session (points at RuntimeMain's local), so the menu input keeps its own copy.
- Launcher: EmissaryGlue.swift polls at 60 Hz on the main thread, paused while a game runs; app/src/mobile/menu_input.rs evals the event into the page. The page ignores the web view's Gamepad API when source is emissary.
- Changed Dakota's default: the controller layout shows only while the setting is on AND a controller is connected (useControllerLayout). The user described it as "enable controller support when one is plugged in". Also fixed two components that tested the hook's tuple (always truthy).
- Test hooks (never commit): scratchpad ui-tweak-pad-test-hooks.patch, an SDL virtual joystick driven by PPO_IOS_PAD_SCRIPT (tokens a,b,x,y,start,lb,rb,up/down/left/right,lt,rt,sup/sdown,cup.. ,w<ms>,snap<name>), PPO_IOS_PAD_KIND=gamecube, log in Documents/padtest.log, snaps in Documents/snap-<name>.png. The old launcher-test-hooks.patch and ipad-test.sh were lost from the scratchpad on 2026-12-20.
- A new worktree needs ignored files copied from brawlonline.net-ios-tauri: toolchains/, launcher/src/renderer/components/rank_badge/images/, and launcher/release/plugins (when game-code is unchanged).
- Android: the launcher page there still uses the WebView Gamepad API (the engine runs in the separate :game process). Adapter in Wii U mode on Android menus is not done.

Related: [[tauri-ios-migration]]

## Status 2026-12-20 evening
- Works on the iPad mini through the engine (SDL virtual gamepad): connect, RB/LB tabs, D-Pad focus, Start opens Settings, B closes. Commits: launcher c898d5682 (merge), 0257f54fb, c1a088dbd; engine 8d8ab47, ee12b8f. Not pushed, no PRs yet.
- Bugs found on device: SDL_Init needs SDL_SetMainReady outside a session (crash at launch); WKWebView document.hasFocus() is always false (page dropped every press); aurora gives LB no GameCube button (LB = menus' prev tab on non-GC pads now); the first event can arrive before the page loads (Swift resends every 1 s).
- Test gotcha: DispatchQueue.main.asyncAfter coalesces near deadlines (press and release fired together); the mock driver steps on a 10 ms Timer with tolerance 0. The hooked files are saved in the scratchpad (EmissaryGlue.hooked.swift, EmissaryBridgeSimulator.hooked.c, ui-tweak-pad-test-hooks.patch); the runner is pad-test.sh. Copying the whole Documents folder off the iPad pulls an 8.5 GB ISO: copy single files.
- Not done: the GameCube-kind mock (PPO_IOS_PAD_KIND=gamecube), Android, a real controller.
