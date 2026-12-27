package net.brawlonline.emissary;

import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.util.Log;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The launcher's game side on Android (brawlonline.net launcher/src/dolphin, main/ipc.ts): on the desktop it installs
 * and starts Dolphin or EmissaryRecomp; here the game is this app (GameActivity, in its own process), already set up
 * by the launcher (the disc: DiscImport; the online card: ProjectPlusSetup). Play starts it; quitting it brings the launcher back
 * (LauncherActivity.onResume -> {@link #onLauncherShown}), which the launcher hears as the game closing.
 */
final class LauncherGame {
    private LauncherGame() {}

    private static volatile boolean gameStarted;
    /** When the running game started (System.currentTimeMillis): its process's crash records are the ones after it. */
    private static volatile long gameStartedAt;

    private static void markStarted() {
        gameStartedAt = System.currentTimeMillis();
        gameStarted = true;
        PreviewEngine.close();
    }

    /** A game is on, or was started a moment ago and has no process yet. */
    static boolean startingOrRunning(Context c) {
        return gameStarted && System.currentTimeMillis() - gameStartedAt < 15000 || gameRunning(c);
    }
    /** Configure Dolphin opened Dolphin's own screens: the launcher back in front means they closed. */
    private static volatile boolean configuring;
    /** Re-checks of a game that may just have closed (onLauncherShown). */
    private static int closeChecks;
    /** What the last start was: "netplay" (Play) or "playback" (a spectated game, a replay). */
    private static volatile String gameKind = "netplay";
    /** The game started has a Dolphin process of its own (a room's, android:playRoom; a playback): it closes with it. */
    private static volatile boolean ownDolphin = false;
    /** The document checkValidIso last imported. */
    private static volatile String lastImported;

    private static final java.util.concurrent.atomic.AtomicBoolean stocksRunning = new java.util.concurrent.atomic.AtomicBoolean();

    /** Takes the stock icons off the disc and card in the background when they are missing or older, then tells the page. */
    private static void refreshStockIcons(LauncherBridge bridge, Context c) {
        if (!StockIcons.stale(c) || !stocksRunning.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                StockIcons.extract(c);
                bridge.emit("gameAssets_stateChanged", new JSONObject().put("state", StockIcons.state(c)));
            } catch (Exception e) {
                Log.w(LauncherActivity.TAG, "stock icons", e);
            } finally {
                stocksRunning.set(false);
            }
        }, "stock-icons").start();
    }

    static void register(LauncherBridge bridge) {
        final Context c = bridge.context();

        // --- the "Dolphin" the launcher installs: here, always installed --------------------------------------------
        bridge.handle("downloadDolphin", p -> {
            // Project+ (ProjectPlusSetup), as the desktop's start-up install: by itself only on an unmetered network.
            if ("netplay".equals(p.optString("dolphinType", "netplay")) && !ProjectPlusSetup.ready(c)
                    && ProjectPlusSetup.canDownload(c) && ProjectPlusSetup.automatic(c)) {
                ProjectPlusSetup.ensure(bridge);
            }
            final JSONObject event = new JSONObject();
            event.put("type", "DOWNLOAD_COMPLETE");
            event.put("dolphinType", p.optString("dolphinType", "netplay"));
            event.put("dolphinVersion", versionName(c));
            bridge.emit("dolphin_dolphinEvent", event);
            return success();
        });
        bridge.handle("getDolphinPaths", p -> new JSONObject()
                .put("executable", "")
                .put("userFolder", Online.userDir(c).getAbsolutePath())
                .put("playKeyFile", Online.userJson(c).getAbsolutePath())
                .put("gameFilesFolder", GameActivity.dataDir(c).getAbsolutePath()));
        bridge.handle("getProjectPlus", p -> {
            ProjectPlusSetup.ensure(bridge);
            return success();
        });
        // Settings > Mod Versions' Project+ row (use_pplus_versions.ts): the one release the app has, with its card's size
        // (0: not here, the row offers Download, which is getProjectPlus). Older releases for replays are not kept here.
        bridge.handle("getPPlusVersions", p -> new JSONObject()
                .put("current", ProjectPlusDownload.RELEASE)
                .put("states", new JSONArray())
                .put("currentCardBytes", Online.hasOnlineCard(c) ? Online.card(c).length() : 0));
        // Removes Project+'s card (and its codes); the netplay save template stays, as the player's saves are in it.
        bridge.handle("removeProjectPlus", p -> {
            if (gameRunning(c)) throw new IOException("Close the game first.");
            if (ProjectPlusSetup.downloading()) throw new IOException("Project+ is downloading: wait for it to finish.");
            Online.onlineCardMarker(c).delete();
            Online.deleteRecursively(Online.desktopCardState(c));
            Online.card(c).delete();
            Online.deleteRecursively(new File(GameActivity.dataDir(c), "Codes"));
            return success();
        });
        bridge.handle("removePPlusRelease", p -> {
            throw new IOException("Older Project+ releases are not kept on Android.");
        });
        bridge.handle("preparePPlusRelease", p -> {
            throw new IOException("Older Project+ releases are not available on Android.");
        });
        // EmissaryRecomp, the add-on BrawlOnline downloads beside its Dolphin (EmissaryPack), as the desktop's.
        final EmissaryPack.Progress progress = () -> {
            try {
                bridge.emit("emissary_state", EmissaryPack.state(c, false));
            } catch (JSONException ignored) {
            }
        };
        bridge.handle("emissary_getState", p -> {
            final JSONObject state = EmissaryPack.state(c, p.optBoolean("refresh"));
            // Settings > Add-ons "Update automatically" (on unless the player turned it off, as on the desktop), as the
            // desktop's update_watch: a newer pack while the game isn't running is downloaded now, on an unmetered
            // network only (on mobile data Play's own check, ensureCurrent, takes it); Play keeps using the one
            // installed until it is in place.
            if ("updateAvailable".equals(state.optString("status"))
                    && !Boolean.FALSE.equals(bridge.settings.value("emissaryAutoUpdate"))
                    && ProjectPlusSetup.automatic(c)) {
                new Thread(() -> {
                    try {
                        EmissaryPack.install(c, progress);
                    } catch (IOException | JSONException e) {
                        Log.w("LauncherGame", "EmissaryRecomp auto-update: " + e.getMessage());
                    }
                }, "emissary-update").start();
            }
            return state;
        });
        bridge.handle("emissary_install", p -> {
            try {
                EmissaryPack.install(c, progress);
                return new JSONObject().put("ok", true).put("state", EmissaryPack.state(c, false));
            } catch (IOException e) {
                return new JSONObject().put("ok", false).put("cancelled", EmissaryPack.cancelled())
                        .put("message", String.valueOf(e.getMessage()));
            }
        });
        bridge.handle("emissary_cancel", p -> {
            EmissaryPack.cancel();
            return success();
        });
        bridge.handle("emissary_remove", p -> {
            if (emissaryRunning(c)) throw new IOException("Close the game first.");
            EmissaryPack.remove(c);
            bridge.emit("emissary_state", EmissaryPack.state(c, false));
            return success();
        });
        // The launcher's game assets (game_assets/ipc.ts): on Android only the stock icons (StockIcons), taken off the
        // disc and card the first time they are asked for and again after either changes. The answers are
        // {state: GameAssetsState}, as the desktop's; a bare state read as none (blank pictures).
        bridge.handle("gameAssets_getState", p -> {
            refreshStockIcons(bridge, c);
            return new JSONObject().put("state", StockIcons.state(c));
        });
        bridge.handle("gameAssets_extract", p -> {
            StockIcons.extract(c);
            return new JSONObject().put("state", StockIcons.state(c));
        });
        // The update button (the logo at the top left, sidebar.tsx LogoButton). 1: Brawl Online itself, the desktop's
        // newest version built for Android (AppUpdate: downloads it and asks to install it over this one). 2:
        // EmissaryRecomp's Android pack, as Settings > Add-ons updates it, downloaded now unless the game is running.
        // updateAvailable false makes the launcher say there's no update.
        bridge.handle("checkForUpdate", p -> {
            boolean found = AppUpdate.checkFromButton();
            final JSONObject pack = EmissaryPack.state(c, true);
            if ("updateAvailable".equals(pack.optString("status"))) {
                found = true;
                final JSONObject latest = pack.optJSONObject("latest");
                final String version = latest == null ? "" : " " + latest.optString("version");
                bridge.activity().runOnUiThread(() -> android.widget.Toast.makeText(c,
                        "Updating Emissary" + version + ".", android.widget.Toast.LENGTH_LONG).show());
                new Thread(() -> {
                    try {
                        EmissaryPack.install(c, progress);
                    } catch (IOException | JSONException e) {
                        Log.w("LauncherGame", "EmissaryRecomp update from the update button: " + e.getMessage());
                    }
                }, "emissary-update").start();
            }
            return new JSONObject().put("updateAvailable", found);
        });
        bridge.handle("requiredLauncherUpdate", p -> new JSONObject().put("version", JSONObject.NULL));
        // Settings > Game > Brawl Disc Image (game_settings.tsx, install_settings_change_listeners.ts validateIsoFile).
        // A document the picker gave (showOpenDialog: content://) is imported, its progress the launcher's "Verifying";
        // then the setting names the extracted disc, which every later check finds at once. One that fails keeps the
        // disc there was, and says why.
        bridge.handle("checkValidIso", p -> {
            final String path = p.optString("path");
            if (path.equals(lastImported) && DiscImport.imported(c)) {  // the quick start saves what it checked
                setIsoPath(bridge, GameActivity.gameDir(c).getAbsolutePath());
                return new JSONObject().put("path", path).put("valid", "VALID");
            }
            if (!path.startsWith("content://")) {
                return new JSONObject().put("path", path).put("valid", DiscImport.imported(c) ? "VALID" : "INVALID");
            }
            synchronized (DiscImport.class) {
                final String previous = DiscImport.imported(c) ? GameActivity.gameDir(c).getAbsolutePath() : null;
                try {
                    DiscImport.run(c, android.net.Uri.parse(path), (title, revision, done, total, file) -> {
                        try {
                            bridge.emit("isoVerification_progress", new JSONObject()
                                    .put("path", path).put("current", done).put("total", total));
                        } catch (JSONException ignored) {
                        }
                    });
                    lastImported = path;
                    setIsoPath(bridge, GameActivity.gameDir(c).getAbsolutePath());
                    bridge.emit("emissary_state", EmissaryPack.state(c, false));  // "needs your disc" goes away at once
                    refreshStockIcons(bridge, c);
                    toast(bridge, "Brawl disc imported.");
                    return new JSONObject().put("path", path).put("valid", "VALID");
                } catch (Exception e) {  // (a picked document's permission is gone after a restart: SecurityException)
                    Log.w(LauncherActivity.TAG, "disc import", e);
                    toast(bridge, e.getMessage() != null ? e.getMessage() : "The disc could not be imported.");
                    setIsoPath(bridge, previous);
                    return new JSONObject().put("path", path).put("valid", "INVALID");
                }
            }
        });
        // The launcher's file pickers (PathInput): Android's, for Settings > Game's Brawl disc image only so far. The other
        // pickers want a file path the page can read, which a picked document is not.
        bridge.handle("showOpenDialog", p -> {
            if (!p.toString().contains("Brawl disc image")) throw new IOException("Not available on Android yet (showOpenDialog)");
            final android.net.Uri uri = bridge.activity().pickFile();
            final org.json.JSONArray paths = new org.json.JSONArray();
            if (uri != null) paths.put(uri.toString());
            return new JSONObject().put("canceled", uri == null).put("filePaths", paths);
        });
        bridge.handle("takeBrawlLinks", p -> new JSONObject().put("links", new JSONArray()));
        bridge.handle("listNetplayNetworks", p -> new JSONObject().put("networks", new JSONArray()));
        bridge.handle("getChatKey", p -> new JSONObject().put("chatKey", JSONObject.NULL));
        bridge.handle("setChatKey", p -> new JSONObject().put("chatKey", JSONObject.NULL));
        // Configure Dolphin: Dolphin's own main screen, where all its menus are (settings, controllers, graphics,
        // tools), as the desktop opens Dolphin's main window. A build without Dolphin has nothing to open.
        bridge.handle("configureDolphin", p -> {
            if (!DolphinEngine.available(c)) throw new IOException("This build of the app has no Dolphin to configure.");
            final Intent screen = DolphinEngine.configureIntent(c);
            configuring = true;
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(screen));
            return success();
        });

        // The Games page's controller menu > Configure (mods_configureControllers; the desktop opens Dolphin's
        // Controllers window): the controller found now set up with its buttons guessed, then Dolphin's settings for
        // it, to change any of them (DolphinControllersActivity, in Dolphin's process).
        bridge.handle("android:configureControllers", p -> {
            requireDolphin(c);
            configuring = true;
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(
                    new Intent().setClassName(c, DolphinEngine.CONTROLLERS_ACTIVITY)));
            return success();
        });

        // Settings > Dolphin's other buttons (dolphin/setup.ts on the desktop), for the Dolphin in this app.
        // Open Settings Folder: Dolphin's User data screen (where its folder is, open in the Files app).
        bridge.handle("openDolphinSettingsFolder", p -> {
            requireDolphin(c);
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(
                    new Intent().setClassName(c, DolphinEngine.USER_DATA_ACTIVITY)));
            return success();
        });
        // Soft reset: its cache (shaders, game list). Hard reset: also its settings, game settings and logs; not the
        // Online folder, which EmissaryRecomp shares here (the account, the launcher's files).
        bridge.handle("softResetDolphin", p -> {
            DolphinEngine.reset(c, false);
            return success();
        });
        bridge.handle("hardResetDolphin", p -> {
            DolphinEngine.reset(c, true);
            return success();
        });

        // --- the account's play key: the game's Online/user.json -------------------------------------------------
        bridge.handle("storePlayKeyFile", p -> {
            final File f = Online.userJson(c);
            //noinspection ResultOfMethodCallIgnored
            f.getParentFile().mkdirs();
            writeText(f, p.getJSONObject("key").toString(2));
            return success();
        });
        bridge.handle("checkPlayKeyExists", p -> {
            final File f = Online.userJson(c);
            boolean same = false;
            if (f.isFile()) {
                try {
                    same = new JSONObject(readText(f)).toString().equals(p.getJSONObject("key").toString());
                } catch (JSONException ignored) {
                }
            }
            return new JSONObject().put("exists", same);
        });
        bridge.handle("removePlayKeyFile", p -> {
            //noinspection ResultOfMethodCallIgnored
            Online.userJson(c).delete();
            return success();
        });

        // --- Play ------------------------------------------------------------------------------------------------
        bridge.handle("launchNetplayDolphin", p -> {
            requireReady(bridge);
            gameKind = "netplay";
            // Settings > Game > "Play Project+ with" (the desktop's playProjectPlusWith): Dolphin or EmissaryRecomp.
            if (playsWithDolphin(bridge)) {
                if (!DolphinEngine.available(c)) {
                    throw new IOException("This build of the app has no Dolphin: pick EmissaryRecomp in Settings > Game.");
                }
                DolphinEngine.prepare(c);
                final SkinsNative.Cards cards = SkinsNative.playCards(c);
                markStarted();
                closeChecks = 0;
                bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(DolphinEngine.playIntent(c)
                        .putExtra(DolphinEngine.EXTRA_CARD_LIST, cards.dolphin)
                        .putExtra(DolphinEngine.EXTRA_TEXTURES, cards.textures != null)));
                return new JSONObject().put("status", "started");
            }
            // Dolphin's process idle since Configure or its last game: its memory goes back before EmissaryRecomp's.
            if (DolphinEngine.available(c) && !DolphinEngine.gameRunning(c)) DolphinEngine.close(c);
            // A newer pack first (bug report #581: v0.7.16 crashed at start; v0.7.17 fixed it).
            EmissaryPack.ensureCurrent(c, progress);
            if (!EmissaryPack.available(c)) {
                throw new IOException("EmissaryRecomp isn't downloaded yet: get it in Settings > Add-ons, or pick Dolphin in "
                        + "Settings > Game.");
            }
            final SkinsNative.Cards cards = SkinsNative.playCards(c);
            markStarted();
            closeChecks = 0;
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(new Intent(c, GameActivity.class)
                    .putExtra(GameActivity.EXTRA_CARD_LIST, cards.recomp)
                    .putExtra(GameActivity.EXTRA_TEXTURES, cards.textures)));
            return new JSONObject().put("status", "started");
        });
        // Project+'s Netplay Launcher, which a mod of P+ without launcher files of its own boots (Cobalt): the page
        // identifies the mod's card by it (launcher/src/android/mods.ts, plus_family.ts identifyPlusFamilyCard).
        bridge.handle("android:modBoot", p -> {
            if (!DolphinEngine.netplayLauncher(c).isFile()) ProjectPlusDownload.launcherDols(Online.dolphinLaunchers(c));
            return DolphinEngine.netplayLauncher(c).getAbsolutePath();
        });
        // A built-in game that plays online in Project+'s flow (Cobalt X, REX, vBrawl; launcher/src/android/mods.ts, the
        // desktop's _launchPlusFamilyDolphin): its card with the online plugin, its boot file, on the netplay User folder
        // and Project+'s save. "Play Project+ with: EmissaryRecomp": the mod plays there too, on its card with its
        // folder's codes and its boot file's name for its build (Online.Mod); when EmissaryRecomp can't, Dolphin does.
        bridge.handle("android:playMod", p -> {
            final File card = LauncherFiles.inside(c, p.getString("card"));
            final File boot = LauncherFiles.inside(c, p.getString("boot"));
            final String name = p.optString("name", "The game");
            final String folder = p.optString("folder", "");
            if (!card.isFile() || !boot.isFile()) throw new IOException("The game's files are missing: download it again in Settings > Mod Versions.");
            if (!Online.hasNetplaySave(c)) {
                ProjectPlusSetup.start(bridge);
                throw new IOException("Downloading Project+ first: its progress is on the Play button. Play again when it's done.");
            }
            String fallback = null;
            if (!playsWithDolphin(bridge)) {
                if (!folder.matches("[A-Za-z0-9 ._+-]+")) {
                    fallback = "the launcher named no folder for its codes";
                } else {
                    // Dolphin's process idle since its last game: its memory goes back before EmissaryRecomp's.
                    if (DolphinEngine.available(c) && !DolphinEngine.gameRunning(c)) DolphinEngine.close(c);
                    EmissaryPack.ensureCurrent(c, progress);
                    if (!EmissaryPack.available(c)) {
                        fallback = "EmissaryRecomp isn't downloaded";
                    } else if (!EmissaryPack.playsMods(c)) {
                        fallback = "this EmissaryRecomp plays Project+'s card only (an update plays mods)";
                    } else {
                        if (!Online.signedIn(c)) throw new IOException("Sign in to play " + name + " online.");
                        gameKind = "netplay";
                        markStarted();
                        closeChecks = 0;
                        final Intent intent = new Intent(c, GameActivity.class)
                                .putExtra(GameActivity.EXTRA_MOD_CARD, card.getAbsolutePath())
                                .putExtra(GameActivity.EXTRA_MOD_BOOT, boot.getAbsolutePath())
                                .putExtra(GameActivity.EXTRA_MOD_FOLDER, folder)
                                .putExtra(GameActivity.EXTRA_MOD_NAME, name);
                        Log.i(LauncherActivity.TAG, "starting " + name + " in EmissaryRecomp: " + boot + " with " + card
                                + " (codes /" + folder + "/NETPLAY.GCT)");
                        bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(intent));
                        return new JSONObject().put("status", "started");
                    }
                }
            }
            if (!DolphinEngine.available(c)) {
                throw new IOException(fallback != null ? name + " can't play in EmissaryRecomp (" + fallback + "), and this build of the app has no Dolphin."
                        : "This build of the app has no Dolphin: pick EmissaryRecomp in Settings > Game.");
            }
            if (fallback != null) Log.w(LauncherActivity.TAG, name + " plays in Dolphin, not EmissaryRecomp: " + fallback);
            final JSONObject settings = p.optJSONObject("gameSettings");
            if (settings != null) {
                final String file = settings.getString("file");
                if (!file.matches("GameSettings/[A-Za-z0-9 ._+-]+\\.ini")) throw new IOException("not a game settings file: " + file);
                final File out = new File(Online.userDir(c), file);
                //noinspection ResultOfMethodCallIgnored
                out.getParentFile().mkdirs();
                java.nio.file.Files.write(out.toPath(), settings.getString("text").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            DolphinEngine.prepare(c);
            gameKind = "netplay";
            markStarted();
            closeChecks = 0;
            final Intent intent = DolphinEngine.playIntent(c)
                    .putExtra(DolphinEngine.EXTRA_BOOT, boot.getAbsolutePath())
                    .putExtra(DolphinEngine.EXTRA_CARD, card.getAbsolutePath());
            Log.i(LauncherActivity.TAG, "starting " + name + " in Dolphin: " + boot + " with " + card);
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(intent));
            return new JSONObject().put("status", "started");
        });
        // An Other Games room (launcher/src/android/rooms.ts, the desktop's ModsManager launch): the game's boot file
        // and card in Dolphin, with the room to open or join, which Dolphin's room code reads (PPR_MODS_ROOM). Its
        // process starts fresh, so it reads the room (it reads it once), and closes when the game ends.
        bridge.handle("android:playRoom", p -> {
            final File card = LauncherFiles.inside(c, p.getString("card"));
            final File boot = LauncherFiles.inside(c, p.getString("boot"));
            final String name = p.optString("name", "The game");
            final String room = p.getJSONObject("room").toString();
            if (!card.isFile() || !boot.isFile()) throw new IOException(name + "'s files are missing: download it again on the Games page.");
            if (!DolphinEngine.available(c)) throw new IOException("Rooms play in Dolphin, and this build of the app has none.");
            if (DolphinEngine.gameRunning(c)) throw new IOException("Dolphin is already open. Close it first.");
            if (!Online.signedIn(c)) throw new IOException("Sign in to play " + name + " in a room.");
            DolphinEngine.prepare(c);
            DolphinEngine.close(c);
            // The killed process gone first, so the room's screen starts a new one.
            for (int i = 0; i < 40 && DolphinEngine.processUp(c); i++) Thread.sleep(50);
            gameKind = "mods";
            ownDolphin = true;
            markStarted();
            closeChecks = 0;
            final Intent intent = DolphinEngine.playIntent(c)
                    .putExtra(DolphinEngine.EXTRA_BOOT, boot.getAbsolutePath())
                    .putExtra(DolphinEngine.EXTRA_CARD, card.getAbsolutePath())
                    .putExtra(DolphinEngine.EXTRA_ROOM, room);
            Log.i(LauncherActivity.TAG, "starting " + name + " in Dolphin for a room: " + boot + " with " + card);
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(intent));
            return success();
        });
        // Project Punch (launcher/src/android/project_punch.ts, the desktop's launchProjectPunchDolphin): Training-mode
        // tools on a card of its own, booted by P+'s Offline Launcher in Dolphin. Offline only.
        bridge.handle("android:playProjectPunch", p -> {
            final File card = LauncherFiles.inside(c, p.getString("card"));
            if (!card.isFile()) throw new IOException("Project Punch's SD card is missing: install it again in Settings > Add-ons.");
            if (!DolphinEngine.available(c)) throw new IOException("Project Punch plays in Dolphin, and this build of the app has none.");
            DolphinEngine.prepare(c);
            final File offline = new File(Online.dolphinLaunchers(c), "Project+ Offline Launcher.dol");
            if (!offline.isFile()) ProjectPlusDownload.launcherDols(Online.dolphinLaunchers(c));
            gameKind = "netplay";
            markStarted();
            closeChecks = 0;
            final Intent intent = DolphinEngine.playIntent(c)
                    .putExtra(DolphinEngine.EXTRA_BOOT, offline.getAbsolutePath())
                    .putExtra(DolphinEngine.EXTRA_CARD, card.getAbsolutePath());
            Log.i(LauncherActivity.TAG, "starting Project Punch: " + offline + " with " + card);
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(intent));
            return new JSONObject().put("success", true);
        });
        // A game the player added on the Games page (Brawl Online test build; OtherGames.java, other_games.ts), offline:
        // its disc image booted in Dolphin as it is, no card or launcher of Brawl Online's.
        bridge.handle("android:playDisc", p -> {
            final String uri = p.getString("uri");
            final String name = p.optString("name", "The game");
            if (!uri.startsWith("content://")) throw new IOException("Add " + name + " again on the Games page.");
            if (!DolphinEngine.available(c)) throw new IOException(name + " plays in Dolphin, and this build of the app has none.");
            if (DolphinEngine.gameRunning(c)) throw new IOException("Dolphin is already open. Close it first.");
            final String why = OtherGames.unplayable(c, android.net.Uri.parse(uri));
            if (why != null) throw new IOException(name + ": " + why);
            DolphinEngine.prepare(c);
            gameKind = "netplay";
            markStarted();
            closeChecks = 0;
            final Intent intent = DolphinEngine.playIntent(c).putExtra(DolphinEngine.EXTRA_GAME, uri);
            Log.i(LauncherActivity.TAG, "starting " + name + " offline in Dolphin: " + uri);
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(intent));
            return success();
        });
        // A playback (launcher/src/android/game.ts): the game plays what the comm file says (BRAWL_ONLINE_REPLAY_COMM).
        // In the engine Settings > Game > "Play Project+ with" names, as the desktop's launchPlaybackDolphin.
        bridge.handle("android:playback", p -> {
            final File comm = new File(p.getString("comm")).getCanonicalFile();
            if (!comm.getPath().startsWith(c.getFilesDir().getCanonicalPath() + File.separator)) {
                throw new SecurityException("the comm file is outside the app's files");
            }
            // A render (highlights saved as a video: the comm file's `render` mode) is Dolphin's: its ClipRecorder writes
            // the MP4 (ClipEncoderAndroid.cpp); EmissaryRecomp renders none.
            final boolean render = p.optBoolean("dolphin", false);
            if (render && !DolphinEngine.available(c)) {
                throw new IOException("Saving a video needs the Dolphin engine, which isn't on this phone.");
            }
            if ((render || playsWithDolphin(bridge)) && DolphinEngine.available(c)) {
                if (!Online.hasOnlineCard(c)) throw new IOException("Project+ is not set up on this phone yet.");
                DolphinEngine.prepare(c);
                // A new Dolphin process: the comm file is read once, before boot, and kept for the process's life.
                DolphinEngine.close(c);
                for (int i = 0; i < 40 && DolphinEngine.processUp(c); i++) Thread.sleep(50);
                gameKind = "playback";
                ownDolphin = true;
                markStarted();
                closeChecks = 0;
                final Intent intent = DolphinEngine.playIntent(c).putExtra(DolphinEngine.EXTRA_REPLAY_COMM, comm.getPath());
                Log.i(LauncherActivity.TAG, "starting a playback in Dolphin: " + comm);
                bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(intent));
                if (render) closeAfterRender(c, comm);
                return success();
            }
            EmissaryPack.ensureCurrent(c, progress);
            if (!EmissaryPack.available(c)) {
                throw new IOException("Replays play in EmissaryRecomp, which isn't downloaded yet: get it in Settings > Add-ons, or pick Dolphin "
                        + "in Settings > Game.");
            }
            markStarted();
            closeChecks = 0;
            gameKind = "playback";
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(
                    new Intent(c, GameActivity.class).putExtra(GameActivity.EXTRA_REPLAY_COMM, comm.getPath())));
            return success();
        });
        bridge.handle("android:closeGame", p -> {
            closeGame(c);
            return success();
        });
        // The launcher is behind the game while it runs, so nothing reaches a running one.
        bridge.handle("joinRoomInGame", p -> new JSONObject().put("outcome", "not-running"));
        bridge.handle("closeNetplayIfIdle", p -> new JSONObject().put("closed", false));

        // --- logs and bug reports (main.ts sends the report itself) ------------------------------------------------
        bridge.handle("android:systemInfo", p -> new JSONObject()
                .put("appVersion", versionName(c))
                .put("platform", platform()));
        bridge.handle("android:logsZip", p -> new JSONObject()
                .put("zipBase64", Base64.encodeToString(logsZip(c), Base64.NO_WRAP)));
        // The phone's Downloads folder (Download/Brawl Online), where a file app finds it: the app's own folder
        // (Android/data) is hidden from them since Android 11. Then Android's share menu, to send it on at once.
        bridge.handle("downloadLogs", p -> {
            final String name = "brawl-online-logs-"
                    + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".zip";
            final byte[] zip = logsZip(c);
            final ContentResolver resolver = c.getContentResolver();
            final ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Brawl Online");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            final Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("Android didn't let the app save to Downloads.");
            }
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    throw new IOException("Android didn't let the app save to Downloads.");
                }
                out.write(zip);
            } catch (IOException e) {
                resolver.delete(uri, null, null);
                throw e;
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            try {
                final Intent send = new Intent(Intent.ACTION_SEND)
                        .setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                c.startActivity(Intent.createChooser(send, "Send the logs")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (RuntimeException e) {
                Log.w("LauncherGame", "downloadLogs: no share menu", e);
            }
            return new JSONObject().put("path", "Downloads/Brawl Online/" + name);
        });

        // --- desktop-only features: answered as "not here" so their screens stay quiet ----------------------------
        // Video renders (the desktop's render Dolphin) and Other Games (Dolphin's Brawl Mods rooms).
        bridge.handle("getRenderJobs", p -> new JSONObject().put("jobs", new JSONArray()));
        // No render jobs run here, so there is none to cancel.
        bridge.handle("cancelRender", p -> success());
        bridge.handle("runNetworkDiagnostics", p -> NetworkDiagnostics.run(c));
        // main/util.ts clearTempFolder: the launcher's temp folder (a playback's comm files: kept while it plays).
        bridge.handle("clearTempFolder", p -> {
            final File temp = new File(c.getFilesDir(), "launcher/temp");
            if (!gameRunning(c)) {
                Online.deleteRecursively(temp);
                //noinspection ResultOfMethodCallIgnored
                temp.mkdirs();
            }
            return success();
        });
        bridge.handle("mods_getState", p -> new JSONObject()
                .put("builds", new JSONArray()).put("running", false).put("status", JSONObject.NULL)
                .put("lastError", JSONObject.NULL).put("controller", "gc")
                .put("controllers", new JSONObject().put("gc", new JSONArray()).put("wiimote", new JSONArray()))
                .put("hashing", new JSONObject()));
        bridge.handle("mods_refreshControllers", p -> success());
        bridge.handle("discord_setActivity", p -> success());
        bridge.handle("discord_gameState", p -> success());
        bridge.handle("projectPunch_getState", p -> new JSONObject()
                .put("folder", "").put("cardPath", "").put("installed", JSONObject.NULL)
                .put("latest", JSONObject.NULL).put("latestError", "Project Punch is not on Android yet.")
                .put("needsCard", true).put("upToDate", false).put("downloadBytes", 0)
                .put("job", JSONObject.NULL).put("running", false).put("error", JSONObject.NULL));

    }

    /** What Play needs first, said to the player: the disc, and Project+ (whose download it starts). */
    static void requireReady(LauncherBridge bridge) throws Exception {
        final Context c = bridge.context();
        // Without Brawl Online's card (a new phone) the game would only play offline: the launcher downloads it.
        if (!DiscImport.imported(c)) throw new IOException("Import your Brawl disc first: Settings > Game > Brawl Disc Image.");
        if (!ProjectPlusSetup.ready(c)) {
            ProjectPlusSetup.start(bridge);
            throw new IOException("Downloading Project+ first (" + (ProjectPlusDownload.DOWNLOAD_BYTES >> 20)
                    + " MB): its progress is on the Play button. Play again when it's done.");
        }
    }

    /**
     * A game of the desktop's backend (DesktopBackend.startGame), each in a process of its own, as on the desktop: the
     * backend writes the settings just before, and an idle Dolphin has read its own already (or is in EmissaryRecomp's way).
     */
    static void start(LauncherBridge bridge, Intent intent) throws InterruptedException {
        final Context c = bridge.context();
        DolphinEngine.close(c);
        for (int i = 0; i < 40 && DolphinEngine.processUp(c); i++) Thread.sleep(50);
        ownDolphin = true;
        gameKind = "netplay";
        markStarted();
        closeChecks = 0;
        final long started = gameStartedAt;
        bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(intent));
        // The backend waits for the game's end, also for one that ends with the launcher behind or beside it.
        final Thread watch = new Thread(() -> {
            try {
                boolean seen = false;
                for (int gone = 0; gone < 3 && gameStarted && gameStartedAt == started; ) {
                    Thread.sleep(1000);
                    if (gameRunning(c)) {
                        seen = true;
                        gone = 0;
                    } else if (seen || !DolphinEngine.processUp(c) && System.currentTimeMillis() - started > 60_000) {
                        gone++;
                    }
                }
                if (gameStartedAt == started) closed(bridge);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "game-watch");
        watch.setDaemon(true);
        watch.start();
    }

    /** The launcher came back: after Play, the game closed (the desktop's netplay Dolphin CLOSED event). */
    static void onLauncherShown(LauncherBridge bridge) {
        if (configuring) {
            // The desktop's Dolphin closing after Configure (its CLOSED event): the settings page's buttons again.
            configuring = false;
            try {
                bridge.emit("dolphin_dolphinEvent", new JSONObject().put("type", "CLOSED")
                        .put("dolphinType", "netplay").put("exitCode", 0));
            } catch (JSONException ignored) {
            }
        }
        if (!gameStarted) return;
        if (gameRunning(bridge.context())) {
            // A game screen that just closed is destroyed only after this one resumed (its process, its marker go
            // a moment later): look again for a few seconds before taking it for still running.
            if (closeChecks < 10) {
                closeChecks++;
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> onLauncherShown(bridge), 500);
            }
            return;
        }
        closed(bridge);
    }

    /** The game is over: told to who started it, once. */
    private static synchronized void closed(LauncherBridge bridge) {
        if (!gameStarted) return;
        closeChecks = 0;
        gameStarted = false;
        // A room's Dolphin closes with its game, as the desktop's does: the next game reads its own room afresh.
        if (ownDolphin) {
            ownDolphin = false;
            DolphinEngine.close(bridge.context());
        }
        final int exitCode = CrashRecords.gameCrash(bridge.context(), gameStartedAt);
        if (DesktopBackend.gameEnded(exitCode)) return;
        try {
            final JSONObject event = new JSONObject();
            event.put("type", "CLOSED");
            event.put("dolphinType", gameKind);
            if (gameKind.equals("playback")) event.put("instanceId", "playback");
            // A game process that crashed or stopped responding (Android's record of it, CrashRecords.gameCrash) closes
            // with an exit code, as a crashed desktop Dolphin does, so the launcher says so and points to Download
            // logs (which has the crash record): handle_dolphin_exit_code.ts, ANDROID_GAME_CRASHED / _NOT_RESPONDING.
            event.put("exitCode", exitCode);
            bridge.emit("dolphin_dolphinEvent", event);
        } catch (JSONException ignored) {
        }
    }

    /** The launcher's isoPath setting, as the page's updateSettings sets it (LauncherEndpoints), and told to the page. */
    private static void setIsoPath(LauncherBridge bridge, String path) throws Exception {
        final org.json.JSONArray updates = new org.json.JSONArray()
                .put(new JSONObject().put("key", "isoPath").put("value", path == null ? JSONObject.NULL : path));
        bridge.settings.update(updates);
        if (DesktopBackend.on(bridge.context())) return;  // (which tells the page itself)
        bridge.emit("settings_settingChanged", new JSONObject().put("updates", updates));
    }

    private static void toast(LauncherBridge bridge, String text) {
        bridge.activity().runOnUiThread(() ->
                android.widget.Toast.makeText(bridge.activity(), text, android.widget.Toast.LENGTH_LONG).show());
    }

    private static void requireDolphin(Context c) throws IOException {
        if (!DolphinEngine.available(c)) throw new IOException("This build of the app has no Dolphin.");
        PreviewEngine.close();
    }

    /** Its download's progress to the page. */
    static void tellEmissary(LauncherBridge bridge) {
        try {
            bridge.emit("emissary_state", EmissaryPack.state(bridge.context(), false));
        } catch (JSONException ignored) {
        }
    }

    /** EmissaryRecomp's game process (":game") is up. */
    static boolean emissaryRunning(Context c) {
        final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null || am.getRunningAppProcesses() == null) return false;
        for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
            if (info.processName.endsWith(":game")) return true;
        }
        return false;
    }

    static String appVersionName(Context c) {
        return versionName(c);
    }

    /**
     * The launcher's "Play Project+ with" is Dolphin: the default (src/android/default_settings.ts), as Dolphin is in the
     * app and EmissaryRecomp is the add-on it downloads; EmissaryRecomp only when the player picked it.
     */
    static boolean playsWithDolphin(LauncherBridge bridge) {
        // EmissaryRecomp picked but not downloaded (removed since): Dolphin, as the desktop falls back to it.
        return !"emissary".equals(bridge.settings.value("playProjectPlusWith"))
                || !EmissaryPack.available(bridge.activity());
    }

    /** Ends the game's process (Close after spectating, a playback stopped from the launcher). */
    static void closeAfterRender(Context c, File comm) {
        final Thread watch = new Thread(() -> closeRenderWhenEnded(c, comm), "render-watch");
        watch.setDaemon(true);
        watch.start();
    }

    /**
     * A render's Dolphin (highlights saved as a video) closed once its video is written: its status file says the
     * command in its comm file ended and no new one came for a few seconds. On the desktop the render Dolphin is hidden;
     * here it is in front, and went on playing the rest of the replay until the player closed it, while the launcher
     * behind it could not see the render end (bug report #756). render_queue.ts takes a render that ended as done.
     */
    private static void closeRenderWhenEnded(Context c, File comm) {
        final File status = new File(comm.getPath() + ".status.json");
        final long start = System.currentTimeMillis();
        boolean seenUp = false;
        String endedCommand = null;
        long endedAt = 0;
        try {
            while (System.currentTimeMillis() - start < 4L * 60 * 60 * 1000) {
                Thread.sleep(500);
                final boolean up = DolphinEngine.processUp(c);
                if (up) seenUp = true;
                // Closed by the player, or never started: nothing to watch.
                if (!up && (seenUp || System.currentTimeMillis() - start > 60_000)) return;
                final String command;
                final JSONObject state;
                try {
                    final JSONObject wanted = new JSONObject(readText(comm));
                    if (!"render".equals(wanted.optString("mode"))) return;
                    command = wanted.optString("commandId", "");
                    state = status.isFile() ? new JSONObject(readText(status)) : null;
                } catch (IOException | JSONException e) {
                    continue; // mid-write
                }
                final boolean ended = state != null && "ended".equals(state.optString("state"))
                        && command.equals(state.optString("commandId"));
                if (!ended) {
                    endedCommand = null;
                    continue;
                }
                if (!command.equals(endedCommand)) {
                    endedCommand = command;
                    endedAt = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - endedAt >= 3000) {
                    Log.i(LauncherActivity.TAG, "render ended (" + command + "): closing its Dolphin");
                    DolphinEngine.close(c);
                    return;
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    static void closeGame(Context c) {
        if (DolphinEngine.gameRunning(c)) DolphinEngine.close(c);
        final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null || am.getRunningAppProcesses() == null) return;
        for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
            if (info.processName.endsWith(":game")) android.os.Process.killProcess(info.pid);
        }
    }

    static boolean gameRunning(Context c) {
        // One look at the app's processes (a call into Android's system server) for both games: the page asks this
        // every few seconds while a game runs, and it took up to three looks before.
        final java.util.List<ActivityManager.RunningAppProcessInfo> procs = runningProcesses(c);
        boolean dolphin = false;
        for (ActivityManager.RunningAppProcessInfo info : procs) {
            if (info.processName.endsWith(":game")) return true;
            dolphin |= info.processName.endsWith(":dolphin");
        }
        return dolphin && DolphinEngine.markerThere(c);
    }

    /** The app's process whose name ends with `suffix` is up. */
    static boolean processUp(Context c, String suffix) {
        for (ActivityManager.RunningAppProcessInfo info : runningProcesses(c)) {
            if (info.processName.endsWith(suffix)) return true;
        }
        return false;
    }

    private static java.util.List<ActivityManager.RunningAppProcessInfo> runningProcesses(Context c) {
        final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        final java.util.List<ActivityManager.RunningAppProcessInfo> procs = am == null ? null : am.getRunningAppProcesses();
        return procs != null ? procs : java.util.Collections.emptyList();
    }

    /** dolphin/emissary/types.ts EmissaryState: the game is this app, installed with it. */
    private static JSONObject emissaryState(Context c) throws JSONException {
        final boolean disc = new File(GameActivity.gameDir(c), "sys/main.dol").isFile();
        final JSONObject installed = new JSONObject()
                .put("version", versionName(c))
                .put("programBytes", 0)
                .put("installedAt", "")
                .put("playsOnline", Online.hasOnlineCard(c))
                .put("brawlOnline", JSONObject.NULL);
        return new JSONObject()
                .put("status", gameRunning(c) ? "running" : disc ? "ready" : "needsDisc")
                .put("folder", GameActivity.dataDir(c).getAbsolutePath())
                .put("supported", true)
                .put("installed", installed)
                .put("gameFiles", disc ? new JSONObject().put("bytes", 0) : JSONObject.NULL)
                .put("gameFilesCurrent", disc)
                .put("discReady", disc)
                .put("latest", JSONObject.NULL)
                .put("latestError", JSONObject.NULL)
                .put("upToDate", true)
                .put("downloadBytes", 0)
                .put("diskBytes", 0)
                .put("staged", JSONObject.NULL)
                .put("job", JSONObject.NULL)
                .put("running", gameRunning(c))
                .put("error", JSONObject.NULL);
    }

    static String platform() {
        return "Android " + Build.VERSION.RELEASE + " (" + Build.MANUFACTURER + " " + Build.MODEL + ", " + chip() + ") arm64";
    }

    /** The phone's processor, which only Android 12 and newer name as it is sold. */
    static String chip() {
        return Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE;
    }

    static String versionName(Context c) {
        try {
            final PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return info.versionName != null ? info.versionName : "android";
        } catch (Exception e) {
            return "android";
        }
    }

    // --- the logs zip -------------------------------------------------------------------------------------------

    private static final int MAX_FILE_BYTES = 8 << 20;

    /**
     * What a desktop report carries, from the phone (main/logs_archive.ts): system.txt, the core's logs
     * (User/Logs), its config with the account's secrets left out, the app's logcat.
     */
    static byte[] logsZip(Context c) throws IOException {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            add(zip, "system.txt", systemText(c).getBytes(StandardCharsets.UTF_8));
            final File logs = new File(Online.userDir(c), "Logs");
            final File[] files = logs.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile()) add(zip, "emissary-recomp/Logs/" + f.getName(), tail(f));
                }
            }
            // The runtime's own logs (runtime main.cpp: the data folder's Logs, a folder per run): the newest two runs,
            // with the fps log's `pacing:` lines that logcat's last 4000 lines lose over a long match.
            final File[] runs = new File(GameActivity.dataDir(c), "Logs").listFiles();
            if (runs != null) {
                java.util.Arrays.sort(runs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (int i = 0; i < Math.min(2, runs.length); i++) {
                    final File[] inRun = runs[i].isDirectory() ? runs[i].listFiles() : new File[] {runs[i]};
                    if (inRun == null) continue;
                    for (File f : inRun) {
                        if (f.isFile()) add(zip, "emissary-recomp/RuntimeLogs/" + runs[i].getName()
                                + (runs[i].isDirectory() ? "/" + f.getName() : ""), tail(f));
                    }
                }
            }
            // The launcher's endpoints with no handler here (LauncherBridge.unhandled), each with the number of runs
            // that asked for it: the screens that don't work on Android yet.
            final File unhandled = new File(c.getFilesDir(), "launcher-unhandled.txt");
            if (unhandled.isFile()) add(zip, "launcher-unhandled.txt", unhandledSummary(readText(unhandled)).getBytes(StandardCharsets.UTF_8));
            final File ini = new File(Online.userDir(c), "Config/Dolphin.ini");
            if (ini.isFile()) add(zip, "emissary-recomp/Config/Dolphin.ini", redactIni(readText(ini)).getBytes(StandardCharsets.UTF_8));
            // Dolphin's graphics settings (Compile Shaders Before Starting, the shader mode): a slow boot or a stutter.
            final File gfx = new File(Online.userDir(c), "Config/GFX.ini");
            final File preview = new File(PreviewEngine.userDir(c), "Logs/dolphin.log");
            if (preview.isFile()) add(zip, "preview/dolphin.log", tail(preview));
            if (gfx.isFile()) add(zip, "emissary-recomp/Config/GFX.ini", redactIni(readText(gfx)).getBytes(StandardCharsets.UTF_8));
            final File config = new File(GameActivity.dataDir(c), "Config.toml");
            if (config.isFile()) add(zip, "emissary-recomp/Config.toml", tail(config));
            add(zip, "logcat.txt", phoneLog(c));
        }
        return bytes.toByteArray();
    }

    /**
     * Android's records of how the app's processes ended, after the logcat: a crash's own report (a native crash's
     * tombstone, an ANR's stacks) stays there after logcat's ring buffer has moved on (CrashRecords).
     */
    static byte[] phoneLog(Context c) throws IOException {
        final ByteArrayOutputStream log = new ByteArrayOutputStream();
        log.write(logcat());
        log.write(CrashRecords.text(c).getBytes(StandardCharsets.UTF_8));
        return log.toByteArray();
    }

    /** launcher-unhandled.txt's lines counted: "name  runs", most asked first. */
    static String unhandledSummary(String text) {
        final java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        for (String line : text.split("\n")) {
            final String name = line.trim();
            if (!name.isEmpty()) counts.merge(name, 1, Integer::sum);
        }
        final java.util.List<java.util.Map.Entry<String, Integer>> rows = new java.util.ArrayList<>(counts.entrySet());
        rows.sort((a, b) -> !a.getValue().equals(b.getValue()) ? Integer.compare(b.getValue(), a.getValue()) : a.getKey().compareTo(b.getKey()));
        final StringBuilder out = new StringBuilder("Launcher endpoints with no handler on Android (runs that asked for it):\n");
        for (java.util.Map.Entry<String, Integer> row : rows) out.append(row.getKey()).append("  ").append(row.getValue()).append('\n');
        return out.toString();
    }

    private static String systemText(Context c) {
        final ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) am.getMemoryInfo(mem);
        return "App: " + versionName(c) + "\n"
                + "Platform: " + platform() + "\n"
                + "Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")\n"
                // Build.SOC_* are API 31's: on Android 11 reading them throws NoSuchFieldError.
                + "Hardware: " + Build.HARDWARE + (Build.VERSION.SDK_INT >= 31 ? " / " + Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL : "") + "\n"
                + "Android: " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")\n"
                + "Memory: " + (mem.totalMem >> 20) + " MB total, " + (mem.availMem >> 20) + " MB available\n"
                + "Online card: " + Online.hasOnlineCard(c) + "\n"
                + "Signed in: " + Online.signedIn(c) + "\n";
    }

    /** Dolphin.ini without anything secret-looking (keys, tokens, passwords). */
    static String redactIni(String text) {
        final StringBuilder out = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            final String key = line.contains("=") ? line.substring(0, line.indexOf('=')).trim().toLowerCase(Locale.US) : "";
            if (key.contains("key") || key.contains("token") || key.contains("password") || key.contains("secret")) {
                out.append(line, 0, line.indexOf('=') + 1).append(" <redacted>");
            } else {
                out.append(line);
            }
            out.append('\n');
        }
        return out.toString();
    }

    private static byte[] logcat() {
        try {
            final Process proc = new ProcessBuilder("logcat", "-d", "-t", "4000").redirectErrorStream(true).start();
            try (InputStream in = proc.getInputStream()) {
                return readAll(in, MAX_FILE_BYTES);
            }
        } catch (IOException e) {
            return ("logcat failed: " + e).getBytes(StandardCharsets.UTF_8);
        }
    }

    private static byte[] tail(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            final long skip = f.length() - MAX_FILE_BYTES;
            if (skip > 0) //noinspection ResultOfMethodCallIgnored
                in.skip(skip);
            return readAll(in, MAX_FILE_BYTES);
        }
    }

    private static byte[] readAll(InputStream in, int limit) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[16384];
        for (int n; (n = in.read(buf)) > 0 && out.size() < limit; ) out.write(buf, 0, n);
        return out.toByteArray();
    }

    private static void add(ZipOutputStream zip, String name, byte[] data) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data);
        zip.closeEntry();
    }

    private static JSONObject success() throws JSONException {
        return new JSONObject().put("success", true);
    }

    static String readText(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    static void writeText(File f, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
