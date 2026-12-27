package net.brawlonline.emissary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** The switch to the desktop's backend: which side answers, the files' places, and its games. */
@RunWith(RobolectricTestRunner.class)
public class DesktopBackendTest {
    /** The library, made up. */
    private static final class Backend implements DesktopBackend.Library {
        BackendNative.Listener app;
        JSONObject started;
        final List<String> calls = new ArrayList<>(), ends = new ArrayList<>();
        boolean missing;
        String fails;

        @Override public void load() { if (missing) throw new UnsatisfiedLinkError("none"); }
        @Override public void start(String json, BackendNative.Listener l) throws IOException {
            if (fails != null) throw new IOException(fails);
            app = l;
            try {
                started = new JSONObject(json);
            } catch (org.json.JSONException e) {
                throw new IOException(e);
            }
        }
        @Override public String invoke(String name, String payload) throws IOException {
            if (name.equals("getAppSettingsSync")) return "{\"settings\":{\"playProjectPlusWith\":\"dolphin\"}}";
            calls.add(name + " " + payload);
            if (name.equals("nobodys")) return null;
            if (name.equals("bad")) throw new IOException("why");
            return "{\"$ppo\":\"undefined\"}";
        }
        @Override public void gameEnded(long run, long code) { ends.add(run + ":" + code); }
        @Override public void save() {}
    }

    private final DesktopBackend.Library real = DesktopBackend.library;
    private final Backend backend = new Backend();
    private Phone phone;

    @Before
    public void aReadyPhone() throws Exception {
        DesktopBackend.forget();
        DesktopBackend.library = backend;
        phone = new Phone();
        LaunchTest.ready(phone);
    }

    @After
    public void asItWas() {
        DesktopBackend.library = real;
        DesktopBackend.forget();
    }

    private void prefs(boolean on, boolean starting) {
        phone.activity.getSharedPreferences("desktop-backend", Context.MODE_PRIVATE).edit()
                .putBoolean("on", on).putBoolean("starting", starting).commit();
    }

    /** As the app opens again with the switch so. */
    private boolean opens(boolean on) {
        prefs(on, false);
        DesktopBackend.forget();
        DesktopBackend.register(phone.bridge);
        return DesktopBackend.on(phone.activity);
    }

    private JSONObject game(Object... with) throws Exception {
        final JSONObject start = Phone.json("run", 7, "game", "dolphin", "boot",
                phone.file("User/Launcher/Project+ Netplay Launcher.dol").getPath(), "rest", new JSONArray(),
                "config", Phone.json("Dolphin.General.WiiSDCardPath", Online.card(phone.activity).getPath()));
        for (int i = 0; i < with.length; i += 2) start.put((String) with[i], with[i + 1]);
        return start;
    }

    private String refusal(JSONObject start) {
        try {
            backend.app.ask("startGame", start.toString());
        } catch (Exception e) {
            assertNull(phone.opened());
            return e.getMessage();
        }
        throw new AssertionError("not refused: " + start);
    }

    @Test
    public void offItAnswersNothing() throws Exception {
        assertFalse(DesktopBackend.on(phone.activity));
        assertTrue(phone.refused("nobodys", new JSONObject()).startsWith("Not available on Android yet"));
        assertTrue(backend.calls.isEmpty());
        assertFalse(phone.bridge.sendSync("android:paths", "null").contains("desktopBackend"));
        final JSONObject state = (JSONObject) phone.call("android:backend", new JSONObject());
        assertFalse(state.getBoolean("on"));
        assertTrue(state.getBoolean("available"));
        assertTrue(phone.file("sd.raw").isFile());
    }

