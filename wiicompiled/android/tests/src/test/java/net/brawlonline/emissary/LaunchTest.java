package net.brawlonline.emissary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.os.Build;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.nio.file.Files;

/** Starting a game: what has to be there, what the game is given, and what the launcher hears when it ends. */
@RunWith(RobolectricTestRunner.class)
public class LaunchTest {
    private static final String KEY = "{\"uid\":\"u1\",\"playKey\":\"k1\",\"connectCode\":\"AB#1\",\"displayName\":\"A\"}";
    private Phone phone;

    @Before
    public void aPhoneReadyToPlay() throws Exception {
        phone = new Phone();
        ready(phone);
    }

    /** The disc, Project+ and an account. */
    static void ready(Phone phone) throws Exception {
        phone.running();
        phone.hasDolphin();
        for (String part : new String[] {"sys/main.dol", "sys/fst.bin", "tmd.bin", "ticket.bin"}) phone.write("game/" + part, "disc");
        Card.projectPlus(phone.file("sd.raw"));
        assertTrue(Online.checkCard(phone.activity));
        phone.write("NetplaySave/title/00010000/52534245/data/save.bin", "template");
        phone.write("User/Launcher/Project+ Netplay Launcher.dol", "netplay");
        phone.write("User/Launcher/Project+ Offline Launcher.dol", "offline");
        phone.write("User/Online/user.json", KEY);
    }

    private static String extra(Intent i, String name) {
        return i.getStringExtra(name);
    }

    private JSONObject mod(String folder) throws Exception {
        final File card = phone.write("mods/cobalt/sd.raw", "card"), boot = phone.write("mods/cobalt/boot.dol", "boot");
        return Phone.json("card", card.getPath(), "boot", boot.getPath(), "name", "Cobalt", "folder", folder);
    }

    @Test
    public void playStartsProjectPlusInDolphin() throws Exception {
        assertEquals("started", ((JSONObject) phone.call("launchNetplayDolphin", new JSONObject())).getString("status"));
        final Intent game = phone.opened();
        assertEquals(DolphinEngine.PLAY_ACTIVITY, game.getComponent().getClassName());
        assertEquals(phone.file("User/Launcher/Project+ Netplay Launcher.dol").getPath(), extra(game, DolphinEngine.EXTRA_BOOT));
        assertEquals(phone.file("game/sys/main.dol").getPath(), extra(game, DolphinEngine.EXTRA_DISC));
        assertEquals(phone.file("sd.raw").getPath(), extra(game, DolphinEngine.EXTRA_CARD));
        assertNull("no skins, no list", extra(game, DolphinEngine.EXTRA_CARD_LIST));
        assertFalse(game.getBooleanExtra(DolphinEngine.EXTRA_TEXTURES, true));
        assertNull(extra(game, DolphinEngine.EXTRA_ROOM));
        // Dolphin has the save template, and does not ask its statistics question.
        assertEquals("template", Phone.read(phone.file("User/NetplaySave/title/00010000/52534245/data/save.bin")));
        assertEquals("template", Phone.read(phone.file("User/Wii/title/00010000/52534245/data/save.bin")));
        assertTrue(Phone.read(phone.file("User/Config/Dolphin.ini")).contains("PermissionAsked = True"));
    }

    @Test
    public void aPlayersOwnSaveIsNotReplaced() throws Exception {
        phone.write("User/Wii/title/00010000/52534245/data/save.bin", "mine");
        phone.call("launchNetplayDolphin", new JSONObject());
        assertEquals("mine", Phone.read(phone.file("User/Wii/title/00010000/52534245/data/save.bin")));
    }

    @Test
    public void withoutADiscNothingStarts() throws Exception {
        assertTrue(phone.file("game/sys/main.dol").delete());
        assertTrue(phone.refused("launchNetplayDolphin", new JSONObject()).startsWith("Import your Brawl disc first"));
        assertNull(phone.opened());
    }

    @Test
    public void theGamesEndIsToldOnceWithItsKind() throws Exception {
        phone.call("launchNetplayDolphin", new JSONObject());
        phone.dolphinPlays();
        phone.bridge.onLauncherShown();
        assertTrue(phone.events("dolphin_dolphinEvent").isEmpty());
        phone.dolphinClosed();
        phone.bridge.onLauncherShown();
        phone.bridge.onLauncherShown();
        assertEquals(1, phone.events("dolphin_dolphinEvent").size());
        final JSONObject closed = phone.events("dolphin_dolphinEvent").get(0);
        assertEquals("CLOSED", closed.getString("type"));
        assertEquals("netplay", closed.getString("dolphinType"));
        assertEquals(0, closed.getInt("exitCode"));
    }

    @Test
    public void aModPlaysOnItsOwnCard() throws Exception {
        phone.call("android:playMod", mod("Cobalt").put("gameSettings",
                Phone.json("file", "GameSettings/RSBE01.ini", "text", "[Core]\n")));
        final Intent game = phone.opened();
        assertEquals(phone.file("mods/cobalt/sd.raw").getPath(), extra(game, DolphinEngine.EXTRA_CARD));
        assertEquals(phone.file("mods/cobalt/boot.dol").getPath(), extra(game, DolphinEngine.EXTRA_BOOT));
        assertEquals("[Core]\n", Phone.read(phone.file("User/GameSettings/RSBE01.ini")));
        assertTrue(phone.refused("android:playMod", mod("Cobalt").put("gameSettings",
                Phone.json("file", "GameSettings/../Online/user.json", "text", ""))).startsWith("not a game settings file"));
        assertEquals(KEY, Phone.read(phone.file("User/Online/user.json")));
    }

