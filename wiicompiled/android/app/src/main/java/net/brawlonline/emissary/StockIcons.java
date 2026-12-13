package net.brawlonline.emissary;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

/**
 * The characters' stock icons for the launcher (profile pictures, the header's account picture, the names in the
 * chats, the leaderboard), taken from the player's own Brawl disc and P+ card as the desktop launcher's
 * src/brawl_assets extractStocks takes them: P+'s StockFaceTex.brres on the card first, then the disc's
 * StockFaceTex_en.brres. They go to files/GameAssets/stocks/&lt;character&gt;.png with a manifest.json shaped as the
 * desktop's asset manifest (game_assets/types.ts GameAssetManifest) with stock icons only, which the launcher
 * reads through gameAssets_getState and loads from ORIGIN/game-asset/ (LauncherActivity.serveAsset). Nothing is
 * shipped: without a disc there are none, and the launcher shows names instead.
 */
final class StockIcons {
    private static final String TAG = "StockIcons";
    private static final int SCHEMA = 1;
    private static final String DISC_FILE = "files/menu/common/StockFaceTex_en.brres";
    private static final String[] CARD_FILES = {
            "Project+/pf/menu/common/StockFaceTex.brres", "Project+/pf/menu/common/StockFaceTex_en.brres"};

    private StockIcons() {}

    // src/brawl_assets/catalog.ts STOCK_CHARACTERS: key, stock id, 1 = P+ only, 2 = disc only.
    private static final Object[][] CHARACTERS = {
            {"mario", 0, 0}, {"donkey_kong", 1, 0}, {"link", 2, 0}, {"samus", 3, 0}, {"yoshi", 4, 0},
            {"kirby", 5, 0}, {"fox", 6, 0}, {"pikachu", 7, 0}, {"luigi", 8, 0}, {"captain_falcon", 9, 0},
            {"ness", 10, 0}, {"bowser", 11, 0}, {"peach", 12, 0}, {"zelda", 13, 0}, {"sheik", 14, 0},
            {"ice_climbers", 15, 0}, {"marth", 16, 0}, {"mr_game_and_watch", 17, 0}, {"falco", 18, 0},
            {"ganondorf", 19, 0}, {"meta_knight", 21, 0}, {"pit", 22, 0}, {"zero_suit_samus", 23, 0},
            {"olimar", 24, 0}, {"lucas", 25, 0}, {"diddy_kong", 26, 0}, {"pokemon_trainer", 27, 2},
            {"mewtwo", 27, 1}, {"charizard", 28, 0}, {"squirtle", 29, 0}, {"ivysaur", 30, 0},
            {"king_dedede", 31, 0}, {"lucario", 32, 0}, {"ike", 33, 0}, {"rob", 34, 0}, {"jigglypuff", 36, 0},
            {"wario", 37, 0}, {"roy", 39, 1}, {"toon_link", 40, 0}, {"knuckles", 42, 1}, {"wolf", 43, 0},
            {"giga_bowser", 44, 1}, {"snake", 45, 0}, {"sonic", 46, 0}, {"wario_man", 66, 1},
    };

    private static final Object LOCK = new Object();
    private static volatile boolean extracting;

    static File dir(Context c) { return new File(GameActivity.dataDir(c), "GameAssets"); }

    /** The launcher's GameAssetsState: READY with the manifest once extracted, EXTRACTING meanwhile, else NONE. */
    static JSONObject state(Context c) throws JSONException {
        final JSONObject manifest = readManifest(c);
        final JSONObject state = new JSONObject();
        if (manifest != null && manifest.optString("stamp").equals(stamp(c))) {
            return state.put("status", "READY").put("manifest", manifest);
        }
        return state.put("status", extracting ? "EXTRACTING" : "NONE").put("manifest", manifest == null ? JSONObject.NULL : manifest);
    }

    /** Whether the icons are missing or older than the disc and card there are now. */
    static boolean stale(Context c) {
        if (!DiscImport.imported(c)) return false;
        final JSONObject manifest = readManifest(c);
        return manifest == null || !manifest.optString("stamp").equals(stamp(c));
    }

    /** Takes the icons off the disc and card (replacing any there are); false when there is no disc. */
    static boolean extract(Context c) throws IOException {
        synchronized (LOCK) {
            if (!DiscImport.imported(c)) return false;
            extracting = true;
            try {
                return extractLocked(c);
            } finally {
                extracting = false;
            }
        }
    }

