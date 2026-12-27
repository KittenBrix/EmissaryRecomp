package net.brawlonline.emissary;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.File;
import java.io.IOException;

/** EmissaryRecomp's files before a game: the right codes, and the player's saves out of an online game's way and back. */
@RunWith(RobolectricTestRunner.class)
public class OnlineTest {
    private static final String SAVE = "title/00010000/52534245/data/save.bin";
    private Phone phone;

    @Before
    public void aPhoneReadyForOnline() throws Exception {
        phone = new Phone();
        Card.projectPlus(phone.file("sd.raw"));
        assertTrue(Online.checkCard(phone.activity));
        phone.write("NetplaySave/" + SAVE, "template");
        phone.write("User/Launcher/Project+ Netplay Launcher.dol", "netplay");
        phone.write("User/Online/user.json", "{\"uid\":\"u\",\"playKey\":\"k\"}");
        phone.write("NAND/" + SAVE, "mine");
    }

    private void start(boolean online) throws Exception {
        Online.setEnabled(phone.activity, online);
        Online.prepareLaunch(phone.activity, null);
    }

    private String save() throws Exception {
        return Phone.read(phone.file("NAND/" + SAVE));
    }

    @Test
    public void onlinePlaysOnTheTemplateAndOfflineOnThePlayersSaves() throws Exception {
        start(true);
        assertEquals("template", save());
        assertEquals("online codes", Phone.read(phone.file("Codes/RSBE01.gct")));
        phone.write("NAND/" + SAVE, "played online");
        start(true);
        assertEquals("each online start is a fresh copy", "template", save());
        start(false);
        assertEquals("mine", save());
        assertEquals("offline codes", Phone.read(phone.file("Codes/RSBE01.gct")));
        assertFalse(phone.file("NAND.offline").exists());
        start(false);
        assertEquals("mine", save());
    }

    /** Android may end the app anywhere: whatever was half done, the player's saves come back. */
    @Test
    public void savesSurviveAStartThatWasCutShort() throws Exception {
        // Moved aside, and ended before the copy.
        assertTrue(phone.file("NAND").renameTo(phone.file("NAND.offline")));
        start(false);
        assertEquals("mine", save());
        // Ended within the copy.
        start(true);
        Online.deleteRecursively(phone.file("NAND/title"));
        start(true);
        assertEquals("template", save());
        start(false);
        assertEquals("mine", save());
        // The copy was away, and ended before the saves were back.
        start(true);
        Online.deleteRecursively(phone.file("NAND"));
        start(false);
        assertEquals("mine", save());
    }

    /** The copy is known as one from its first moment on. */
    @Test
    public void aCopyThatFailsIsNeverTakenForThePlayers() throws Exception {
        // A file where the copy needs a folder: the copy stops in the middle.
        Online.deleteRecursively(phone.file("NetplaySave"));
        phone.write("NetplaySave/" + SAVE, "template");
        phone.file("NetplaySave/title/.netplay").mkdirs();
        phone.file("NetplaySave/.netplay-save").mkdirs();
        assertThrows(IOException.class, () -> start(true));
        Online.deleteRecursively(phone.file("NetplaySave/.netplay-save"));
        start(false);
        assertEquals("mine", save());
    }

    @Test
    public void theGameIsToldWhereItsThingsAre() throws Exception {
        phone.write("Config.toml", "[video]\naspect_mode = 0\nother = 1\n");
        start(true);
        final String env = Phone.read(phone.file("launch.env"));
        assertTrue(env.contains("BRAWL_ONLINE_CORE=" + phone.file("User") + "\n"));
        assertTrue(env.contains("BRAWL_ONLINE_BOOT_FILE=" + phone.file("User/Launcher/Project+ Netplay Launcher.dol") + "\n"));
        assertTrue(env.contains("BRAWL_SD_VOLATILE_WRITES=1\n"));
        final String config = Phone.read(phone.file("Config.toml"));
        assertTrue(config, config.contains("widescreen = true") && config.contains("aspect_mode = 1") && config.contains("other = 1"));
        start(false);
        assertFalse(Phone.read(phone.file("launch.env")).contains("BRAWL_ONLINE"));
    }

    @Test
    public void aModPlaysOnlineOnly() throws Exception {
        final File card = Card.make(phone.file("mods/minus/sd.raw"), false, "Minus");
        Card.put(card, "/Minus/RSBE01.GCT", "minus codes");
        Card.put(card, "/Minus/gc.txt", "minus list");
        final Online.Mod mod = new Online.Mod(card, phone.write("mods/minus/boot.dol", "b"), "Minus", "Brawl Minus");
        Online.prepareLaunch(phone.activity, null, mod, null, null);
        assertEquals("minus codes", Phone.read(phone.file("Codes/RSBE01.gct")));
        assertTrue(Phone.read(phone.file("launch.env")).contains("BRAWL_SD_IMAGE=" + card));
        Online.signOut(phone.activity);
        final IOException no = assertThrows(IOException.class, () -> Online.prepareLaunch(phone.activity, null, mod, null, null));
        assertEquals("Brawl Minus plays online only: sign in first", no.getMessage());
    }

    @Test
    public void aCardWithoutThePluginIsForOfflineOnly() throws Exception {
        Card.make(phone.file("sd.raw"), false, "Project+");
        assertFalse(Online.checkCard(phone.activity));
        assertTrue(Online.missing(phone.activity).contains("SD card"));
    }

    @Test
    public void aModsCodesAreFoundAboveItsFolder() throws Exception {
        final File card = Card.make(phone.file("c.raw"), false, "Combo", "rsbe");
        Card.put(card, "/Combo/NETPLAY.GCT", "above");
        try (Fat32Image image = new Fat32Image(card)) {
            assertArrayEquals("above".getBytes(), Online.modCodeset(image, "Combo/rsbe"));
            assertNull(Online.modCodeset(image, "Other"));
        }
        assertEquals("RSBE01:\r\ncodeliststart = 80570000\r\n",
                new String(Online.bootFileGameConfig("\0\1xRSBE01:\r\ncodeliststart = 80570000\r\n\0y".getBytes())));
        assertNull(Online.bootFileGameConfig("nothing".getBytes()));
    }

    @Test
    public void oneSettingChangesAndTheRestStays() {
        assertEquals("[a]\nx = 2\n[b]\nx = 1", Online.setTomlValue("[a]\nx = 1\n[b]\nx = 1", "a", "x", "2"));
        assertEquals("[a]\nx = 1\ny = 2\n\n[b]", Online.setTomlValue("[a]\nx = 1\n\n[b]", "a", "y", "2"));
        assertEquals("[c]\nx = 1\n", Online.setTomlValue("", "c", "x", "1"));
    }

    @Test
    public void launcherSettingsKeepWhatWasChanged() throws Exception {
        final LauncherSettings settings = phone.bridge.settings;
        settings.update(new JSONArray().put(Phone.json("key", "inputDelay", "value", 3)).put(Phone.json("key", "isoPath", "value", null))
                .put(Phone.json("key", "accounts", "value", new JSONObject())));
        final JSONObject saved = new LauncherSettings(phone.activity).get();
        assertEquals(3, saved.getJSONObject("settings").getInt("inputDelay"));
        assertTrue(saved.has("accounts"));
        assertEquals(3, new LauncherSettings(phone.activity).value("inputDelay"));
    }
}
