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
 * libbrawlskins.so into the APK by android.yml. Its endpoints answer here; the game's start asks it for the list of
 * what goes on Project+'s card ({@link #playCards}). A build without the library plays as before it had one.
 *
 * A skin shows in offline games alone. The library sees to that (its lib.rs), not this class.
 */
final class SkinsNative {
    private SkinsNative() {}

    /** The library's calls, from threads of its own. */
    interface Listener {
        void onEvent(String name, String payloadJson);
        void onLog(String level, String line);
    }

    private static native String start(String pathsJson, Listener listener) throws IOException;
    private static native String invoke(String name, String payloadJson) throws IOException;
    private static native String playCards(boolean running) throws IOException;

    /** The page's endpoints (launcher/src/skins/ipc.ts). */
    private static final String[] ENDPOINTS = {
        "skins_slotCount", "skins_preview", "skins_stopPreview", "skins_hdState", "skins_textures", "skins_library",
        "skins_libraryImport", "skins_libraryEnable", "skins_libraryRemove", "skins_builds", "skins_buildOnline",
        "skins_replaceSlots", "skins_replace", "skins_turn", "skins_libraryClear", "skins_libraryPictures",
        "skins_pictureSet", "skins_pictureReset", "skins_picturesMake", "skins_picturesCancel", "skins_disk",
        "skins_clearCache", "skins_listing", "skins_listingDownloads", "skins_aboutMod", "skins_listingItem",
        "skins_listingLook", "skins_listingInstall", "skins_listingCancel", "skins_importLink", "skins_thumbs",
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
        });
        started = true;
        Log.i(LauncherActivity.TAG, "skins: the library started");
    }

    /**
     * The lists Project+ starts with, Dolphin's then EmissaryRecomp's, or null: no skin is on, or they can't be made,
     * and the game starts without. Never stops a game from starting.
     */
    static String[] playCards(Context c) {
        // No library file: no skin was ever brought in, and nothing of this runs.
        if (!new File(c.getFilesDir(), "launcher/skins/library.json").isFile()) return null;
        try {
            final Context app = c.getApplicationContext();
            ready(app);
            final String lists = playCards(LauncherGame.gameRunning(c));
            return lists == null ? null : lists.split("\n");
        } catch (Exception | LinkageError e) {
            Log.w(LauncherActivity.TAG, "the game starts without skins", e);
            LauncherLog.add(c, 'W', "the game starts without skins: " + e.getMessage());
            return null;
        }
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
