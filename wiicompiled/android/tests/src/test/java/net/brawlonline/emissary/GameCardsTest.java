package net.brawlonline.emissary;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowStatFs;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** The games' cards: put together from what is here and what is on the server, and never anything but the right bytes. */
@RunWith(RobolectricTestRunner.class)
public class GameCardsTest {
    private static final int CHUNK = GameCards.CHUNK;
    private static final String HOST = "https://files.example/";

    private Phone phone;
    private File card;
    /** Five chunks and a bit: random, zeros, text, the first again, random, the end. */
    private byte[] want;

    @Before
    public void aCard() throws Exception {
        phone = new Phone();
        phone.running();
        card = phone.file("mods/game/sd.raw");
        assertTrue(card.getParentFile().mkdirs());
        ShadowStatFs.registerStats(card.getParent(), 1 << 20, 1 << 20, 1 << 20);
        want = new byte[5 * CHUNK + 1000];
        final Random random = new Random(7);
        final byte[] one = new byte[CHUNK], other = new byte[CHUNK];
        random.nextBytes(one);
        random.nextBytes(other);
        System.arraycopy(one, 0, want, 0, CHUNK);
        for (int i = 0; i < CHUNK; i++) want[2 * CHUNK + i] = (byte) ("a card's text ".charAt(i % 14));
        System.arraycopy(one, 0, want, 3 * CHUNK, CHUNK);
        System.arraycopy(other, 0, want, 4 * CHUNK, CHUNK);
        Arrays.fill(want, 5 * CHUNK, want.length, (byte) 9);
    }

