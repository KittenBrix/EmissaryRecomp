package net.brawlonline.emissary;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.List;

/**
 * The Skins page's backend: the desktop launcher's own (Rust, brawlonline.net launcher/src-tauri/android), built as
 * libbrawlskins.so into the APK by android.yml. Its endpoints answer here, those of the page's stages, music and
 * texture packs too; the game's start asks it for the list of what goes on Project+'s card ({@link #playCards}). A
 * build without the library plays as before it had one.
 *
 * What of this shows online is the library's to decide (its lib.rs), not this class's.
 */
final class SkinsNative {
    private SkinsNative() {}

    /** The library's calls, from threads of its own. */
    interface Listener {
        void onEvent(String name, String payloadJson);
        void onLog(String level, String line);
        /** The live preview ({@link PreviewEngine}): null, or why it can't start. */
        String previewOpen(String comm, String overlay, boolean otherDriver);
        int previewState();
        void previewClose();
    }

    private static native String start(String pathsJson, Listener listener) throws IOException;
    private static native String invoke(String name, String payloadJson) throws IOException;
    private static native String playCards(boolean running) throws IOException;

    /** The page's endpoints (launcher/src/skins/ipc.ts, music/ipc.ts, stages/ipc.ts). */
    private static final String[] ENDPOINTS = {
        "skins_slotCount", "skins_preview", "skins_stopPreview", "skins_hdState", "skins_textures", "skins_library",
        "skins_libraryImport", "skins_libraryEnable", "skins_libraryRemove", "skins_builds", "skins_buildOnline",
        "skins_replaceSlots", "skins_replace", "skins_turn", "skins_libraryClear", "skins_libraryPictures",
        "skins_pictureSet", "skins_pictureReset", "skins_picturesMake", "skins_picturesCancel", "skins_disk",
        "skins_clearCache", "skins_listing", "skins_listingDownloads", "skins_aboutMod", "skins_listingItem",
        "skins_listingLook", "skins_listingInstall", "skins_listingCancel", "skins_importLink", "skins_thumbs",
        "skins_hdInstall", "skins_hdCancel", "skins_hdRemove", "skins_textureSet", "skins_textureRemove",
        "music_state", "music_change", "music_undo", "music_art", "music_import", "music_song", "music_lastStock",
        "music_remove", "music_playlist", "music_play", "music_listing", "music_install", "music_start",
        "music_volume", "music_stop",
        "stages_library", "stages_turn", "stages_remove", "stages_listing", "stages_item", "stages_look",
        "stages_install", "stages_cancel", "stages_preview",
    };

    private static final String WEBSITE = "https://brawlonline.net";
    private static boolean started;
    /** The launcher on screen now (one started again after its page's renderer went is another). */
    private static volatile LauncherBridge bridge;

    static void register(LauncherBridge b) {
        bridge = b;
        for (String name : ENDPOINTS) {
            b.handle(name, p -> {
                ready(b.context());
                return new JSONTokener(invoke(name, p.toString())).nextValue();
            });
        }
        // Files to bring in (the page's Import and a picture of the player's own): copied to the app's cache, as a
        // picked document has no path the library can read.
        b.handle("android:pickSkinFiles", p -> new JSONObject().put("paths", pick(b, p.optBoolean("pictures"))));
    }

