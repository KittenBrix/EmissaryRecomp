package net.brawlonline.emissary;

import android.content.Context;
import android.content.SharedPreferences;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Brawl Online on Android: what the desktop launcher does before it starts EmissaryRecomp for Play
 * (brawlonline.net launcher/src/dolphin/emissary/launch.ts, docs/design/brawl-recompiled.md §8.2),
 * done by the app itself, since there is no launcher on a phone.
 *
 * <ul>
 * <li>The online SD card: P+'s card with Brawl Online's game plugin on it (the launcher's
 * <code>netplay/pponline-sd/sd.raw</code>, which has <code>/Project+/pf/plugins/PPOnline.rel</code>),
 * imported as files/sd.raw and opened read-only (BRAWL_SD_VOLATILE_WRITES=1, as Dolphin's
 * WiiSDCardAllowWrites=False).</li>
 * <li>Its netplay codeset, <code>/Project+/NETPLAY.GCT</code> + <code>gc.txt</code>, as files/Codes: the
 * runtime installs codes itself; offline, P+'s own <code>RSBE01.GCT</code> goes there instead.</li>
 * <li>The Brawl save template (P+'s <code>Sys/NetplaySave</code>, the launcher's
 * <code>netplay/User/NetplaySave</code>) copied fresh into files/NAND at each online start: unlocks and rules
 * are part of the match setup both players' games compare. The player's own offline saves are moved
 * aside (files/NAND.offline) meanwhile and back for an offline start.</li>
 * <li>The core's User folder, files/User (BRAWL_ONLINE_CORE): Config/Dolphin.ini's [Online] settings,
 * Online/user.json (the account: uid, playKey, connect code), Logs/, the replays. The account comes from
 * signing in here ({@link #signIn}) or from the PC's launcher (tools/android/online.ps1).</li>
 * </ul>
 *
 * The version the servers hold the game to is the core's (brawl_online.lock's appVersion, built in), sent
 * with platform "android"; signing in needs no version.
 */
final class Online {
    private static final String TAG = "Emissary";
    static final String NETPLAY_CODESET = "/Project+/NETPLAY.GCT";
    static final String GECKO_CONFIG = "/Project+/gc.txt";
    static final String OFFLINE_CODESET = "/Project+/RSBE01.GCT";
    static final String PLUGIN = "/Project+/pf/plugins/PPOnline.rel";
    static final String DEFAULT_ACCOUNTS_URL = "https://brawlonline.net";
    private static final String PREFS = "online", PREF_ENABLED = "enabled";

    private Online() {}

    static File userDir(Context c) { return new File(GameActivity.dataDir(c), "User"); }

    static File userJson(Context c) { return new File(userDir(c), "Online/user.json"); }

    static File sysDir(Context c) { return new File(GameActivity.runtimeDir(c), "Sys"); }

    static File netplaySave(Context c) { return new File(GameActivity.dataDir(c), "NetplaySave"); }

    /** Project+'s launcher DOLs, where the desktop launcher puts them for its Dolphin (User/Launcher). */
    static File dolphinLaunchers(Context c) { return new File(userDir(c), "Launcher"); }

    /** Project+'s card, where it is now: it moves while the desktop's backend is on (DesktopBackend.place). */
    static File card(Context c) {
        return movedMarker(c).isFile() && !oldCard(c).isFile() ? desktopCard(c) : oldCard(c);
    }

    static File oldCard(Context c) { return new File(GameActivity.dataDir(c), "sd.raw"); }

    /** The desktop's place for it, which is also where Dolphin makes a card of its own. */
    static File desktopCard(Context c) { return new File(userDir(c), "Wii/sd.raw"); }

    /** There while {@link #desktopCard} is Project+'s place, not Dolphin's own card's. */
    static File movedMarker(Context c) { return new File(GameActivity.dataDir(c), "sd.raw.moved"); }

    /** Written when an imported card has the plugin and the netplay codeset (the card's check is slow to repeat). */
    static File onlineCardMarker(Context c) { return new File(oldCard(c).getPath() + ".online"); }

    /** What the desktop's backend wrote into {@link #desktopCard}, and the card's own files under it: of that card alone. */
    static File desktopCardState(Context c) { return new File(desktopCard(c).getPath() + ".online"); }

    static boolean hasOnlineCard(Context c) { return card(c).isFile() && onlineCardMarker(c).isFile(); }

    /** The template holds title/00010000/52534245 (Brawl's save) under NetplaySave. */
    static boolean hasNetplaySave(Context c) {
        return new File(netplaySave(c), "title/00010000/52534245").isDirectory();
    }

    static boolean signedIn(Context c) { return account(c) != null; }

    /** user.json's {displayName, connectCode}, or null when there is no readable account. */
    static String[] account(Context c) {
        try {
            final JSONObject o = new JSONObject(readText(userJson(c)));
            if (o.optString("uid").isEmpty() || o.optString("playKey").isEmpty()) return null;
            return new String[] {o.optString("displayName"), o.optString("connectCode")};
        } catch (JSONException | IOException e) {
            return null;
        }
    }

    /** What online play still needs, or "" when it can start. */
    static String missing(Context c) {
        final StringBuilder s = new StringBuilder();
        if (!hasOnlineCard(c)) s.append("the Brawl Online SD card");
        if (!hasNetplaySave(c)) s.append(s.length() > 0 ? ", " : "").append("the netplay save (NetplaySave)");
        if (!signedIn(c)) s.append(s.length() > 0 ? ", " : "").append("a signed-in account");
        return s.toString();
    }

    static boolean enabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, true);
    }

    static void setEnabled(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(PREF_ENABLED, on).apply();
    }

    /** Whether this start plays online: chosen, and everything is there. */
    static boolean active(Context c) { return enabled(c) && missing(c).isEmpty(); }

    // --- the card --------------------------------------------------------------------------------

    /**
     * After a card is imported: whether it is Brawl Online's (the plugin and the netplay codeset on it).
     * Remembered in {@link #onlineCardMarker}.
     */
    static boolean checkCard(Context c) throws IOException {
        final File marker = onlineCardMarker(c);
        //noinspection ResultOfMethodCallIgnored
        marker.delete();
        if (!card(c).isFile()) return false;
        try (Fat32Image image = new Fat32Image(card(c))) {
            final byte[] plugin = image.readFile(PLUGIN);
            final byte[] codes = image.readFile(NETPLAY_CODESET);
            if (plugin == null || codes == null) return false;
            writeText(marker, "plugin " + plugin.length + " bytes\n");
            return true;
        }
    }

    // --- each start ------------------------------------------------------------------------------

    /**
     * A mod of Project+ played online (the launcher's mods.ts, LauncherGame android:playMod): its card (with the online
     * plugin on it), the file Dolphin would boot for it (P+'s Netplay Launcher, or the mod's own: REX's, vBrawl's), its
     * folder on the card, whose netplay codeset the runtime installs, and its name. The desktop's _launchEmissary with
     * a mod's card (launcher/src/dolphin/manager.ts).
     */
    static final class Mod {
        final File card, boot;
        final String folder, name;

        Mod(File card, File boot, String folder, String name) {
            this.card = card;
            this.boot = boot;
            this.folder = folder;
            this.name = name;
        }
    }

    static void prepareLaunch(Context c, String replayComm) throws IOException {
        prepareLaunch(c, replayComm, null, null, null);
    }

    /**
     * Sets up files/ for this start, online or not, and the launch environment (Os.setenv, and launch.env for
     * a runtime under a native bridge, which Os.setenv does not reach: runtime/src/main.cpp). `mod`: a mod of
     * Project+ played online, on its own card (BRAWL_SD_IMAGE) with its folder's codes and its boot file.
     * `cardList`: what goes on P+'s card with the player's skins, or null (runtime/src/hle/storage/sd_overlay.h).
     */
    static void prepareLaunch(Context c, String replayComm, Mod mod, String cardList, String textures) throws IOException {
        // A mod plays online only (the launcher checked the account): its card is not P+'s, which `active` asks for.
        final boolean online = mod != null ? enabled(c) && hasNetplaySave(c) && signedIn(c) : active(c);
        if (mod != null && !online) {
            throw new IOException(mod.name + " plays online only: "
                    + (!signedIn(c) ? "sign in first" : !hasNetplaySave(c) ? "Project+'s netplay save is missing (the launcher downloads it)"
                            : "online play is off in the app's setup"));
        }
        final boolean playback = online && replayComm != null && !replayComm.isEmpty();
        final File data = GameActivity.dataDir(c);
        // The file the netplay Dolphin would boot, which the core names the game's build by (BRAWL_ONLINE_BOOT_FILE): the
        // mod's, or online P+'s Netplay Launcher, as the desktop gives both (manager.ts launchNetplay, _launchEmissary).
        final File boot = mod != null ? mod.boot
                : online && DolphinEngine.netplayLauncher(c).isFile() ? DolphinEngine.netplayLauncher(c) : null;
        installCodes(c, online, mod, boot);
        swapNand(c, online);
        final StringBuilder env = new StringBuilder("# written by the app at each start (Online.java)\n");
        if (online) {
            prepareUserFolder(c);
            setGameConfig(c);
            env.append("BRAWL_ONLINE_CORE=").append(userDir(c).getAbsolutePath()).append('\n');
            env.append("BRAWL_SD_VOLATILE_WRITES=1\n");
            // Dolphin's Common needs Sys/ named on Android (core/compat/src/Compat.cpp): the APK's, unpacked.
            env.append("BRAWL_ONLINE_SYS_DIR=").append(sysDir(c).getAbsolutePath()).append('\n');
            // The launcher's playback (a spectated game, a replay), as the desktop's starts EmissaryRecomp.
            if (playback) env.append("BRAWL_ONLINE_REPLAY_COMM=").append(replayComm).append('\n');
            if (boot != null) env.append("BRAWL_ONLINE_BOOT_FILE=").append(boot.getAbsolutePath()).append('\n');
            // The mod's card in place of files/sd.raw (runtime/src/hle/storage/sd_card.cpp): the desktop links it as
            // UserData/sd.raw, which Android's shared storage can't.
            if (mod != null) env.append("BRAWL_SD_IMAGE=").append(mod.card.getAbsolutePath()).append('\n');
            if (cardList != null) {
                env.append("BRAWL_SD_CARD=").append(card(c).getAbsolutePath()).append('\n');
                env.append("BRAWL_SD_CARD_LIST=").append(cardList).append('\n');
            }
            if (textures != null) {
                env.append("BRAWL_TEXTURE_CARD=").append(card(c).getAbsolutePath()).append('\n');
                env.append("BRAWL_TEXTURE_FOLDERS=").append(textures).append('\n');
            }
        }
        // A test build's performance log (PerfMonitor): the runtime's fps log too, a `pacing:` line every 2 s.
        if (BuildConfig.PERF_LOG) env.append("NSMBW_LOG_FPS=1\n");
        // On mobile data a frame more of input delay on a profile (NetworkWatch.onMobileData).
        final boolean mobileData = online && NetworkWatch.onMobileData(c);
        if (mobileData) env.append("BRAWL_ONLINE_MOBILE_DATA=1\n");
        // The profile's delay follows the round trip's swings (core GameplaySession.cpp SwingDelay).
        if (online) env.append("BRAWL_ONLINE_SWING_DELAY=1\nBRAWL_ONLINE_STEADY_PATH=1\n");
        // A developer's own variables (AURORA_GFX_FLAGS, NSMBW_LOG_FPS, ...): files/data/debug.env, NAME=value lines, kept
        // across starts (adb: run-as ... to write it). launch.env is rewritten each start; SDL_main reads it.
        final File debugEnv = new File(data, "debug.env");
        if (debugEnv.isFile()) {
            env.append("# from debug.env\n").append(readText(debugEnv)).append('\n');
            Log.i(TAG, "debug.env added to the launch environment");
        }
        writeText(new File(data, "launch.env"), env.toString());
        try {
            if (online) {
                Os.setenv("BRAWL_ONLINE_CORE", userDir(c).getAbsolutePath(), true);
                Os.setenv("BRAWL_SD_VOLATILE_WRITES", "1", true);
                Os.setenv("BRAWL_ONLINE_SYS_DIR", sysDir(c).getAbsolutePath(), true);
                if (playback) Os.setenv("BRAWL_ONLINE_REPLAY_COMM", replayComm, true);
                else Os.unsetenv("BRAWL_ONLINE_REPLAY_COMM");
                if (boot != null) Os.setenv("BRAWL_ONLINE_BOOT_FILE", boot.getAbsolutePath(), true);
                else Os.unsetenv("BRAWL_ONLINE_BOOT_FILE");
                if (mod != null) Os.setenv("BRAWL_SD_IMAGE", mod.card.getAbsolutePath(), true);
                else Os.unsetenv("BRAWL_SD_IMAGE");
                if (mobileData) Os.setenv("BRAWL_ONLINE_MOBILE_DATA", "1", true);
                else Os.unsetenv("BRAWL_ONLINE_MOBILE_DATA");
                Os.setenv("BRAWL_ONLINE_SWING_DELAY", "1", true);
                Os.setenv("BRAWL_ONLINE_STEADY_PATH", "1", true);
            } else {
                Os.unsetenv("BRAWL_ONLINE_MOBILE_DATA");
                Os.unsetenv("BRAWL_ONLINE_SWING_DELAY");
                Os.unsetenv("BRAWL_ONLINE_STEADY_PATH");
                Os.unsetenv("BRAWL_ONLINE_REPLAY_COMM");
                Os.unsetenv("BRAWL_ONLINE_CORE");
                Os.unsetenv("BRAWL_SD_VOLATILE_WRITES");
                Os.unsetenv("BRAWL_ONLINE_SYS_DIR");
                Os.unsetenv("BRAWL_ONLINE_BOOT_FILE");
                Os.unsetenv("BRAWL_SD_IMAGE");
            }
            if (online && cardList != null) {
                Os.setenv("BRAWL_SD_CARD", card(c).getAbsolutePath(), true);
                Os.setenv("BRAWL_SD_CARD_LIST", cardList, true);
            } else {
                Os.unsetenv("BRAWL_SD_CARD");
                Os.unsetenv("BRAWL_SD_CARD_LIST");
            }
            if (online && textures != null) {
                Os.setenv("BRAWL_TEXTURE_CARD", card(c).getAbsolutePath(), true);
                Os.setenv("BRAWL_TEXTURE_FOLDERS", textures, true);
            } else {
                Os.unsetenv("BRAWL_TEXTURE_CARD");
                Os.unsetenv("BRAWL_TEXTURE_FOLDERS");
            }
            if (BuildConfig.PERF_LOG) Os.setenv("NSMBW_LOG_FPS", "1", true);
            // debug.env's values win over the app's own (above): a developer's BRAWL_ONLINE_CORE, say (the
            // performance runs give the core a User folder without the account, so it plays as the harness's do).
            if (debugEnv.isFile()) {
                for (String line : readText(debugEnv).split("\n")) {
                    final String l = line.trim();
                    final int eq = l.indexOf('=');
                    if (l.isEmpty() || l.startsWith("#") || eq <= 0) continue;
                    Os.setenv(l.substring(0, eq).trim(), l.substring(eq + 1).trim(), true);
                }
            }
        } catch (ErrnoException e) {
            throw new IOException("cannot set the launch environment: " + e.getMessage());
        }
        Log.i(TAG, playback ? "starting a playback of " + replayComm
                 : mod != null ? "starting " + mod.name + " online (card " + mod.card + ", boot " + mod.boot + ")"
                 : online ? "starting online (Brawl Online core, " + userDir(c) + ", boot " + boot + ")"
                          : "starting offline" + (enabled(c) ? " (online needs " + missing(c) + ")" : ""));
    }

    /**
     * files/Codes from the card: the netplay codeset online (a mod's: its folder's, from its card), P+'s own offline;
     * gc.txt, where the code list goes, as the game's launcher finds it ({@link #geckoConfigOf}). The desktop's
     * prepareEmissaryLaunch (launcher/src/dolphin/emissary/launch.ts).
     */
    private static void installCodes(Context c, boolean online, Mod mod, File boot) throws IOException {
        final File image = mod != null ? mod.card : card(c);
        if (!image.isFile()) {
            if (mod != null) throw new IOException(mod.name + "'s SD card is missing: " + image);
            return;
        }
        final String folder = mod != null ? mod.folder : "Project+";
        final String codeset = online ? "/" + folder + "/NETPLAY.GCT" : OFFLINE_CODESET;
        final File codes = new File(GameActivity.dataDir(c), "Codes");
        final byte[] gct, gc;
        try (Fat32Image card = new Fat32Image(image)) {
            gct = mod != null ? modCodeset(card, folder) : card.readFile(codeset);
            gc = online ? geckoConfigOf(card, folder, boot) : card.readFile(GECKO_CONFIG);
        }
        if (gct == null) {
            // P+'s card without that codeset: leave what is there. A mod's can't play without its codes.
            if (mod != null) throw new IOException(mod.name + "'s card has no codes in /" + folder);
            return;
        }
        if (mod != null && gc == null) {
            throw new IOException(mod.name + "'s codes can't be loaded in EmissaryRecomp: the card has no /" + folder
                    + "/gc.txt or " + CARD_GAME_CONFIG + ", and " + mod.boot.getName() + " names no code list.");
        }
        //noinspection ResultOfMethodCallIgnored
        codes.mkdirs();
        write(new File(codes, "RSBE01.gct"), gct);
        final File gcTxt = new File(codes, "gc.txt");
        if (gc != null) write(gcTxt, gc);
        else //noinspection ResultOfMethodCallIgnored
            gcTxt.delete();
    }

    /**
     * A mod's codeset for online play: NETPLAY.GCT of its folder, else of a folder above it (Combo Mode's files are in
     * ComboMode+/rsbe, its codesets one up); a mod with no netplay codeset plays its one, RSBE01.GCT, online too (Brawl
     * Minus). Null when it has neither. The desktop's crates/emissary/src/launch.rs read_netplay_codeset.
     */
    static byte[] modCodeset(Fat32Image card, String folder) throws IOException {
        for (String name : new String[] {"NETPLAY.GCT", "RSBE01.GCT"}) {
            for (String codes = folder; codes != null; codes = codes.contains("/") ? codes.substring(0, codes.lastIndexOf('/')) : null) {
                final byte[] gct = card.readFile("/" + codes + "/" + name);
                if (gct != null) return gct;
            }
        }
        return null;
    }

    /** The card-wide Gecko loader settings a loader reads when its folder has none (vBrawl's). */
    static final String CARD_GAME_CONFIG = "/gameconfig.txt";
    /** USB Loader GX's built-in gameconfig.txt text in a boot file: launch.ts bootFileGameConfig. */
    private static final Pattern BUILT_IN_GAME_CONFIG =
            Pattern.compile("RSB[A-Z?][0-9?]{2}:\\r?\\ncodeliststart\\s*=\\s*[0-9A-Fa-f]{8}[\\r\\n\\x20-\\x7e]*");

    /**
     * The Gecko loader settings for the folder's codeset, as the game's own launcher finds them: the folder's gc.txt
     * (P+, its mods, REX), else the card's /gameconfig.txt, else the boot file's built-in text (vBrawl V4's launchers);
     * null when none has them. launch.ts netplayGeckoConfigOf.
     */
    static byte[] geckoConfigOf(Fat32Image card, String folder, File boot) throws IOException {
        for (String file : new String[] {"/" + folder + "/gc.txt", CARD_GAME_CONFIG}) {
            final byte[] bytes = card.readFile(file);
            if (bytes != null) return bytes;
        }
        return boot != null && boot.isFile() ? bootFileGameConfig(java.nio.file.Files.readAllBytes(boot.toPath())) : null;
    }

    /** A boot file's built-in loader settings, as the text they are, ending in CRLF; null when it has none. */
    static byte[] bootFileGameConfig(byte[] boot) {
        final Matcher m = BUILT_IN_GAME_CONFIG.matcher(new String(boot, StandardCharsets.ISO_8859_1));
        if (!m.find()) return null;
        return (m.group().replaceAll("\\s+$", "") + "\r\n").getBytes(StandardCharsets.ISO_8859_1);
    }

    /**
     * Online: the player's NAND moves to NAND.offline (once) and the template is copied in fresh, as the
     * launcher replaces UserData/NAND before each start. Offline: the online copy goes, the player's comes back.
     */
    private static void swapNand(Context c, boolean online) throws IOException {
        final File data = GameActivity.dataDir(c);
        final File nand = new File(data, "NAND"), aside = new File(data, "NAND.offline");
        final File marker = new File(nand, ".netplay-save");
        if (online) {
            if (nand.exists() && !marker.exists()) {
                if (aside.exists()) throw new IOException(aside + " is in the way of the player's saves");
                if (!nand.renameTo(aside)) throw new IOException("cannot move " + nand + " aside");
            }
            discard(nand);
            // The marker first: a copy that Android ends halfway is still known as a copy, never taken for the player's.
            if (!nand.mkdirs()) throw new IOException("cannot create " + nand);
            writeText(marker, "a copy of NetplaySave, replaced at every online start\n");
            copyTree(netplaySave(c), nand);
        } else if (marker.exists() || !nand.exists()) {
            discard(nand);
            if (aside.exists() && !aside.renameTo(nand)) throw new IOException("cannot move " + aside + " back");
        }
    }

    /** Deletes the online copy, out of its place first: one half deleted has no marker, and would pass for the player's. */
    private static void discard(File nand) throws IOException {
        final File old = new File(nand.getPath() + ".old");
        deleteRecursively(old);
        if (nand.exists() && !nand.renameTo(old)) throw new IOException("cannot remove " + nand);
        deleteRecursively(old);
    }

    /** files/User: the folders the core uses, and Dolphin.ini's [Online] (kept when there is one). */
    private static void prepareUserFolder(Context c) throws IOException {
        final File user = userDir(c);
        for (String sub : new String[] {"Config", "Online", "Logs", "Replays"}) {
            //noinspection ResultOfMethodCallIgnored
            new File(user, sub).mkdirs();
        }
        // Logs/dolphin.log, as the launcher's LOGGING_CONFIG_ARGS give every Play (netplay_args.ts).
        writeText(new File(user, "Config/Logger.ini"), "[Options]\n"
                + "WriteToFile = True\nWriteToConsole = False\nVerbosity = 4\n"
                + "[Logs]\n"
                + "Brawlback = True\nNETPLAY = True\nMASTER = True\nBOOT = True\nCORE = True\nOSREPORT = True\n");
        final File ini = new File(user, "Config/Dolphin.ini");
        if (!ini.isFile()) {
            writeText(ini, "[Online]\n"
                    + "ReplayDir = " + new File(user, "Replays").getAbsolutePath() + "\n"
                    + "SaveReplays = True\n"
                    + "Music = True\n"
                    + "StreamGames = True\n"
                    + "DisableChat = False\n"
                    + "PotatoMode = False\n");
        }
    }

    /** Config.toml: the game's own 16:9 mode, as the launcher sets for online play (emissaryConfig in launch.ts). */
    private static void setGameConfig(Context c) throws IOException {
        final File config = new File(GameActivity.dataDir(c), "Config.toml");
        String text = readTextOrEmpty(config);
        text = setTomlValue(text, "video", "widescreen", "true");
        if (Pattern.compile("(?m)^\\s*aspect_mode\\s*=\\s*0\\s*$").matcher(text).find()) {
            text = setTomlValue(text, "video", "aspect_mode", "1");
        }
        writeText(config, text.endsWith("\n") ? text : text + "\n");
    }

    /** `key = value` in [section] of a TOML text (adding either), every other line as it was (launch.ts setTomlValue). */
    static String setTomlValue(String text, String section, String key, String value) {
        final String entry = key + " = " + value;
        final java.util.List<String> lines = new java.util.ArrayList<>(java.util.Arrays.asList(
                text.isEmpty() ? new String[0] : text.split("\r?\n", -1)));
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).trim().equals("[" + section + "]")) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            while (!lines.isEmpty() && lines.get(lines.size() - 1).trim().isEmpty()) lines.remove(lines.size() - 1);
            if (!lines.isEmpty()) lines.add("");
            lines.add("[" + section + "]");
            lines.add(entry);
            lines.add("");
            return String.join("\n", lines);
        }
        int end = lines.size();
        for (int i = start + 1; i < lines.size(); i++) {
            if (lines.get(i).trim().startsWith("[")) {
                end = i;
                break;
            }
        }
        final Pattern keyLine = Pattern.compile("^\\s*" + Pattern.quote(key) + "\\s*=");
        for (int i = start + 1; i < end; i++) {
            if (keyLine.matcher(lines.get(i)).find()) {
                lines.set(i, entry);
                return String.join("\n", lines);
            }
        }
        int at = end;
        while (at > start + 1 && lines.get(at - 1).trim().isEmpty()) at--;
        lines.add(at, entry);
        return String.join("\n", lines);
    }

    // --- the account -----------------------------------------------------------------------------

    /** The accounts service: Dolphin.ini's [Online] AccountsUrl when set (staging), else Brawl Online's. */
    static String accountsUrl(Context c) {
        try {
            final Matcher m = Pattern.compile("(?m)^\\s*AccountsUrl\\s*=\\s*(\\S+)\\s*$")
                    .matcher(readText(new File(userDir(c), "Config/Dolphin.ini")));
            if (m.find()) return m.group(1).replaceAll("/+$", "");
        } catch (IOException ignored) {
        }
        return DEFAULT_ACCOUNTS_URL;
    }

    /**
     * Signs in as the launcher does (accounts API: POST /v1/auth/login), writes the answer's user.json (the
     * account's uid, play key, connect code and name, exactly as the launcher writes it), then ends the
     * session again: the game needs only user.json, whose play key does not depend on a session.
     * Returns "name (CODE)"; throws with the server's message.
     */
    static String signIn(Context c, String email, String password) throws IOException {
        final JSONObject body = new JSONObject();
        try {
            body.put("email", email);
            body.put("password", password);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        final String base = accountsUrl(c);
        final JSONObject response = request(c, "POST", base + "/v1/auth/login", null, body.toString());
        final String token = response.optString("sessionToken");
        final JSONObject user = response.optJSONObject("user");
        final JSONObject userJson = user == null ? null : user.optJSONObject("userJson");
        try {
            if (userJson == null) {
                throw new IOException(user != null && !user.optBoolean("emailVerified", true)
                        ? "Verify your email first (the link in Brawl Online's email), then sign in again."
                        : "This account can't play online yet: pick a connect code in Brawl Online's launcher first.");
            }
            final File file = userJson(c);
            //noinspection ResultOfMethodCallIgnored
            file.getParentFile().mkdirs();
            writeText(file, userJson.toString(2));
        } catch (JSONException e) {
            throw new IOException(e);
        } finally {
            if (!token.isEmpty()) {
                try {
                    request(c, "POST", base + "/v1/auth/logout", token, null);
                } catch (IOException e) {
                    Log.w(TAG, "signing in: ending the session failed: " + e.getMessage());
                }
            }
        }
        return userJson.optString("displayName") + " (" + userJson.optString("connectCode") + ")";
    }

    /** Signing out: user.json goes, as the game's own log out does. */
    static void signOut(Context c) {
        //noinspection ResultOfMethodCallIgnored
        userJson(c).delete();
    }

    private static JSONObject request(Context c, String method, String url, String token, String json) throws IOException {
        final HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        try {
            http.setRequestMethod(method);
            http.setConnectTimeout(15000);
            http.setReadTimeout(15000);
            http.setRequestProperty("Accept", "application/json");
            http.setRequestProperty("User-Agent", "EmissaryRecomp-Android/" + versionName(c));
            if (token != null) http.setRequestProperty("Authorization", "Bearer " + token);
            if (json != null) {
                http.setDoOutput(true);
                http.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = http.getOutputStream()) {
                    out.write(json.getBytes(StandardCharsets.UTF_8));
                }
            }
            final int status = http.getResponseCode();
            final InputStream in = status >= 400 ? http.getErrorStream() : http.getInputStream();
            final String text = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
            JSONObject o;
            try {
                o = text.trim().isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (JSONException e) {
                o = new JSONObject();
            }
            if (status >= 400) {
                final String message = o.optString("message");
                throw new IOException(!message.isEmpty() ? message
                        : status == 429 ? "Too many tries: wait a minute and try again." : "The server answered " + status + ".");
            }
            return o;
        } catch (java.net.UnknownHostException e) {
            throw new IOException("No connection to " + new URL(url).getHost() + ".");
        } finally {
            http.disconnect();
        }
    }

    private static String versionName(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "unknown";
        }
    }

    // --- files -----------------------------------------------------------------------------------

    static void copyTree(File from, File to) throws IOException {
        if (from.isDirectory()) {
            if (!to.mkdirs() && !to.isDirectory()) throw new IOException("cannot create " + to);
            final File[] children = from.listFiles();
            if (children != null) for (File child : children) copyTree(child, new File(to, child.getName()));
            return;
        }
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            final byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        }
    }

    static void deleteRecursively(File file) {
        final File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
        return out.toByteArray();
    }

    private static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        }
    }

    private static String readTextOrEmpty(File file) {
        try {
            return file.isFile() ? readText(file) : "";
        } catch (IOException e) {
            return "";
        }
    }

    static void writeText(File file, String text) throws IOException {
        write(file, text.getBytes(StandardCharsets.UTF_8));
    }

    static void write(File file, byte[] bytes) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }
}