    private static byte[] sha(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static String hex(byte[] data) throws Exception {
        final StringBuilder s = new StringBuilder();
        for (byte b : sha(data)) s.append(String.format("%02x", b));
        return s.toString();
    }

    private static byte[] deflate(byte[] data, boolean raw) {
        final Deflater d = new Deflater(9, raw);
        d.setInput(data);
        d.finish();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[1 << 16];
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        return out.toByteArray();
    }

    private static JSONObject ref(String name, byte[] file) throws Exception {
        FakeWeb.put(HOST + name, file);
        return Phone.json("url", HOST + name, "bytes", file.length, "sha256", hex(file));
    }

    /** pack.ts's index of `want` and its pack, in two parts, on the server; the call that asks for the card. */
    private JSONObject packed() throws Exception {
        final int chunks = (want.length + CHUNK - 1) / CHUNK;
        final ByteBuffer index = ByteBuffer.allocate(24 + chunks * 28).order(ByteOrder.LITTLE_ENDIAN);
        index.put("BOGI".getBytes()).putInt(1).putInt(CHUNK).putLong(want.length).putInt(chunks);
        final ByteArrayOutputStream pack = new ByteArrayOutputStream();
        final java.util.Map<String, long[]> there = new java.util.HashMap<>();
        for (int i = 0; i < chunks; i++) {
            final byte[] chunk = Arrays.copyOfRange(want, i * CHUNK, Math.min(want.length, (i + 1) * CHUNK));
            index.put(sha(chunk), 0, 16);
            if (Arrays.equals(chunk, new byte[chunk.length])) {
                index.putInt(0).putLong(0);
                continue;
            }
            long[] at = there.get(hex(chunk));
            if (at == null) {
                final byte[] small = deflate(chunk, true);
                final boolean stored = small.length >= chunk.length;
                at = new long[] {pack.size(), stored ? chunk.length | 0x80000000L : small.length};
                pack.write(stored ? chunk : small);
                there.put(hex(chunk), at);
            }
            index.putInt((int) at[1]).putLong(at[0]);
        }
        final byte[] all = pack.toByteArray();
        final int half = CHUNK / 2;  // a piece lies across the parts
        FakeWeb.put(HOST + "pack.0", Arrays.copyOf(all, half));
        FakeWeb.put(HOST + "pack.1", Arrays.copyOfRange(all, half, all.length));
        return Phone.json("job", "j", "file", card.getPath(), "cardBytes", want.length,
                "index", ref("index", deflate(index.array(), false)), "parts", new JSONArray()
                        .put(Phone.json("url", HOST + "pack.0", "bytes", half))
                        .put(Phone.json("url", HOST + "pack.1", "bytes", all.length - half)));
    }

    private void isRight() throws Exception {
        assertArrayEquals(want, Files.readAllBytes(card.toPath()));
    }

    @Test
    public void aCardIsPutTogetherFromItsPack() throws Exception {
        final JSONObject done = (JSONObject) phone.call("android:cardAssemble", packed());
        isRight();
        assertEquals(5, done.getInt("writtenChunks") + done.getInt("keptChunks") - 1);
        final JSONObject last = phone.events("android:cardProgress").get(phone.events("android:cardProgress").size() - 1);
        assertEquals("download", last.getString("phase"));
        assertEquals(last.getLong("total"), last.getLong("done"));
    }

    @Test
    public void onlyWhatIsWrongIsDownloaded() throws Exception {
        final JSONObject ask = packed();
        phone.call("android:cardAssemble", ask);
        final byte[] spoiled = want.clone();
        spoiled[2 * CHUNK + 5] ^= 1;  // the text
        spoiled[CHUNK + 5] = 1;       // the zeros
        Files.write(card.toPath(), spoiled);
        FakeWeb.asked.clear();
        final JSONObject done = (JSONObject) phone.call("android:cardAssemble", ask);
        isRight();
        assertEquals(2, done.getInt("writtenChunks"));
        assertTrue(done.toString(), done.getLong("fetchedBytes") < 2000);
        phone.call("android:cardAssemble", ask);
        assertEquals(0, ((JSONObject) phone.call("android:cardAssemble", ask)).getLong("fetchedBytes"));
    }

    @Test
    public void aDroppedConnectionIsAskedAgain() throws Exception {
        final JSONObject ask = packed();
        final FakeWeb.Page part = FakeWeb.put(HOST + "pack.0", Arrays.copyOf(want, CHUNK / 2));
        part.drops = 2;
        part.dropAfter = 100;
        phone.call("android:cardAssemble", ask);
        isRight();
    }

    @Test
    public void aWrongDownloadIsRefused() throws Exception {
        final JSONObject ask = packed();
        final byte[] bad = Arrays.copyOf(want, CHUNK / 2);
        bad[77] ^= 1;
        FakeWeb.put(HOST + "pack.0", bad);
        assertEquals("A part of the download is not what it should be.", phone.refused("android:cardAssemble", ask));
        ask.getJSONObject("index").put("sha256", "00");
        assertEquals("The game's file list is not what the list of games says.", phone.refused("android:cardAssemble", ask));
    }

    @Test
    public void aServerThatSendsWholeFilesIsNamed() throws Exception {
        final JSONObject ask = packed();
        phone.call("android:cardAssemble", ask);
        final byte[] spoiled = want.clone();
        spoiled[want.length - 1] ^= 1;  // its piece is not where its part begins
        Files.write(card.toPath(), spoiled);
        FakeWeb.pages.get(HOST + "pack.1").noRanges = true;
        assertTrue(phone.refused("android:cardAssemble", ask).contains("partial requests"));
    }

    @Test
    public void nothingIsWrittenOutsideTheAppsFolders() throws Exception {
        for (String path : new String[] {"/sdcard/sd.raw", phone.data() + "/../../../../x", "/etc/passwd"}) {
            assertTrue(phone.refused("android:cardAssemble", packed().put("file", path)).startsWith("outside the app's folders"));
        }
        assertTrue(phone.refused("android:cardAssemble", packed().put("parts",
                new JSONArray().put(Phone.json("url", "file:///etc/passwd", "bytes", 9)))).startsWith("not a web address"));
    }

    /** card_files.ts's list: three pieces of the card (the last in two places) and the zeros, in one pack. */
    private JSONObject byFiles(JSONArray local, boolean download) throws Exception {
        final int[][][] places = {{{0, CHUNK}, {3 * CHUNK, CHUNK}}, {{2 * CHUNK, CHUNK}}, {{4 * CHUNK, CHUNK + 1000}}, {{CHUNK, CHUNK}}};
        final ByteArrayOutputStream list = new ByteArrayOutputStream(), pack = new ByteArrayOutputStream();
        list.write(ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).put("BOGF".getBytes()).putInt(1).putLong(want.length)
                .putInt(1).putInt(places.length).putInt(2 * CHUNK).putInt(2 * CHUNK).array());
        for (int[][] at : places) {
            final byte[] piece = Arrays.copyOfRange(want, at[0][0], at[0][0] + at[0][1]);
            final boolean zero = at[0][0] == CHUNK;
            final byte[] small = zero ? new byte[0] : deflate(piece, true);
            list.write(ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).put(sha(piece), 0, 16).putInt(piece.length)
                    .putShort((short) (zero ? 0xffff : 0)).putShort((short) 0).putInt(small.length).putLong(zero ? 0 : pack.size())
                    .putInt(at.length).array());
            for (int[] run : at) {
                list.write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(1).putLong(run[0]).putInt(run[1]).array());
            }
            pack.write(small);
        }
        final JSONObject ask = Phone.json("job", "f", "file", card.getPath(), "cardBytes", want.length,
                "list", ref("list", deflate(list.toByteArray(), false)), "local", local);
        FakeWeb.put(HOST + "files", pack.toByteArray());
        if (download) {
            ask.put("from", Phone.json("kind", "packs", "packs",
                    new JSONArray().put(Phone.json("url", HOST + "files", "bytes", pack.size()))));
        }
        return ask;
    }

    @Test
    public void aCardIsPutTogetherFromItsFiles() throws Exception {
        final JSONObject done = (JSONObject) phone.call("android:cardAssembleFiles", byFiles(new JSONArray(), true));
        isRight();
        assertEquals(0, done.getInt("missing"));
        assertEquals(want.length, ((JSONObject) phone.call("android:cardAssembleFiles", byFiles(new JSONArray(), true))).getLong("keptBytes"));
    }

    @Test
    public void filesOfAnotherCardAreCopiedNotDownloaded() throws Exception {
        final byte[] other = new byte[3 * CHUNK];
        System.arraycopy(want, 0, other, CHUNK, CHUNK);      // the first piece, elsewhere on that card
        System.arraycopy(want, 2 * CHUNK, other, 0, CHUNK);  // the text
        final File here = phone.write("mods/other/sd.raw", other);
        final JSONArray local = new JSONArray().put(Phone.json("path", here.getPath(), "pieces", new JSONArray()
                .put(new JSONArray().put(new JSONArray().put(CHUNK).put(CHUNK)))
                .put(new JSONArray().put(new JSONArray().put(0).put(CHUNK)))));
        // First what is here: one piece is still missing.
        final JSONObject here1 = (JSONObject) phone.call("android:cardAssembleFiles", byFiles(local, false));
        assertEquals(1, here1.getInt("missing"));
        assertEquals(2 * CHUNK, here1.getLong("copiedBytes"));
        final JSONObject done = (JSONObject) phone.call("android:cardAssembleFiles", byFiles(local, true));
        isRight();
        assertEquals(0, done.getLong("copiedBytes"));
        assertArrayEquals("the other card is only read", other, Files.readAllBytes(here.toPath()));
    }

    /** The makers' zip with the launcher and the card in it. */
    private JSONObject zipped(byte[] inZip) throws Exception {
        final byte[] launcher = "the launcher".getBytes();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("Game/readme.txt"));
            zip.write("hello".getBytes());
            zip.putNextEntry(new ZipEntry("Game/Launcher.dol"));
            zip.write(launcher);
            zip.putNextEntry(new ZipEntry("Game/sd.raw"));
            zip.write(inZip);
        }
        final byte[] file = out.toByteArray();
        FakeWeb.put(HOST + "game.zip", file);
        return Phone.json("job", "z", "url", HOST + "game.zip", "zipBytes", file.length, "file", card.getPath(),
                "launcherFile", phone.file("mods/game/Launcher.dol").getPath(), "cardBytes", want.length, "index", packed().getJSONObject("index"),
                "launcherEntry", "Game/Launcher.dol", "launcherBytes", launcher.length, "launcherSha256", hex(launcher),
                "cardEntry", "Game/sd.raw", "name", "Game", "sameRelease", true);
    }

    private void nothingLeftBehind() {
        assertEquals("[Launcher.dol, sd.raw]", Arrays.toString(Arrays.stream(card.getParentFile().list()).sorted().toArray()));
    }

    @Test
    public void aCardComesOutOfItsMakersZip() throws Exception {
        phone.call("android:cardFromZip", zipped(want));
        isRight();
        assertEquals("the launcher", Phone.read(phone.file("mods/game/Launcher.dol")));
        nothingLeftBehind();
        FakeWeb.asked.clear();
        assertEquals(0, ((JSONObject) phone.call("android:cardFromZip", zipped(want))).getLong("fetchedBytes"));
    }

    @Test
    public void aZipsDownloadGoesOnAfterADrop() throws Exception {
        final JSONObject ask = zipped(want);
        // What an earlier try left.
        final byte[] zip = new byte[ask.getInt("zipBytes")];
        final FakeWeb.Page page = FakeWeb.put(HOST + "game.zip", bytesOf(HOST + "game.zip", zip.length));
        phone.call("android:cardFromZip", ask);
        assertTrue(card.delete());
        final String whole = FakeWeb.asked.stream().filter(a -> a.startsWith(HOST + "game.zip")).reduce((a, b) -> b).get();
        final long first = Long.parseLong(whole.split(" ")[1].split("-")[0]);
        Files.write(new File(card.getPath() + ".packed").toPath(), Arrays.copyOfRange(page.body, (int) first, (int) first + 5000));
        FakeWeb.asked.clear();
        phone.call("android:cardFromZip", ask);
        isRight();
        nothingLeftBehind();
        assertTrue(FakeWeb.asked.toString(), FakeWeb.asked.stream().anyMatch(a -> a.contains(" " + (first + 5000) + "-")));
    }

    private static byte[] bytesOf(String url, int length) throws Exception {
        final java.net.URLConnection c = new java.net.URL(url).openConnection();
        final byte[] all = c.getInputStream().readAllBytes();
        assertEquals(length, all.length);
        return all;
    }

    @Test
    public void anotherCardInTheZipIsNotTaken() throws Exception {
        final byte[] mine = "the player's card".getBytes();
        phone.write("mods/game/sd.raw", mine);
        final byte[] wrong = want.clone();
        wrong[9] ^= 1;
        assertEquals("The download at files.example is not the one the list of games names.",
                phone.refused("android:cardFromZip", zipped(wrong)));
        assertArrayEquals("the card that was here stays", mine, Files.readAllBytes(card.toPath()));
        nothingLeftBehind();
    }

    @Test
    public void aFullPhoneIsToldBeforeTheDownload() throws Exception {
        ShadowStatFs.registerStats(card.getParent(), 1 << 20, 10, 10);
        assertTrue(phone.refused("android:cardFromZip", zipped(want)).startsWith("Not enough disk space for Game"));
        assertFalse(card.exists());
    }

    @Test
    public void aCopyIsWholeAndNeverEatsItsOwnFile() throws Exception {
        final File from = phone.write("a/one.raw", want);
        final File to = phone.write("b/two.raw", "older".getBytes());
        phone.call("android:copyFile", Phone.json("from", from.getPath(), "to", to.getPath()));
        assertArrayEquals(want, Files.readAllBytes(to.toPath()));
        phone.refused("android:copyFile", Phone.json("from", from.getPath(), "to", from.getPath()));
        assertArrayEquals(want, Files.readAllBytes(from.toPath()));
    }

    @Test
    public void aCancelledCardStops() throws Exception {
        final JSONObject ask = packed();
        final FakeWeb.Page part = FakeWeb.put(HOST + "pack.0", Arrays.copyOf(want, CHUNK / 2));
        part.drops = 1000;
        phone.bridge.invoke(9000, "android:cardAssemble", ask.toString());
        Phone.until("the download", () -> FakeWeb.asked.stream().anyMatch(a -> a.startsWith(HOST + "pack.0")));
        phone.call("android:cardCancel", Phone.json("job", "j"));
        Phone.until("its end", () -> phone.answered(9000));
        FakeWeb.asked.clear();
        Thread.sleep(1200);
        assertEquals("[]", FakeWeb.asked.toString());
    }
}