    @Test
    public void onItAnswersAllButTheAppsOwn() throws Exception {
        assertTrue(opens(true));
        assertEquals("undefined", ((JSONObject) phone.call("getReplays", Phone.json("a", 1))).getString("$ppo"));
        assertEquals("getReplays {\"a\":1}", backend.calls.get(0));
        assertEquals("why", phone.refused("bad", new JSONObject()));
        assertTrue(phone.refused("nobodys", new JSONObject()).startsWith("Not available on Android yet"));
        final int before = backend.calls.size();
        phone.call("android:systemInfo", new JSONObject());
        phone.call("getPPlusVersions", new JSONObject());
        assertEquals(before, backend.calls.size());
        final JSONObject own = new JSONObject(phone.bridge.sendSync("android:paths", "null")).getJSONObject("desktopBackend");
        assertTrue(own.getJSONArray("names").toString().contains("checkValidIso"));
        assertTrue(own.getJSONArray("beginnings").toString().contains("android:"));
        assertEquals("[]", new JSONArray(phone.events("settings_settingChanged")).toString());
    }

    @Test
    public void projectPlusMovesThereAndBack() throws Exception {
        final long bytes = phone.file("sd.raw").length();
        phone.write("User/Wii/sd.raw", "Dolphin's own");
        opens(true);
        assertFalse(phone.file("sd.raw").exists());
        assertEquals(phone.file("User/Wii/sd.raw"), Online.card(phone.activity));
        assertEquals(bytes, Online.card(phone.activity).length());
        assertTrue(Online.hasOnlineCard(phone.activity));
        assertFalse("a folder of the backend's own", phone.file("User/Wii/sd.raw.online").exists());
        assertEquals(ProjectPlusDownload.RELEASE, new JSONObject(Phone.read(phone.file("pplus/pplus.json"))).getString("version"));
        assertEquals("template", Phone.read(phone.file("pplus/NetplaySave/title/00010000/52534245/data/save.bin")));
        opens(true);
        assertEquals("a second start changes nothing", bytes, Online.card(phone.activity).length());
        opens(false);
        assertEquals(bytes, phone.file("sd.raw").length());
        assertTrue(Online.hasOnlineCard(phone.activity));
        assertEquals("Dolphin's own", Phone.read(phone.file("User/Wii/sd.raw")));
        assertFalse(phone.file("sd.raw.moved").exists());
    }

    @Test
    public void anInterruptedMoveIsFinished() throws Exception {
        // Ended by Android between the note and the rename: the card is where it was, and is found.
        phone.write("sd.raw.moved", "x");
        assertEquals(phone.file("sd.raw"), Online.card(phone.activity));
        assertTrue(Online.hasOnlineCard(phone.activity));
        opens(true);
        assertTrue(Online.hasOnlineCard(phone.activity));
    }

    @Test
    public void aStartThatFailsLeavesTheOldBackend() throws Exception {
        backend.fails = "broken settings";
        assertFalse(opens(true));
        assertTrue(phone.file("sd.raw").isFile());
        assertEquals("broken settings", ((JSONObject) phone.call("android:backend", new JSONObject())).getString("problem"));
        assertEquals("started", ((JSONObject) phone.call("launchNetplayDolphin", new JSONObject())).getString("status"));
    }

    @Test
    public void aStartThatEndedTheAppTurnsItOff() throws Exception {
        assertTrue(opens(true));
        prefs(true, true);
        DesktopBackend.forget();
        assertFalse(DesktopBackend.on(phone.activity));
        assertFalse(DesktopBackend.wanted(phone.activity));
        assertTrue(phone.file("sd.raw").isFile());
    }

    @Test
    public void aBuildWithoutItCantTurnItOn() throws Exception {
        backend.missing = true;
        assertTrue(phone.refused("android:backend", Phone.json("on", true)).contains("does not have it"));
        assertFalse(DesktopBackend.wanted(phone.activity));
    }

