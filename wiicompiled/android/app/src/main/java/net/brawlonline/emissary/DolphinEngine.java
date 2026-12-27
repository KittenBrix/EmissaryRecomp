package net.brawlonline.emissary;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import java.io.File;
import java.io.IOException;

/**
 * Brawl Online's Dolphin, built into this app with tools/android/build.ps1 -Dolphin (the dolphin-host module, around
 * brawlonline.net's dolphin/Source/Android/app as a library). It runs in its own process (":dolphin"), with the
 * launcher's User folder as its own ({@link Online#userDir}), as the desktop launcher starts its Dolphin with -u: the
 * account, the [Online] settings the launcher writes, join-room.json and game-status.json are the same files.
 *
 * The launcher's "Play Project+ with" picks it or EmissaryRecomp ({@link LauncherGame}); its Settings > Dolphin's
 * "Configure Dolphin" opens Dolphin's own main screen, where every one of Dolphin's menus is, as the desktop opens
 * Dolphin's main window.
 */
final class DolphinEngine {
    private DolphinEngine() {}

    /** dolphin-host's Play screen: sets the game's settings in Dolphin's process, then boots Project+'s launcher. */
    static final String PLAY_ACTIVITY = "net.brawlonline.emissary.dolphin.DolphinPlayActivity";
    /** dolphin-host's controller setup: the controller found set up, then Dolphin's settings for it. */
    static final String CONTROLLERS_ACTIVITY = "net.brawlonline.emissary.dolphin.DolphinControllersActivity";
    /** Dolphin's main screen (its settings, tools and game list). */
    static final String MAIN_ACTIVITY = "org.dolphinemu.dolphinemu.ui.main.MainActivity";
    /** Dolphin's User data screen (its folder, import and export). */
    static final String USER_DATA_ACTIVITY = "org.dolphinemu.dolphinemu.activities.UserDataActivity";
    static final String EXTRA_BOOT = "net.brawlonline.emissary.dolphin.BOOT";
    static final String EXTRA_DISC = "net.brawlonline.emissary.dolphin.DISC";
    static final String EXTRA_CARD = "net.brawlonline.emissary.dolphin.CARD";
    /** What goes on the card with the player's skins ([Core] WiiSDCardList, SkinsNative.playCards); without: nothing. */
    static final String EXTRA_CARD_LIST = "net.brawlonline.emissary.dolphin.CARD_LIST";
    /** Whether a texture pack is on (GFX [Settings] HiresTextures, for that game); without: as the player set it. */
    static final String EXTRA_TEXTURES = "net.brawlonline.emissary.dolphin.TEXTURES";
    /** A disc image to boot as it is (a game added on the Games page: android:playDisc). */
    static final String EXTRA_GAME = "net.brawlonline.emissary.dolphin.GAME";
    /** An Other Games room to open or join (PPR_MODS_ROOM's JSON, the desktop's --mods-room). */
    static final String EXTRA_ROOM = "net.brawlonline.emissary.dolphin.ROOM";
    /** Settings for this game alone, as JSON {"File.Section.Key": "value"} (the desktop's -C). */
    static final String EXTRA_CONFIG = "net.brawlonline.emissary.dolphin.CONFIG";
    static final String EXTRA_REPLAY_COMM = "net.brawlonline.emissary.dolphin.REPLAY_COMM";
    /** dolphin-host keeps this file while a game it started runs (DolphinPlayActivity, BrawlOnlineApplication). */
    static final String RUNNING_MARKER = "dolphin-game-running";

