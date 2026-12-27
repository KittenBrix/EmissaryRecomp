package net.brawlonline.emissary;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The desktop launcher's own backend in place of the page's old copy of it (brawlonline.net docs/design/android-backend.md):
 * off unless the player turns it on in Settings > Game. On, every call of the page goes to the library but the ones only
 * this app can answer ({@link #appsOwn}), and a game the library starts becomes today's intent ({@link #startGame}).
 *
 * One backend at a time: which one is decided once a process, before the page asks for anything.
 */
final class DesktopBackend {
    private DesktopBackend() {}

    private static final String PREFS = "desktop-backend", ON = "on", STARTING = "starting";

    /** The library as this class uses it; a test puts its own here. */
    interface Library {
        void load();
        void start(String startJson, BackendNative.Listener listener) throws IOException;
        String invoke(String name, String payloadJson) throws IOException;
        void gameEnded(long run, long code);
        void save();
    }

    static Library library = new Library() {
        @Override public void load() { System.loadLibrary("brawlbackend"); }
        @Override public void start(String s, BackendNative.Listener l) throws IOException { BackendNative.start(s, l); }
        @Override public String invoke(String n, String p) throws IOException { return BackendNative.invoke(n, p); }
        @Override public void gameEnded(long run, long code) { BackendNative.gameEnded(run, code); }
        @Override public void save() { BackendNative.save(); }
    };

    /** Whether it answers this process's page: null until the first ask. */
    private static Boolean on;
    /** Why it did not start though it is switched on. */
    private static String problem;
    private static volatile LauncherBridge bridge;
    /** The library's number of the game it started, 0 for none. */
    private static volatile long run;

    /** For tests: as in a new process. */
    static void forget() {
        on = null;
        problem = null;
        bridge = null;
        run = 0;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean wanted(Context c) {
        return prefs(c).getBoolean(ON, false);
    }

    private static boolean available() {
        try {
            library.load();
            return true;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    static void register(LauncherBridge b) {
        bridge = b;
        // The switch (launcher/src/android/desktop_backend.ts): {on} sets it, and the app starts again with it.
        b.handle("android:backend", p -> {
            final Context c = b.context();
            if (p.has("on")) {
                if (LauncherGame.startingOrRunning(c)) throw new IOException("Close the game first.");
                if (ProjectPlusSetup.downloading()) throw new IOException("Project+ is downloading: wait for it to finish.");
                if (p.getBoolean("on") && !available()) throw new IOException("This build of the app does not have it.");
                save();
                prefs(c).edit().putBoolean(ON, p.getBoolean("on")).putBoolean(STARTING, false).commit();
                b.activity().runOnUiThread(b.activity()::restart);
            }
            return new JSONObject().put("available", available()).put("on", wanted(c))
                    .put("problem", problem == null ? JSONObject.NULL : problem);
        });
    }

    /** Whether the library answers the page. Starts it at the first ask. */
    static synchronized boolean on(Context c) {
        if (on != null) return on;
        on = false;
        final boolean wanted = wanted(c);
        try {
            place(c, wanted);
        } catch (IOException e) {
            Log.e(LauncherActivity.TAG, "backend: the files' places", e);
            problem = e.getMessage();
            return false;
        }
        if (!wanted) return false;
        // It took the app down the last time: off, or the app would never open again.
        if (prefs(c).getBoolean(STARTING, false)) {
            prefs(c).edit().putBoolean(ON, false).putBoolean(STARTING, false).commit();
            problem = "It stopped the app the last time it started, so it was turned off.";
            LauncherLog.add(c, 'W', "backend: " + problem);
            back(c);
            return false;
        }
        prefs(c).edit().putBoolean(STARTING, true).commit();
        try {
            library.load();
            library.start(startJson(c), new Phone(c.getApplicationContext()));
            on = true;
        } catch (Exception | LinkageError e) {
            Log.e(LauncherActivity.TAG, "backend", e);
            problem = String.valueOf(e.getMessage());
            LauncherLog.add(c, 'E', "backend: not started, the old one answers: " + problem);
            back(c);
        }
        prefs(c).edit().putBoolean(STARTING, false).commit();
        return on;
    }

    private static void back(Context c) {
        try {
            place(c, false);
        } catch (IOException e) {
            Log.e(LauncherActivity.TAG, "backend: the files' places", e);
        }
    }

    private static String startJson(Context c) throws Exception {
        final File disc = GameActivity.gameDir(c);
        final android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
        final android.app.ActivityManager am = (android.app.ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) am.getMemoryInfo(memory);
        final android.content.pm.PackageInfo webView = android.webkit.WebView.getCurrentWebViewPackage();
        return new JSONObject()
                .put("version", desktopVersion(LauncherGame.appVersionName(c)))
                .put("locale", Locale.getDefault().toLanguageTag())
                .put("resources", resources(c).getAbsolutePath())
                .put("folders", new JSONObject()
                        .put("launcher", new File(c.getFilesDir(), "launcher").getAbsolutePath())
                        .put("data", GameActivity.dataDir(c).getAbsolutePath())
                        .put("cache", c.getCacheDir().getAbsolutePath())
                        .put("oldSettings", LauncherSettings.file(c).getAbsolutePath())
                        .put("replays", new File(GameActivity.dataDir(c), "User/Replays").getAbsolutePath())
                        .put("disc", new File(disc, "sys/main.dol").isFile() ? disc.getAbsolutePath() : ""))
                .put("device", new JSONObject()
                        .put("system", LauncherGame.platform())
                        .put("webView", webView == null ? "" : webView.packageName + " " + webView.versionName)
                        .put("cpu", LauncherGame.chip())
                        .put("cores", Runtime.getRuntime().availableProcessors())
                        .put("memoryBytes", (double) memory.totalMem))
                .toString();
    }

    /** The desktop version the app is: "0.2.77" of "0.2.77-1". */
    static String desktopVersion(String app) {
        final Matcher m = Pattern.compile("\\d+\\.\\d+\\.\\d+").matcher(app);
        return m.find() ? m.group() : app;
    }

    /** The desktop's `resources`: what it reads of them on a phone, the online plugin. */
    private static File resources(Context c) throws IOException {
        final File folder = new File(c.getFilesDir(), "launcher-resources");
        for (String[] of : new String[][] {{ProjectPlusDownload.PLUGIN_ASSET, "PPOnline.rel"},
                {ProjectPlusDownload.PLUGIN_MANIFEST_ASSET, "PPOnline.json"}}) {
            final File to = new File(folder, "plugins/" + of[1]);
            //noinspection ResultOfMethodCallIgnored
            to.getParentFile().mkdirs();
            try (InputStream in = c.getAssets().open(of[0])) {
                Files.copy(in, to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.io.FileNotFoundException e) {
                Log.w(LauncherActivity.TAG, "this build has no " + of[0]);  // (as the desktop's code says at Play)
            }
        }
        return folder;
    }

    // --- the files' places --------------------------------------------------------------------------------------------

    /**
     * Project+'s card where the desktop's backend looks for it, or back where the old one does: a rename in one folder's
     * storage, so nothing is copied or downloaded, and {@link Online#card} finds it in either place at every moment.
     */
    static void place(Context c, boolean desktop) throws IOException {
        final File data = GameActivity.dataDir(c);
        final File old = Online.oldCard(c), there = Online.desktopCard(c), moved = Online.movedMarker(c);
        final File aside = new File(there.getPath() + ".aside");
        if (desktop) {
            //noinspection ResultOfMethodCallIgnored
            there.getParentFile().mkdirs();
            if (!moved.isFile()) {
                // Dolphin's own card (a blank one it made): kept, and put back on the way back.
                if (there.isFile()) rename(there, aside);
                Online.writeText(moved, "Project+'s card is " + there + "\n");
            }
            if (old.isFile()) rename(old, there);
            if (Online.hasOnlineCard(c) && Online.hasNetplaySave(c)) {
                // Its own store of Project+: what is here already, or it downloads all of it again.
                final File store = new File(data, "pplus"), save = new File(store, "NetplaySave");
                if (!save.isDirectory()) {
                    final File partial = new File(store, "NetplaySave.partial");
                    Online.deleteRecursively(partial);
                    Online.copyTree(Online.netplaySave(c), partial);
                    rename(partial, save);
                }
                final File release = new File(store, "pplus.json");
                if (!release.isFile()) {
                    Online.writeText(release, "{\"version\":\"" + ProjectPlusDownload.RELEASE + "\",\"sha256\":\"\",\"installedAt\":\"\"}\n");
                }
            }
        } else {
            if (moved.isFile()) {
                if (there.isFile() && !old.isFile()) rename(there, old);
                //noinspection ResultOfMethodCallIgnored
                moved.delete();
            }
            if (aside.isFile() && !there.exists()) rename(aside, there);
        }
    }

    private static void rename(File from, File to) throws IOException {
        Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    // --- the page's calls ---------------------------------------------------------------------------------------------

    /**
     * What stays this app's with the desktop's backend on: Android's own (updates, pickers, the disc's import, Dolphin's
     * screens, its files' share menu), EmissaryRecomp's Android pack, Project+'s download (Wi-Fi first, resumed), and the
     * skins, stages and music, whose library here has the live preview.
     */
    private static final Set<String> OWN = new HashSet<>(Arrays.asList(
            "checkForUpdate", "requiredLauncherUpdate", "downloadLogs", "showOpenDialog", "takeBrawlLinks", "checkValidIso",
            "configureDolphin", "openDolphinSettingsFolder", "softResetDolphin", "hardResetDolphin", "clearTempFolder",
            "downloadDolphin", "getProjectPlus", "getPPlusVersions", "removeProjectPlus"));
    private static final String[] OWN_FAMILIES = {"android:", "emissary_", "gameAssets_", "skins_", "stages_", "music_"};

    static boolean appsOwn(String name) {
        if (OWN.contains(name)) return true;
        for (String family : OWN_FAMILIES) if (name.startsWith(family)) return true;
        return false;
    }

    /** The library's answer, or null: it knows no such call. */
    static String call(LauncherBridge b, String name, String payloadJson) throws Exception {
        if (name.equals("launchNetplayDolphin")) {
            // What the player has to do first: the disc's import and Project+'s download are the app's.
            LauncherGame.requireReady(b);
        } else if (name.equals("sendBugReport")) {
            // The phone's own part of a report, where the desktop's code picks up the game's logs.
            final File log = new File(Online.userDir(b.context()), "Logs/phone.txt");
            //noinspection ResultOfMethodCallIgnored
            log.getParentFile().mkdirs();
            Files.write(log.toPath(), LauncherGame.phoneLog(b.context()));
            // (The desktop's code takes a phone for Linux: the list of reports would too.)
            final JSONObject report = new JSONObject(payloadJson);
            payloadJson = report.put("description", report.optString("description") + "\n\n[Android " + LauncherGame.appVersionName(b.context())
                    + ", desktop's backend]").toString();
        }
        return library.invoke(name, payloadJson == null || payloadJson.isEmpty() ? "null" : payloadJson);
    }

    /** {@link #appsOwn(String)} for the page: names, and beginnings of names. */
    static JSONObject appsOwn() throws JSONException {
        return new JSONObject().put("names", new JSONArray(OWN)).put("beginnings", new JSONArray(Arrays.asList(OWN_FAMILIES)));
    }

    static JSONObject settings() throws JSONException, IOException {
        return new JSONObject(library.invoke("getAppSettingsSync", "null"));
    }

    static void updateSettings(JSONArray updates) throws JSONException, IOException {
        library.invoke("updateSettings", new JSONObject().put("updates", updates).toString());
    }

    /** The launcher goes to the background, where Android may end it with no further word. */
    static void save() {
        if (Boolean.TRUE.equals(on)) library.save();
    }

    // --- games --------------------------------------------------------------------------------------------------------

    /** The game that is over was the library's: it tells the page itself. False: none of its games. */
    static boolean gameEnded(int exitCode) {
        final long ended = run;
        if (ended == 0) return false;
        run = 0;
        library.gameEnded(ended, exitCode);
        return true;
    }

    /**
     * A game of the desktop's backend (engine.rs GameStart) as Dolphin's Play screen or EmissaryRecomp's takes it. What
     * it asks for that this app does not know is refused by name: never a game played without it.
     */
    static Intent startGame(Context c, JSONObject start) throws Exception {
        if (start.optJSONObject("emissary") != null) {
            final JSONObject config = start.optJSONObject("config");
            return startEmissary(c, start.getJSONObject("emissary"), start.optString("boot"),
                    config == null ? "" : config.optString("Dolphin.General.WiiSDCardPath"), start.optString("comm"));
        }
        if (!"dolphin".equals(start.optString("game"))) throw new IOException("This is not on Android yet (" + start.optString("game") + ")");
        if (!DolphinEngine.available(c)) throw new IOException("This build of the app has no Dolphin.");
        final JSONArray rest = start.optJSONArray("rest");
        for (int i = 0; rest != null && i < rest.length(); i++) {
            // A video's (no window, on the desktop): here Dolphin is in front while it makes one.
            if (!rest.getString(i).equals("-b") && !rest.getString(i).equals("--render")) {
                throw new IOException("This is not on Android yet (" + rest.join(" ") + ")");
            }
        }
        final String boot = start.optString("boot"), comm = start.optString("comm"), room = start.optString("room");
        if (boot.isEmpty()) throw new IOException("Dolphin's own screens open from Settings > Dolphin.");
        if (DolphinEngine.gameRunning(c)) throw new IOException("Dolphin is already open. Close it first.");
        final JSONObject config = start.optJSONObject("config") != null ? start.getJSONObject("config") : new JSONObject();
        final File card = config.has("Dolphin.General.WiiSDCardPath")
                ? LauncherFiles.inside(c, config.getString("Dolphin.General.WiiSDCardPath")) : Online.card(c).getCanonicalFile();
        final Intent intent = DolphinEngine.playIntent(c)
                .putExtra(DolphinEngine.EXTRA_BOOT, LauncherFiles.inside(c, boot).getAbsolutePath())
                .putExtra(DolphinEngine.EXTRA_CARD, card.getAbsolutePath());
        // For this game alone, in Dolphin's own names. The skins' list is made by their library, below.
        final JSONObject settings = new JSONObject();
        for (Iterator<String> keys = config.keys(); keys.hasNext(); ) {
            final String key = keys.next();
            if (!key.matches("(Dolphin|Graphics|Logger|SYSCONF)\\.[^.=]+\\.[^=]+")) throw new IOException("This is not on Android yet (" + key + ")");
            if (!key.equals("Dolphin.Core.WiiSDCardList")) settings.put(key, config.getString(key));
        }
        if (!comm.isEmpty()) {
            intent.putExtra(DolphinEngine.EXTRA_REPLAY_COMM, LauncherFiles.inside(c, comm).getAbsolutePath());
        } else {
            if (!room.isEmpty()) {
                intent.putExtra(DolphinEngine.EXTRA_ROOM, room);
            } else if (card.equals(Online.card(c).getCanonicalFile())) {
                final SkinsNative.Cards cards = SkinsNative.playCards(c);
                intent.putExtra(DolphinEngine.EXTRA_CARD_LIST, cards.dolphin).putExtra(DolphinEngine.EXTRA_TEXTURES, cards.textures != null);
            }
        }
        return intent.putExtra(DolphinEngine.EXTRA_CONFIG, settings.toString());
    }

    /**
     * The same in EmissaryRecomp, when the library says so (phone_play.rs): it is set up by {@link Online#prepareLaunch} as
     * from the old backend, on Project+'s card with the player's skins, or a mod's own.
     */
    private static Intent startEmissary(Context c, JSONObject how, String boot, String card, String comm) throws Exception {
        if (!EmissaryPack.available(c)) throw new IOException("EmissaryRecomp isn't downloaded yet: get it in Settings > Add-ons.");
        if (LauncherGame.gameRunning(c)) throw new IOException("A game is already open. Close it first.");
        final Intent intent = new Intent(c, GameActivity.class);
        final JSONObject mod = how.optJSONObject("mod");
        if (!comm.isEmpty()) {
            // Offline it would leave the replay out and open the game (Online.prepareLaunch).
            if (!Online.active(c)) throw new IOException("Sign in to watch replays in EmissaryRecomp, or pick Dolphin in Settings > Game.");
            return intent.putExtra(GameActivity.EXTRA_REPLAY_COMM, LauncherFiles.inside(c, comm).getAbsolutePath());
        }
        if (mod == null) {
            final SkinsNative.Cards cards = SkinsNative.playCards(c);
            return intent.putExtra(GameActivity.EXTRA_CARD_LIST, cards.recomp).putExtra(GameActivity.EXTRA_TEXTURES, cards.textures);
        }
        final String name = mod.getString("name");
        if (!Online.signedIn(c)) throw new IOException("Sign in to play " + name + " online.");
        return intent.putExtra(GameActivity.EXTRA_MOD_CARD, LauncherFiles.inside(c, card).getAbsolutePath())
                .putExtra(GameActivity.EXTRA_MOD_BOOT, LauncherFiles.inside(c, boot).getAbsolutePath())
                .putExtra(GameActivity.EXTRA_MOD_FOLDER, mod.getString("folder"))
                .putExtra(GameActivity.EXTRA_MOD_NAME, name);
    }

    /** What the library asks of the phone (host/services.rs, engine.rs). */
    private static final class Phone implements BackendNative.Listener {
        private final Context c;

        Phone(Context c) { this.c = c; }

        @Override
        public void onEvent(String channel, String payloadJson) {
            final LauncherBridge b = bridge;
            if (b != null) b.emitFromBackend(channel, payloadJson);
        }

        @Override
        public void onLog(String level, String line) {
            Log.i(LauncherActivity.TAG, "backend " + level + ": " + line);
            if (level.equals("error") || level.equals("warn")) LauncherLog.add(c, 'W', "backend: " + line);
        }

        @Override
        public String ask(String what, String withJson) throws Exception {
            final JSONObject with = new JSONObject(withJson);
            final LauncherBridge b = bridge;
            if (b == null) throw new IOException("The launcher is not open.");
            switch (what) {
                case "startGame": {
                    final Intent intent = startGame(c, with);
                    if (with.optJSONObject("emissary") == null) DolphinEngine.prepare(c);
                    run = with.getLong("run");
                    try {
                        LauncherGame.start(b, intent);
                    } catch (InterruptedException e) {
                        run = 0;
                        throw e;
                    }
                    if (with.optJSONArray("rest") != null && with.getJSONArray("rest").toString().contains("--render")) {
                        LauncherGame.closeAfterRender(c, new File(with.getString("comm")));
                    }
                    return "null";
                }
                case "saveVideo":
                    HighlightVideos.save(c, LauncherFiles.inside(c, with.getString("path")), with.getString("name"));
                    return "null";
                case "emissary":
                    // Whether it can play, a newer one put in place first.
                    if (EmissaryPack.available(c)) EmissaryPack.ensureCurrent(c, () -> LauncherGame.tellEmissary(b));
                    return new JSONObject().put("installed", EmissaryPack.available(c)).put("mods", EmissaryPack.playsMods(c)).toString();
                case "stopGame":
                    if (with.getLong("run") == run) LauncherGame.closeGame(c);
                    return "null";
                case "openPath":
                case "showItemInFolder":
                    b.shell(what, with.getString("path"));
                    return "null";
                case "openExternal":
                    b.shell(what, with.getString("url"));
                    return "null";
                case "notify":
                    LauncherNotifications.post(c, new JSONObject().put("tag", "backend").put("title", with.optString("title"))
                            .put("body", with.optString("body")));
                    return "null";
                case "messageBox":
                    return String.valueOf(messageBox(b, with));
                default:
                    throw new IOException("This is not on Android yet (" + what + ")");
            }
        }
    }

    /** The button chosen; the box closed otherwise is its cancel button. */
    private static int messageBox(LauncherBridge b, JSONObject box) throws Exception {
        final JSONArray buttons = box.getJSONArray("buttons");
        final int cancel = box.optInt("cancelId");
        final List<CharSequence> labels = new ArrayList<>();
        for (int i = 0; i < buttons.length(); i++) labels.add(buttons.getString(i));
        final java.util.concurrent.CompletableFuture<Integer> answer = new java.util.concurrent.CompletableFuture<>();
        b.activity().runOnUiThread(() -> {
            if (b.activity().isFinishing() || b.activity().isDestroyed()) {
                answer.complete(cancel);
                return;
            }
            final String detail = box.optString("detail");
            final android.widget.TextView text = new android.widget.TextView(b.activity());
            final int pad = (int) (24 * b.activity().getResources().getDisplayMetrics().density);
            text.setPadding(pad, pad / 2, pad, 0);
            text.setText(box.optString("message") + (detail.isEmpty() ? "" : "\n\n" + detail));
            // (Any number of buttons: Android's own three places are too few, and a list hides a dialog's message.)
            final android.widget.LinearLayout all = new android.widget.LinearLayout(b.activity());
            all.setOrientation(android.widget.LinearLayout.VERTICAL);
            all.addView(text);
            final android.widget.ScrollView scroll = new android.widget.ScrollView(b.activity());
            scroll.addView(all);
            final AlertDialog dialog = new AlertDialog.Builder(b.activity())
                    .setTitle(box.isNull("title") ? null : box.optString("title")).setView(scroll).create();
            for (int i = 0; i < labels.size(); i++) {
                final int chosen = i;
                final android.widget.Button button = new android.widget.Button(b.activity(), null, android.R.attr.borderlessButtonStyle);
                button.setText(labels.get(i));
                button.setOnClickListener(v -> {
                    answer.complete(chosen);
                    dialog.dismiss();
                });
                all.addView(button);
            }
            dialog.setOnDismissListener(d -> answer.complete(cancel));
            dialog.show();
        });
        return answer.get();
    }
}