    @Test
    public void aModsFilesMustBeTheAppsOwn() throws Exception {
        assertTrue(phone.refused("android:playMod", mod("Cobalt").put("card", "/sdcard/x")).startsWith("outside"));
        assertTrue(phone.refused("android:playMod", mod("Cobalt").put("boot", phone.file("none").getPath())).contains("files are missing"));
        assertNull(phone.opened());
    }

    @Test
    public void aRoomNeedsAnAccountAndGetsItsRoom() throws Exception {
        final JSONObject ask = mod("x").put("room", Phone.json("host", true, "game", "g"));
        phone.call("android:playRoom", ask);
        final Intent game = phone.opened();
        assertEquals("g", new JSONObject(extra(game, DolphinEngine.EXTRA_ROOM)).getString("game"));
        phone.dolphinPlays();
        assertEquals("Dolphin is already open. Close it first.", phone.refused("android:playRoom", ask));
        phone.dolphinClosed();
        phone.call("removePlayKeyFile", new JSONObject());
        assertEquals("Sign in to play Cobalt in a room.", phone.refused("android:playRoom", ask));
        assertNull(phone.opened());
    }

    @Test
    public void aReplayPlaysWhatItsFileSays() throws Exception {
        final File comm = new File(phone.activity.getFilesDir(), "launcher/temp/comm.json");
        comm.getParentFile().mkdirs();
        Files.write(comm.toPath(), "{}".getBytes());
        phone.call("android:playback", Phone.json("comm", comm.getPath()));
        assertEquals(comm.getCanonicalPath(), extra(phone.opened(), DolphinEngine.EXTRA_REPLAY_COMM));
        phone.dolphinPlays();
        phone.dolphinClosed();
        phone.bridge.onLauncherShown();
        final JSONObject closed = phone.events("dolphin_dolphinEvent").get(0);
        assertEquals("playback", closed.getString("dolphinType"));
        assertEquals("playback", closed.getString("instanceId"));
        assertNotNull(phone.refused("android:playback", Phone.json("comm", "/etc/passwd")));
    }

    @Test
    public void thePlayKeyIsKeptAndCompared() throws Exception {
        final JSONObject key = new JSONObject(KEY);
        assertTrue(((JSONObject) phone.call("checkPlayKeyExists", Phone.json("key", key))).getBoolean("exists"));
        phone.call("storePlayKeyFile", Phone.json("key", new JSONObject(KEY).put("playKey", "k2")));
        assertFalse(((JSONObject) phone.call("checkPlayKeyExists", Phone.json("key", key))).getBoolean("exists"));
        assertEquals("k2", new JSONObject(Phone.read(phone.file("User/Online/user.json"))).getString("playKey"));
    }

    @Test
    public void aRunningGamesFilesAreNotRemoved() throws Exception {
        phone.dolphinPlays();
        assertEquals("Close the game first.", phone.refused("removeProjectPlus", new JSONObject()));
        assertEquals("Close the game first.", phone.refused("hardResetDolphin", new JSONObject()));
        assertTrue(phone.file("sd.raw").isFile());
    }

    @Test
    public void aHardResetKeepsTheAccount() throws Exception {
        phone.write("User/Config/Dolphin.ini", "x");
        phone.write("User/Cache/a", "x");
        phone.call("softResetDolphin", new JSONObject());
        assertFalse(phone.file("User/Cache").exists());
        assertTrue(phone.file("User/Config").exists());
        phone.call("hardResetDolphin", new JSONObject());
        assertFalse(phone.file("User/Config").exists());
        assertEquals(KEY, Phone.read(phone.file("User/Online/user.json")));
    }

    /** Android 11, the oldest phone the app installs on, does not name its processor the newer way. */
    @Test
    public void theProcessorsNameIsNotAskedOfAndroid11() {
        final int sdk = Build.VERSION.SDK_INT;
        final String model = Build.SOC_MODEL;
        ReflectionHelpers.setStaticField(Build.class, "SOC_MODEL", "newer phones only");
        try {
            assertTrue(LauncherGame.platform().contains("newer phones only"));
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 30);
            assertFalse(LauncherGame.platform().contains("newer phones only"));
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", sdk);
            ReflectionHelpers.setStaticField(Build.class, "SOC_MODEL", model);
        }
    }

    @Test
    public void aBugReportHasNoSecrets() {
        final String ini = LauncherGame.redactIni("[Online]\nPlayKey = abc\nMusic = True\nSession_Token=def\n[X]\npassword = p");
        assertFalse(ini, ini.contains("abc") || ini.contains("def") || ini.contains("= p\n"));
        assertTrue(ini.contains("Music = True"));
        assertTrue(LauncherGame.unhandledSummary("b\na\nb\n").contains("b  2\na  1\n"));
    }
}