    /** Whether this build has Dolphin in it. */
    static boolean available(Context c) {
        try {
            c.getPackageManager().getActivityInfo(new ComponentName(c, PLAY_ACTIVITY), 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    /** Project+'s netplay launcher, which boots the disc Dolphin's DefaultISO names, as the desktop's Play does. */
    static File netplayLauncher(Context c) {
        return new File(Online.dolphinLaunchers(c), "Project+ Netplay Launcher.dol");
    }

    /**
     * What Dolphin needs beyond EmissaryRecomp's setup: the disc's partition files (an import from before this app
     * had Dolphin did not keep them), NetplaySave in the User folder (Dolphin reads it there) and Project+'s
     * launcher (fetched from P+'s release when missing). Throws with what the player has to do.
     */
    static void prepare(Context c) throws IOException {
        final File game = GameActivity.gameDir(c);
        if (!new File(game, "tmd.bin").isFile() || !new File(game, "ticket.bin").isFile()) {
            throw new IOException("Dolphin plays the disc this app imported, and needs its ticket and TMD, which an "
                    + "import before this version didn't keep: import the disc again in Settings > Game.");
        }
        final File save = new File(Online.userDir(c), "NetplaySave");
        if (!save.isDirectory() && Online.hasNetplaySave(c)) Online.copyTree(Online.netplaySave(c), save);
        // Dolphin's Wii storage without a Project+ save: the template's, as a desktop install has one, so the game
        // doesn't open on "Create save file for Project+?".
        final File brawlSave = new File(Online.userDir(c), "Wii/title/00010000/52534245");
        final File template = new File(Online.netplaySave(c), "title/00010000/52534245");
        if (!new File(brawlSave, "data").isDirectory() && template.isDirectory()) Online.copyTree(template, brawlSave);
        if (!netplayLauncher(c).isFile()) ProjectPlusDownload.launcherDols(Online.dolphinLaunchers(c));
    }

    /**
     * Before any of Dolphin's screens: its usage-statistics question answered (no), as the desktop's Brawl Online
     * Dolphin never asks (built without analytics), unless the player has answered it. User/Config/Dolphin.ini,
     * which the launcher shares ([Online]).
     */
    static void answerAnalytics(Context c) {
        final File ini = new File(Online.userDir(c), "Config/Dolphin.ini");
        try {
            String text = ini.isFile() ? new String(java.nio.file.Files.readAllBytes(ini.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8) : "";
            if (text.matches("(?s).*\\[Analytics\\][^\\[]*PermissionAsked\\s*=.*")) return;
            final String keys = "PermissionAsked = True\nEnabled = False\n";
            text = text.contains("[Analytics]")
                    ? text.replaceFirst("\\[Analytics\\]\\r?\\n", "[Analytics]\n" + keys)
                    : text + (text.isEmpty() || text.endsWith("\n") ? "" : "\n") + "[Analytics]\n" + keys;
            //noinspection ResultOfMethodCallIgnored
            ini.getParentFile().mkdirs();
            java.nio.file.Files.write(ini.toPath(), text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            android.util.Log.w("BrawlOnlineDolphin", "Dolphin.ini [Analytics]", e);
        }
    }

    static Intent playIntent(Context c) {
        answerAnalytics(c);
        return new Intent().setClassName(c, PLAY_ACTIVITY)
                .putExtra(EXTRA_BOOT, netplayLauncher(c).getAbsolutePath())
                .putExtra(EXTRA_DISC, new File(GameActivity.gameDir(c), "sys/main.dol").getAbsolutePath())
                .putExtra(EXTRA_CARD, Online.card(c).getAbsolutePath());
    }

    static Intent configureIntent(Context c) {
        PreviewEngine.close();
        answerAnalytics(c);
        return new Intent().setClassName(c, MAIN_ACTIVITY);
    }

    /** A game Dolphin started for the launcher is running (its process is up and the marker is there). */
    static boolean gameRunning(Context c) {
        return markerThere(c) && processUp(c);
    }

    /** The marker a game Dolphin started for the launcher leaves while it runs. */
    static boolean markerThere(Context c) {
        return new File(c.getFilesDir(), RUNNING_MARKER).isFile();
    }

    static boolean processUp(Context c) {
        return LauncherGame.processUp(c, ":dolphin");
    }

    /**
     * Settings > Dolphin's resets (the desktop's reinstallDolphin: clearCache, and with `hard` resetUserFolder),
     * with Dolphin's process ended first so it doesn't write its settings back. Not while a game runs.
     */
    static void reset(Context c, boolean hard) throws IOException {
        if (!available(c)) throw new IOException("This build of the app has no Dolphin.");
        if (gameRunning(c)) throw new IOException("Close the game first.");
        close(c);
        final File user = Online.userDir(c);
        final String[] names = hard ? new String[] {"Cache", "Config", "GameSettings", "Logs"} : new String[] {"Cache"};
        for (String name : names) Online.deleteRecursively(new File(user, name));
        PreviewEngine.close();
        Online.deleteRecursively(PreviewEngine.userDir(c));
    }

    /** Ends Dolphin's process (the launcher's Close, as for EmissaryRecomp's). */
    static void close(Context c) {
        final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null || am.getRunningAppProcesses() == null) return;
        for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
            if (info.processName.endsWith(":dolphin")) android.os.Process.killProcess(info.pid);
        }
        //noinspection ResultOfMethodCallIgnored
        new File(c.getFilesDir(), RUNNING_MARKER).delete();
    }
}
