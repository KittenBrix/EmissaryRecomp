// EmissaryBridge.h - the embedded iOS launcher's entry point into the engine, the iOS twin of
// brawlonline.net's DolphinBridge.h (same plain-C-ABI reasoning: Swift calls C/C++ directly through a bridging
// header, no JNI/JVM marshaling involved). Only built when MKW_IOS_EMBEDDED is on (PublicProducts.cmake) - the
// standalone iOS build (WiiCompiled.app) does not compile this file in at all.
//
// Unlike DolphinBridge's many small get/set calls, this bridge is really just one call: EmissaryBridge_Run
// (main.cpp) already blocks for the whole game session the way RuntimeMain always has, so the launcher needs
// this wrapped on its own thread, not called directly on the UI thread. See docs/ios.md step 3 and
// emissaryrecomp_ios_port.md's "Link EmissaryRecomp into the launcher app's process" for the fuller design
// (SDL3's SDL_PROP_WINDOW_CREATE_WINDOWSCENE_POINTER, Aurora_SetIOSHostWindowScene in aurora-main/lib/window.cpp).
#pragma once

// The Swift bridging header parses this as plain Objective-C, not C++ - `bool` isn't a keyword there without
// this (DolphinBridge.h sidesteps the whole question by using `int` for its booleans instead; stdbool.h is the
// more direct fix and is valid, harmless to include from C++ too).
#include <stdbool.h>

#if defined(__GNUC__) || defined(__clang__)
#define EMISSARY_BRIDGE_EXPORT __attribute__((visibility("default")))
#else
#define EMISSARY_BRIDGE_EXPORT
#endif

#ifdef __cplusplus
extern "C" {
#endif

// Called once, on some unspecified thread (not necessarily the one EmissaryBridge_Start was called from), when
// the engine's own thread function returns - i.e. the player quit the game and control is returning to the
// launcher, the same transition Android's GameActivity finishing back to LauncherActivity represents. exit_code
// is RuntimeMain's return value. The launcher should tear down whatever view it built around the engine's
// UIWindowScene and bring the launcher's own UI back to the foreground.
typedef void (*EmissaryBridge_ExitCallback)(int exit_code);

// Starts the engine on its own background thread and returns immediately (never blocks - unlike RuntimeMain, the
// embedded engine must not block the thread it's started from, since the launcher's own UI keeps running).
// window_scene: a `(__unsafe_unretained) UIWindowScene*`, passed straight through to
// Aurora_SetIOSHostWindowScene so SDL creates the engine's window inside it, per
// SDL_PROP_WINDOW_CREATE_WINDOWSCENE_POINTER - not retained or read by this bridge itself, only forwarded.
// on_exit: called from the engine thread, right after RuntimeMain returns and before the thread exits - not
// necessarily back on the caller's thread, so the launcher must hop back to its own UI thread inside this
// callback before touching any UI.
// Before calling this, the launcher should have already written this session's launch.env (sd.raw, the boot
// file, codes, BRAWL_ONLINE_CORE, BRAWL_SD_VOLATILE_WRITES - EmissaryBridge_Run's ApplyIOSEmbeddedLaunchEnvironment
// reads it from ApplicationDataDirectory(), main.cpp) and whatever disc/card files that env file points at.
// Returns false (and starts nothing) if a session is already running - only one engine thread at a time.
EMISSARY_BRIDGE_EXPORT bool EmissaryBridge_Start(void* window_scene, EmissaryBridge_ExitCallback on_exit);

// Whether a session started by EmissaryBridge_Start is still running (its thread hasn't returned yet).
EMISSARY_BRIDGE_EXPORT bool EmissaryBridge_IsRunning(void);

// Asks a running session to quit - the same request the player's own window-close gesture already sends
// (an SDL_EVENT_QUIT, which the engine's main loop already handles), not a forced kill: the engine still runs
// its own shutdown and still calls EmissaryBridge_Start's on_exit when its thread actually returns, same as any
// other quit. A no-op if nothing is running. The iOS twin of Android's closeGame (LauncherGame.java) - unlike
// Android, there's no separate `:game` process to kill here, so this is cooperative rather than forceful.
EMISSARY_BRIDGE_EXPORT void EmissaryBridge_Stop(void);

// The on-screen touch controller (iOS's TouchControls.swift, the twin of Android's TouchControls.java), a thin
// pass-through to runtime/include/touch_pad.h's own TouchPad:: functions - no JNI involved here, just a direct
// call like the rest of this bridge. enabled: the overlay is attached/visible (false also zeroes the held
// state, same as every finger lifting at once).
EMISSARY_BRIDGE_EXPORT void EmissaryBridge_SetTouchEnabled(bool enabled);

// The settings' "Control device" is Touch (not a physical controller) - poll a few times a second to show/hide
// the overlay, same cadence as Android's SELECTED_POLL_MS.
EMISSARY_BRIDGE_EXPORT bool EmissaryBridge_TouchSelected(void);

// buttons: PAD_BUTTON_*/PAD_TRIGGER_* bits (dolphin/pad.h - TouchControls.swift keeps its own copy of the
// values, same as TouchControls.java does). Sticks: -127..127, up and right positive. Triggers: 0..255.
EMISSARY_BRIDGE_EXPORT void EmissaryBridge_SetTouchPad(int buttons, int stickX, int stickY, int substickX,
                                                        int substickY, int triggerLeft, int triggerRight);

// The launcher's `--probe-disc <image>` (DvdRoot::Probe), asked in this process: whether the engine reads the disc
// image in place. Prints its "disc-probe: ..." line and returns what the program's exit code would be (0 readable,
// 2 unsupported, 3 not a disc or damaged, 4 can't open). Safe while no game runs.
EMISSARY_BRIDGE_EXPORT int EmissaryBridge_ProbeDisc(const char* image_path);

// The launcher's menus while no game runs (Brawl Online's controller mode): the controllers as the game reads them
// (aurora's PADRead: the GameCube adapter, every pad SDL knows, the player's own mappings), no window needed. Main
// thread only. Begin when the launcher shows (user_path: the engine's user folder, its saved mappings; NULL for
// none), Read as often as the menus want, End before EmissaryBridge_Start (which also ends it, as a safety net).
EMISSARY_BRIDGE_EXPORT void EmissaryBridge_MenuInputBegin(const char* user_path);
// The menus' view of the controllers, as JSON in `json` (NUL-terminated): {"connected", "kind": "gamecube" |
// "switch" | "standard", "ports": [{"port", "connected", "dir": "up" | "down" | "left" | "right" | null, "fast",
// "confirm", "back", "friends", "menu", "prevTab", "nextTab"}]}, in GameCube terms whatever the controller: A
// confirms, B goes back, Y friends, Start the menu, L and R (or Z) the tabs, the stick or D-Pad moves and the C-Stick
// moves fast. Returns its length, 0 when menu input isn't on, a game runs, or `capacity` is too small.
EMISSARY_BRIDGE_EXPORT int EmissaryBridge_MenuInputRead(char* json, int capacity);
EMISSARY_BRIDGE_EXPORT void EmissaryBridge_MenuInputEnd(void);

#ifdef __cplusplus
}
#endif