    private static boolean extractLocked(Context c) throws IOException {
        final Map<String, Texture> card = new HashMap<>(), disc = new HashMap<>();
        final JSONArray warnings = new JSONArray();
        final File cardImage = Online.card(c);
        if (cardImage.isFile()) {
            try (Fat32Image image = new Fat32Image(cardImage)) {
                for (String path : CARD_FILES) {
                    final byte[] b = image.readFile(path);
                    if (b == null) continue;
                    try {
                        card.putAll(textures(b));
                    } catch (RuntimeException e) {
                        warnings.put("stocks: cannot parse sd:" + path + ": " + e.getMessage());
                    }
                    break;
                }
            } catch (IOException e) {
                warnings.put("stocks: cannot read the card: " + e.getMessage());
            }
        }
        final File discFile = new File(GameActivity.gameDir(c), DISC_FILE);
        if (discFile.isFile()) {
            try {
                disc.putAll(textures(Files.readAllBytes(discFile.toPath())));
            } catch (RuntimeException e) {
                warnings.put("stocks: cannot parse disc:" + DISC_FILE + ": " + e.getMessage());
            }
        }
        final File partial = new File(GameActivity.dataDir(c), "GameAssets.partial");
        Online.deleteRecursively(partial);
        final File stocksDir = new File(partial, "stocks");
        if (!stocksDir.mkdirs()) throw new IOException("cannot make " + stocksDir);
        final boolean hasCard = !card.isEmpty();
        try {
            final JSONObject stocks = new JSONObject();
            final JSONArray missing = new JSONArray();
            if (card.isEmpty() && disc.isEmpty()) missing.put("stocks");
            for (Object[] ch : CHARACTERS) {
                final String key = (String) ch[0];
                final int id = (Integer) ch[1], only = (Integer) ch[2];
                if ((only == 1 && !hasCard) || (only == 2 && hasCard)) continue;
                Texture t = only == 2 ? null : card.get(String.format("InfStc.%04d", id * 50 + 1));
                String origin = "sd";
                if (!usable(t) && only != 1) {
                    t = disc.get(String.format("InfStc.%03d", id * 10 + 1));
                    origin = "disc";
                }
                if (!usable(t)) {
                    missing.put("stock:" + key);
                    continue;
                }
                final String file = "stocks/" + key + ".png";
                try {
                    writePng(t, new File(partial, file));
                } catch (RuntimeException e) {
                    warnings.put("stocks: " + key + ": " + e.getMessage());
                    missing.put("stock:" + key);
                    continue;
                }
                stocks.put(key, new JSONObject().put("file", file).put("origin", origin));
            }
            final JSONObject sources = new JSONObject().put("disc", GameActivity.gameDir(c).getAbsolutePath());
            if (cardImage.isFile()) sources.put("sd", cardImage.getAbsolutePath());
            final JSONObject manifest = new JSONObject()
                    .put("schemaVersion", SCHEMA)
                    .put("extractedAt", java.time.Instant.now().toString())
                    .put("sources", sources)
                    .put("textures", new JSONObject())
                    .put("fonts", new JSONObject())
                    .put("stocks", stocks)
                    .put("missing", missing)
                    .put("warnings", warnings)
                    .put("stamp", stamp(c));
            Files.write(new File(partial, "manifest.json").toPath(), manifest.toString().getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, stocks.length() + " stock icons" + (missing.length() > 0 ? ", missing " + missing : ""));
        } catch (JSONException e) {
            Online.deleteRecursively(partial);
            throw new IOException(e);
        }
        final File target = dir(c);
        Online.deleteRecursively(target);
        if (!partial.renameTo(target)) throw new IOException("cannot move the stock icons into place");
        return true;
    }

    /** What the icons were taken from: the disc's and the card's sizes and times (a new one is taken again). */
    private static String stamp(Context c) {
        final File dol = new File(GameActivity.gameDir(c), "sys/main.dol");
        final File card = Online.card(c);
        return SCHEMA + ":" + dol.length() + ":" + dol.lastModified() + ":" + (card.isFile() ? card.length() + ":" + card.lastModified() : "-");
    }

