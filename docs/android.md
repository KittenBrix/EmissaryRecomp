# Android

The game as an Android app (`wiicompiled/android`, package `net.brawlonline.emissary`): SDL's activity
running `libmain.so` (the translated game, the runtime, SDL and Brawl Online's core in one library),
arm64-v8a for phones and x86_64 for the emulator.

## Building

    powershell -ExecutionPolicy Bypass -File tools\android\build.ps1 [-Abi arm64-v8a|x86_64] [-Install] [-SkipNative]

Needs the Windows host toolchain (`toolchain\env.ps1`), an extracted disc in `Disc\DATA`, and the Android
SDK with NDK 29 and JDK 17. Brawl Online's core is fetched at `brawl_online.lock`'s commit into
`build\brawl-online-android` and `tools\android\brawl-online-core-android.patch` is applied to it (the
`android` platform, logcat, a stand-in for Dolphin's AndroidCommon.h; the same changes are in brawlonline.net's
`core/`, so once the lock names a core that has them the patch is dropped). `tools\android\run.ps1` starts
the app and collects its logs and a screenshot.

## Playing

The setup screen ("Emissary setup") imports the disc (.iso/.ciso/.wbfs) and an SD card image. Offline, any
Project+ card plays as on a PC (its `RSBE01.GCT`).

From a PC over USB debugging, without root:

    powershell -ExecutionPolicy Bypass -File tools\android\device.ps1 [-Serial <id>] [-Install] [-Account launcher|<user.json>]

installs the APK and streams the extracted disc (`Disc\DATA`), the online card, NetplaySave and an account into
the app's internal storage (`files/data`, through `adb exec-in run-as`: files adb pushes to the external folder
stay the shell's and the game can't read them). Once `files/data` exists the app and the runtime use it instead
of the external folder. `build.ps1 -ApkAbis arm64-v8a` makes a phone-only APK (about half the size; a copy of
each APK is kept as `build\apk\emissary-<abis>.apk`).

Speed: `tools\android\perf.ps1 [-Serial <id>] [-Seconds 120] [-Name <label>] [-NoRestart]` turns on the runtime's
fps log (`setprop debug.nsmbw.logfps 1`), runs, and writes `build\logs\perf-<label>.md`: fps per 2 s window,
game-thread ms per frame (16.7 is the budget), worst frames, the device's temperature and thermal status before
and after, and from an online match the core log's session and `recomp display:` lines.

## Brawl Online

What the desktop launcher does before it starts a recomp for Play (brawlonline.net
`launcher/src/dolphin/emissary/launch.ts`), the app does at each start (`Online.java`) when "Play online" is on
and it has:

| | From | On the device |
|---|---|---|
| The online SD card: P+ with Brawl Online's plugin (`/Project+/pf/plugins/PPOnline.rel`) | the launcher's `netplay\pponline-sd\sd.raw` | `files/sd.raw` (+ `sd.raw.online`), opened read-only (`BRAWL_SD_VOLATILE_WRITES=1`) |
| Its netplay codes, `/Project+/NETPLAY.GCT` + `gc.txt` | the card | `files/Codes`, taken off the card at each start (offline: `RSBE01.GCT`) |
| The Brawl save template (P+'s `Sys/NetplaySave`) | the launcher's `netplay\User\NetplaySave` | `files/NetplaySave`, copied fresh into `files/NAND` at each online start; the player's own saves wait in `files/NAND.offline` |
| The core's User folder: `Config/Dolphin.ini` `[Online]`, `Online/user.json` (uid, play key, connect code) | signing in on the setup screen (the accounts API's `POST /v1/auth/login`, whose answer carries user.json; the session is ended again), or the launcher's | `files/User` (`BRAWL_ONLINE_CORE`) |

The launch environment goes to the runtime by `Os.setenv` and by `files/launch.env` (read in `SDL_main`):
under ARM translation (an arm64 build on an x86_64 device) `Os.setenv` never reaches the translated library.

From a PC with the launcher (signed in, having played online once), `tools\android\online.ps1 [-Account]`
pushes all of it over adb. On a phone without adb, import the online card and the NetplaySave folder from the
setup screen and sign in there.

**Versions.** The core reports `appVersion` = the lock's (the Brawl Online release of the core it was built
from) and `platform` = `android`, `engine` = `emissary`. mm holds an `android` build to the newest recomp
release that has an `-Android.apk` download (that release's `manifest.json` `brawlOnline`), or to
`latest-emissary-android.yml` when one is published; until then, as any platform without a feed (the
oldest launcher feed at or above its version: a build of the current release's core plays, an older one is
told to update). Game reports, speed checks and logs show the platform and engine as for the desktop builds.

Not done: making the online card on the device (installing the plugin onto a plain P+ card needs a FAT32
writer; the app takes the launcher's card), touch controls (a controller or keyboard plays), and an APK in
the releases (CI).
