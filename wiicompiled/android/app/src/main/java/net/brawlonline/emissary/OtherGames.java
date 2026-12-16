package net.brawlonline.emissary;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The Games page's Add game on Android (Brawl Online test build; launcher/src/android/other_games.ts): a disc image the
 * player picks with Android's file picker, kept where it is (its permission persisted, so Dolphin's process opens it
 * after a restart too), and what its header says, as the desktop reads it with DolphinTool (dolphin/mods/disc_info.ts).
 * Read here: ISO and GCM, RVZ and WIA, WBFS and CISO; any other image is added by its file name.
 */
final class OtherGames {
    private OtherGames() {}

    private static final int WII_MAGIC = 0x5D1C9EA3;
    private static final int GC_MAGIC = 0xC2339F3D;

    static void register(LauncherBridge bridge) {
        final Context c = bridge.activity().getApplicationContext();
        bridge.handle("android:pickDisc", p -> {
            final Uri uri = bridge.activity().pickFile();
            if (uri == null) return new JSONObject().put("canceled", true);
            // Before the app keeps it: a file Dolphin can't boot (see seekable) is said now, not when Play fails.
            final String why = unplayable(c, uri);
            if (why != null) throw new IOException(why);
            try {
                c.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException e) {
                throw new IOException("Android didn't let the app keep this file: pick it from your phone's storage.");
            }
            final JSONObject out = new JSONObject().put("canceled", false).put("uri", uri.toString());
            try (Cursor cursor = c.getContentResolver().query(uri, null, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    final int name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    final int size = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (name >= 0) out.put("fileName", cursor.getString(name));
                    if (size >= 0 && !cursor.isNull(size)) out.put("size", cursor.getLong(size));
                }
            }
            final byte[] header = new byte[0x8400];
            int read = 0;
            try (InputStream in = c.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("The file could not be opened.");
                for (int n; read < header.length && (n = in.read(header, read, header.length - read)) > 0; ) read += n;
            }
            final JSONObject disc = discHeader(header, read);
            if (disc != null) {
                out.put("gameId", disc.getString("gameId")).put("title", disc.getString("title"))
                        .put("platform", disc.getString("platform"));
            }
            return out;
        });
        // A game added before: its file still there and readable (a removed SD card or a deleted file is not).
        bridge.handle("android:checkDisc", p -> {
            final String why = unplayable(c, Uri.parse(p.getString("uri")));
            return new JSONObject().put("ok", why == null).put("why", why == null ? JSONObject.NULL : why);
        });
        bridge.handle("android:forgetDisc", p -> {
            try {
                c.getContentResolver().releasePersistableUriPermission(Uri.parse(p.getString("uri")),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
            }
            return new JSONObject().put("success", true);
        });
    }

    /**
     * Why Dolphin couldn't boot this document, or null when it can. Dolphin opens a document as a file descriptor
     * (its ContentHandler) and seeks in it: a cloud file the provider only streams (a pipe: no size) or an empty one
     * can be picked and read from the start here, but not played. Not tried on every provider: a phone's own storage
     * and SD card give a file.
     */
    static String unplayable(Context c, Uri uri) {
        try (ParcelFileDescriptor fd = c.getContentResolver().openFileDescriptor(uri, "r")) {
            if (fd == null) return "That file couldn't be opened.";
            final long size = fd.getStatSize();
            if (size < 0) {
                return "That file isn't on your phone (it's in the cloud, like Google Drive): download it, then add the"
                        + " downloaded file.";
            }
            if (size == 0) return "That file is empty: its download may not have finished.";
            return null;
        } catch (SecurityException | IOException | IllegalArgumentException e) {
            return "That file can't be opened any more (moved or deleted?): add it again.";
        }
    }

    /** The disc header (game ID, title, Wii or GameCube) at the start of the image, by its format; null when unknown. */
    static JSONObject discHeader(byte[] b, int length) throws org.json.JSONException {
        // ISO / GCM: the header itself.
        JSONObject plain = plainHeader(b, 0, length);
        if (plain != null) return plain;
        // RVZ / WIA: header 1 (0x48 bytes), then header 2's disc_type, compression, level and chunk size (16), then
        // a copy of the disc's first 0x80 bytes.
        if (length >= 4 && ((b[0] == 'R' && b[1] == 'V' && b[2] == 'Z') || (b[0] == 'W' && b[1] == 'I' && b[2] == 'A'))
                && b[3] == 1) {
            return plainHeader(b, 0x58, length);
        }
        // WBFS: its first disc's header at 0x200.
        if (length >= 4 && b[0] == 'W' && b[1] == 'B' && b[2] == 'F' && b[3] == 'S') return plainHeader(b, 0x200, length);
        // CISO: a 0x8000 block map, then the disc.
        if (length >= 4 && b[0] == 'C' && b[1] == 'I' && b[2] == 'S' && b[3] == 'O') return plainHeader(b, 0x8000, length);
        return null;
    }

    private static JSONObject plainHeader(byte[] b, int at, int length) throws org.json.JSONException {
        if (at + 0x80 > length) return null;
        final boolean wii = beInt(b, at + 0x18) == WII_MAGIC;
        final boolean gc = beInt(b, at + 0x1C) == GC_MAGIC;
        if (!wii && !gc) return null;
        final String id = new String(b, at, 6, StandardCharsets.US_ASCII);
        if (!id.matches("[A-Z0-9]{6}")) return null;
        int end = at + 0x20;
        while (end < at + 0x80 && b[end] != 0) end++;
        final String title = new String(b, at + 0x20, end - (at + 0x20), StandardCharsets.UTF_8).trim();
        return new JSONObject().put("gameId", id).put("title", title).put("platform", wii ? "wii" : "gamecube");
    }

    private static int beInt(byte[] b, int at) {
        return ((b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16) | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
    }
}