    private static JSONObject readManifest(Context c) {
        final File f = new File(dir(c), "manifest.json");
        if (!f.isFile()) return null;
        try {
            return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    /** A file of the icons' folder for game-asset/&lt;rel&gt;: null outside it. */
    static File file(Context c, String rel) {
        try {
            final File base = dir(c).getCanonicalFile();
            final File f = new File(base, rel).getCanonicalFile();
            return f.getPath().startsWith(base.getPath() + File.separator) && f.isFile() ? f : null;
        } catch (IOException e) {
            return null;
        }
    }

    // ---- BRRES, TEX0, PLT0 (src/brawl_assets/formats/brres.ts, gx.ts) ----

    private static final class Texture {
        int width, height, format;
        byte[] buf;
        int pixels;
        int palFormat = -1, palCount, palData;
        byte[] palBuf;
    }

    private static boolean usable(Texture t) {
        return t != null && t.width >= 16 && t.height >= 16;
    }

    private static int u16(byte[] b, int o) { return ((b[o] & 0xff) << 8) | (b[o + 1] & 0xff); }
    private static int s32(byte[] b, int o) { return (b[o] << 24) | ((b[o + 1] & 0xff) << 16) | ((b[o + 2] & 0xff) << 8) | (b[o + 3] & 0xff); }

    private static String tag(byte[] b, int o) {
        if (o < 0 || o + 4 > b.length) return "";
        return new String(b, o, 4, StandardCharsets.ISO_8859_1);
    }

    private static String name(byte[] b, int o) {
        if (o <= 0 || o >= b.length) return "";
        int end = o;
        while (end < b.length && b[end] != 0) end++;
        return new String(b, o, end - o, StandardCharsets.ISO_8859_1);
    }

    /** {name, absolute offset} of a resource index group's entries, past its root entry. */
    private static String[][] group(byte[] b, int at) {
        final int count = s32(b, at + 4);
        if (count < 0 || count > 4096) throw new IllegalArgumentException("bad group");
        final String[][] out = new String[count][];
        for (int i = 1; i <= count; i++) {
            final int e = at + 8 + i * 16;
            out[i - 1] = new String[]{name(b, at + s32(b, e + 8)), String.valueOf(at + s32(b, e + 12))};
        }
        return out;
    }

    /** The TEX0s of a BRRES by name, each with its same-named PLT0. */
    private static Map<String, Texture> textures(byte[] b) {
        if (!tag(b, 0).equals("bres")) throw new IllegalArgumentException("not a BRRES");
        final int root = u16(b, 0x0c);
        if (!tag(b, root).equals("root")) throw new IllegalArgumentException("no root section");
        final Map<String, Texture> tex = new HashMap<>();
        final Map<String, int[]> pal = new HashMap<>();
        for (String[] folder : group(b, root + 8)) {
            for (String[] f : group(b, Integer.parseInt(folder[1]))) {
                final int o = Integer.parseInt(f[1]);
                final String t = tag(b, o);
                if (t.equals("TEX0")) {
                    final Texture x = new Texture();
                    x.buf = b;
                    x.pixels = o + s32(b, o + 0x10);
                    x.width = u16(b, o + 0x1c);
                    x.height = u16(b, o + 0x1e);
                    x.format = s32(b, o + 0x20);
                    tex.put(f[0], x);
                } else if (t.equals("PLT0")) {
                    pal.put(f[0], new int[]{o + s32(b, o + 0x10), s32(b, o + 0x18), u16(b, o + 0x1c)});
                }
            }
        }
        for (Map.Entry<String, Texture> e : tex.entrySet()) {
            final int[] p = pal.get(e.getKey());
            if (p == null) continue;
            final Texture x = e.getValue();
            x.palBuf = b;
            x.palData = p[0];
            x.palFormat = p[1];
            x.palCount = p[2];
        }
        return tex;
    }

    private static int c3(int v) { return (v << 5) | (v << 2) | (v >> 1); }
    private static int c4(int v) { return (v << 4) | v; }
    private static int c5(int v) { return (v << 3) | (v >> 2); }
    private static int c6(int v) { return (v << 2) | (v >> 4); }
    private static int argb(int a, int r, int g, int b) { return (a << 24) | (r << 16) | (g << 8) | b; }

    private static int color(int format, int v) {
        switch (format) {
            case 0: return argb(v >> 8, v & 0xff, v & 0xff, v & 0xff);  // IA8
            case 1: return argb(255, c5((v >> 11) & 0x1f), c6((v >> 5) & 0x3f), c5(v & 0x1f));  // RGB565
            case 2:  // RGB5A3
                return (v & 0x8000) != 0
                        ? argb(255, c5((v >> 10) & 0x1f), c5((v >> 5) & 0x1f), c5(v & 0x1f))
                        : argb(c3((v >> 12) & 7), c4((v >> 8) & 0xf), c4((v >> 4) & 0xf), c4(v & 0xf));
            default: throw new IllegalArgumentException("palette format " + format);
        }
    }

    /** Mip 0 of a C4 or C8 texture as ARGB pixels, row by row. */
    private static int[] decode(Texture t) {
        if (t.format != 8 && t.format != 9) throw new IllegalArgumentException("texture format " + t.format);
        if (t.palFormat < 0) throw new IllegalArgumentException("no palette");
        final int[] pal = new int[t.palCount];
        for (int n = 0; n < pal.length; n++) pal[n] = color(t.palFormat, u16(t.palBuf, t.palData + n * 2));
        final boolean c4 = t.format == 8;
        final int bw = 8, bh = c4 ? 8 : 4;
        final int bx = (t.width + bw - 1) / bw, by = (t.height + bh - 1) / bh;
        if (t.pixels + (long) bx * by * 32 > t.buf.length) throw new IllegalArgumentException("short texture");
        final int[] out = new int[t.width * t.height];
        int src = t.pixels;
        for (int y0 = 0; y0 < by; y0++) {
            for (int x0 = 0; x0 < bx; x0++, src += 32) {
                for (int n = 0; n < bw * bh; n++) {
                    final int v = t.buf[src + (c4 ? n >> 1 : n)] & 0xff;
                    final int idx = c4 ? ((n & 1) == 0 ? v >> 4 : v & 0x0f) : v;
                    final int x = x0 * bw + n % bw, y = y0 * bh + n / bw;
                    if (x < t.width && y < t.height) out[y * t.width + x] = idx < pal.length ? pal[idx] : 0;
                }
            }
        }
        return out;
    }

    private static void writePng(Texture t, File file) throws IOException {
        final Bitmap bitmap = Bitmap.createBitmap(decode(t), t.width, t.height, Bitmap.Config.ARGB_8888);
        try (FileOutputStream out = new FileOutputStream(file)) {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new IOException("cannot write " + file);
        } finally {
            bitmap.recycle();
        }
    }
}