    private static synchronized void ready(Context c) throws Exception {
        if (started) return;
        try {
            System.loadLibrary("brawlskins");
        } catch (UnsatisfiedLinkError e) {
            Log.w(LauncherActivity.TAG, "skins", e);
            throw new IOException("This build of the app has no skins.");
        }
        final JSONObject paths = new JSONObject()
                .put("userData", new File(c.getFilesDir(), "launcher").getAbsolutePath())
                .put("card", Online.card(c).getAbsolutePath())
                .put("disc", GameActivity.gameDir(c).getAbsolutePath())
                .put("onlineDir", new File(Online.userDir(c), "Online").getAbsolutePath())
                .put("assets", StockIcons.dir(c).getAbsolutePath())
                .put("website", WEBSITE);
        start(paths.toString(), new Listener() {
            @Override
            public void onEvent(String name, String payloadJson) {
                final LauncherBridge b = bridge;
                if (b != null) b.emit(name, payloadJson);
            }

            @Override
            public void onLog(String level, String line) {
                Log.i(LauncherActivity.TAG, "skins " + level + ": " + line);
                if (level.equals("error") || level.equals("warn")) LauncherLog.add(c, 'W', "skins: " + line);
            }

            @Override
            public String previewOpen(String comm, String overlay, boolean otherDriver) {
                return PreviewEngine.open(c, comm, overlay, otherDriver);
            }

            @Override
            public int previewState() {
                return PreviewEngine.state();
            }

            @Override
            public void previewClose() {
                PreviewEngine.close();
            }
        });
        started = true;
        Log.i(LauncherActivity.TAG, "skins: the library started");
    }

    /** What Project+ starts with ({@link #playCards}): files, each null for none. */
    static final class Cards {
        /** Dolphin's list ([Core] WiiSDCardList) and EmissaryRecomp's (BRAWL_SD_CARD_LIST) of what goes on the card. */
        String dolphin, recomp;
        /** EmissaryRecomp's list of the texture packs' folders (BRAWL_TEXTURE_FOLDERS); Dolphin finds them itself. */
        String textures;
    }

    /** Whether anything was ever brought in: a skin, a stage, a song or a change to the music, or textures. */
    private static boolean used(Context c) {
        final File launcher = new File(c.getFilesDir(), "launcher");
        for (String kept : new String[] {"skins/library.json", "stages/library.json", "music"}) {
            if (new File(launcher, kept).exists()) return true;
        }
        final String[] textures = new File(Online.userDir(c), "Load/Textures").list();
        return textures != null && textures.length > 0;
    }

    /** With nothing in it: nothing is on, or it can't be made and the game starts without. Never stops a game's start. */
    static Cards playCards(Context c) {
        final Cards cards = new Cards();
        if (!used(c)) return cards;
        try {
            final Context app = c.getApplicationContext();
            ready(app);
            final String lists = playCards(LauncherGame.gameRunning(c));
            if (lists == null) return cards;
            final String[] files = lists.split("\n", -1);
            cards.dolphin = files[0].isEmpty() ? null : files[0];
            cards.recomp = files[1].isEmpty() ? null : files[1];
            cards.textures = files[2].isEmpty() ? null : files[2];
        } catch (Exception | LinkageError e) {
            Log.w(LauncherActivity.TAG, "the game starts without skins", e);
            LauncherLog.add(c, 'W', "the game starts without skins: " + e.getMessage());
        }
        return cards;
    }

    private static JSONArray pick(LauncherBridge b, boolean pictures) throws Exception {
        final Context c = b.context();
        final List<Uri> uris = b.activity().pickFiles(pictures ? "image/*" : "*/*", !pictures);
        final File folder = new File(c.getCacheDir(), "skins-import");
        Online.deleteRecursively(folder);
        final JSONArray paths = new JSONArray();
        for (int i = 0; i < uris.size(); i++) {
            // (Each in a folder of its own: two may have one name, which says the skin's costume and is kept.)
            final File to = new File(new File(folder, String.valueOf(i)), nameOf(c, uris.get(i)));
            if (!to.getParentFile().mkdirs()) throw new IOException("No room for the file.");
            try (InputStream in = c.getContentResolver().openInputStream(uris.get(i))) {
                if (in == null) throw new IOException("The file can't be read.");
                Files.copy(in, to.toPath());
            }
            paths.put(to.getAbsolutePath());
        }
        return paths;
    }

    /** The document's name, without anything that could leave the folder it goes in. */
    private static String nameOf(Context c, Uri uri) {
        String name = null;
        try (Cursor row = c.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst()) name = row.getString(0);
        }
        if (name == null) name = "";
        name = name.substring(name.lastIndexOf('/') + 1).replace("\0", "");
        return name.isEmpty() || name.equals(".") || name.equals("..") ? "skin" : name;
    }
}