    @Test
    public void itsGameStartsInDolphinAndItsEndIsTold() throws Exception {
        opens(true);
        backend.app.ask("startGame", game("config", Phone.json("Dolphin.General.WiiSDCardPath",
                Online.card(phone.activity).getPath(), "Graphics.Settings.MSAA", "4")).toString());
        final Intent game = phone.opened();
        assertEquals(DolphinEngine.PLAY_ACTIVITY, game.getComponent().getClassName());
        assertEquals(phone.file("User/Wii/sd.raw").getCanonicalPath(), game.getStringExtra(DolphinEngine.EXTRA_CARD));
        assertNull(game.getStringExtra(DolphinEngine.EXTRA_CARD_LIST));
        final JSONObject config = new JSONObject(game.getStringExtra(DolphinEngine.EXTRA_CONFIG));
        assertEquals("4", config.getString("Graphics.Settings.MSAA"));
        phone.dolphinPlays();
        phone.dolphinClosed();
        phone.bridge.onLauncherShown();
        phone.bridge.onLauncherShown();
        assertEquals("[7:0]", backend.ends.toString());
        assertTrue("the page hears it from the backend", phone.events("dolphin_dolphinEvent").isEmpty());
    }

    /** The library's start of a game EmissaryRecomp plays (phone_play.rs). */
    private Intent emissary(Object how, Object... with) throws Exception {
        final JSONObject start = game(with).put("game", "emissary").put("emissary", how);
        backend.app.ask("startGame", start.toString());
        final Intent game = phone.opened();
        assertEquals(GameActivity.class.getName(), game.getComponent().getClassName());
        return game;
    }

    @Test
    public void theLibraryIsToldWhatEmissaryRecompCanDo() throws Exception {
        opens(true);
        assertEquals("{\"installed\":false,\"mods\":false}", backend.app.ask("emissary", "{}"));
        phone.hasEmissary(false);
        assertEquals("{\"installed\":true,\"mods\":false}", backend.app.ask("emissary", "{}"));
        phone.hasEmissary(true);
        new File(EmissaryPack.root(phone.activity), "v1/lib/libmain.so").setLastModified(1_000_000);
        assertEquals("{\"installed\":true,\"mods\":true}", backend.app.ask("emissary", "{}"));
    }

    @Test
    public void projectPlusPlaysInEmissaryRecompAndItsEndIsTold() throws Exception {
        opens(true);
        phone.hasEmissary(true);
        final Intent game = emissary(new JSONObject());
        assertNull(game.getStringExtra(GameActivity.EXTRA_MOD_CARD));
        assertNull(game.getStringExtra(GameActivity.EXTRA_REPLAY_COMM));
        phone.running(":game");
        phone.bridge.onLauncherShown();
        assertTrue(backend.ends.isEmpty());
        assertTrue(refusal(game("game", "emissary", "emissary", new JSONObject())).contains("already open"));
        phone.running();
        phone.bridge.onLauncherShown();
        assertEquals("[7:0]", backend.ends.toString());
    }

    @Test
    public void aModInEmissaryRecompHasItsCardFolderAndBootFile() throws Exception {
        opens(true);
        phone.hasEmissary(true);
        final File card = phone.write("mods/cobalt/sd.raw", "card"), boot = phone.write("mods/cobalt/boot.dol", "boot");
        final Object[] with = {"boot", boot.getPath(), "config", Phone.json("Dolphin.General.WiiSDCardPath", card.getPath())};
        final JSONObject how = Phone.json("mod", Phone.json("folder", "Cobalt", "name", "Cobalt X"));
        final Intent game = emissary(how, with);
        assertEquals(card.getCanonicalPath(), game.getStringExtra(GameActivity.EXTRA_MOD_CARD));
        assertEquals(boot.getCanonicalPath(), game.getStringExtra(GameActivity.EXTRA_MOD_BOOT));
        assertEquals("Cobalt", game.getStringExtra(GameActivity.EXTRA_MOD_FOLDER));
        assertEquals("Cobalt X", game.getStringExtra(GameActivity.EXTRA_MOD_NAME));
        assertTrue(phone.file("User/Online/user.json").delete());
        assertTrue(refusal(game(with).put("game", "emissary").put("emissary", how)).startsWith("Sign in to play Cobalt X"));
    }

    @Test
    public void aReplayInEmissaryRecompIsNeverAGameWithoutIt() throws Exception {
        opens(true);
        phone.hasEmissary(true);
        final File comm = new File(phone.activity.getFilesDir(), "launcher/temp/comm.json");
        assertEquals(comm.getCanonicalPath(), emissary(new JSONObject(), "comm", comm.getPath()).getStringExtra(GameActivity.EXTRA_REPLAY_COMM));
        assertTrue(phone.file("User/Online/user.json").delete());
        assertTrue(refusal(game("comm", comm.getPath(), "game", "emissary", "emissary", new JSONObject())).startsWith("Sign in to watch"));
    }

    @Test
    public void aVideoIsMadeInDolphinWhichClosesWhenItIsDone() throws Exception {
        opens(true);
        phone.hasEmissary(true);
        final File comm = new File(phone.activity.getFilesDir(), "launcher/temp/render.json");
        assertTrue(comm.getParentFile().isDirectory() || comm.getParentFile().mkdirs());
        Online.writeText(comm, "{\"mode\":\"render\",\"commandId\":\"a\"}");
        backend.app.ask("startGame", game("comm", comm.getPath(), "rest", new JSONArray().put("-b").put("--render"),
                "config", Phone.json("Graphics.Settings.InternalResolution", "2")).toString());
        final Intent game = phone.opened();
        assertEquals(DolphinEngine.PLAY_ACTIVITY, game.getComponent().getClassName());
        assertEquals("2", new JSONObject(game.getStringExtra(DolphinEngine.EXTRA_CONFIG)).getString("Graphics.Settings.InternalResolution"));
        assertTrue(Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals("render-watch")));
        phone.dolphinPlays();
        phone.dolphinClosed();
    }

    @Test
    public void aBugReportHasThePhonesOwnLog() throws Exception {
        opens(true);
        phone.call("sendBugReport", Phone.json("description", "x"));
        assertTrue(phone.file("User/Logs/phone.txt").isFile());
        assertTrue(backend.calls.get(0), backend.calls.get(0).startsWith("sendBugReport {\"description\":\"x\\n\\n[Android "));
    }

    @Test
    public void aFinishedVideoIsTheAppsOwnFile() throws Exception {
        opens(true);
        try {
            backend.app.ask("saveVideo", Phone.json("path", "/etc/passwd", "name", "x").toString());
        } catch (Exception e) {
            assertTrue(e.getMessage().startsWith("outside"));
            return;
        }
        throw new AssertionError("saved");
    }

    @Test
    public void anEmissaryRecompRemovedSinceIsNotStarted() throws Exception {
        opens(true);
        assertTrue(refusal(game("game", "emissary", "emissary", new JSONObject())).contains("isn't downloaded yet"));
    }

    @Test
    public void aReplayAndARoomGetTheirs() throws Exception {
        opens(true);
        final File comm = new File(phone.activity.getCacheDir(), "launcher/comm.json");
        final Intent replay = DesktopBackend.startGame(phone.activity, game("comm", comm.getPath()));
        assertEquals(comm.getCanonicalPath(), replay.getStringExtra(DolphinEngine.EXTRA_REPLAY_COMM));
        final Intent room = DesktopBackend.startGame(phone.activity, game("room", "{\"host\":true}"));
        assertEquals("{\"host\":true}", room.getStringExtra(DolphinEngine.EXTRA_ROOM));
    }

    @Test
    public void whatThePhoneCantDoIsRefusedByName() throws Exception {
        opens(true);
        assertTrue(refusal(game("rest", new JSONArray().put("--new-thing"))).contains("--new-thing"));
        assertTrue(refusal(game("config", Phone.json("Odd", "1"))).contains("Odd"));
        assertTrue(refusal(game("game", "other")).contains("(other)"));
        assertTrue(refusal(game("boot", "/etc/passwd")).startsWith("outside"));
        phone.dolphinPlays();
        assertTrue(refusal(game()).contains("already open"));
        assertTrue(backend.ends.isEmpty());
    }

    @Test
    public void playAsksForTheDiscFirst() throws Exception {
        opens(true);
        assertTrue(phone.file("game/sys/main.dol").delete());
        assertTrue(phone.refused("launchNetplayDolphin", new JSONObject()).startsWith("Import your Brawl disc first"));
        assertTrue(backend.calls.isEmpty());
    }
}
