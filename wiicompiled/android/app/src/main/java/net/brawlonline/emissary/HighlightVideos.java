package net.brawlonline.emissary;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Highlight videos on a phone (test build): the app's Dolphin renders them as the desktop's render Dolphin does (the
 * comm file's `render` mode, ClipRecorder with ClipEncoderAndroid.cpp: frame-exact, with the game's sound) into the
 * launcher's folder; the launcher's render queue (brawlonline.net launcher src/android/highlights.ts) then asks for
 * `android:saveVideo {path, name}`, which puts the file in Movies/Brawl Online (MediaStore: no storage permission),
 * deletes the app's copy, and posts a notification that opens it.
 */
final class HighlightVideos {
    private static final String TAG = "BrawlOnlineVideo";

    private HighlightVideos() {}

    static void register(LauncherBridge bridge) {
        final Context c = bridge.context();
        bridge.handle("android:saveVideo", p -> {
            final File file = new File(p.getString("path")).getCanonicalFile();
            if (!file.getPath().startsWith(c.getFilesDir().getCanonicalPath() + File.separator)) {
                throw new SecurityException("the video is outside the app's files");
            }
            final Uri uri = save(c, file, p.optString("name", file.getName()));
            return new JSONObject().put("uri", uri.toString()).put("folder", "Movies/Brawl Online");
        });
    }

    static Uri save(Context c, File file, String name) throws Exception {
        String display = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (display.isEmpty()) display = "Brawl Online highlights";
        if (!display.toLowerCase().endsWith(".mp4")) display += ".mp4";
        final ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, display);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Brawl Online");
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        final ContentResolver cr = c.getContentResolver();
        final Uri uri = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (uri == null) throw new IllegalStateException("no place in Movies for the video");
        try (InputStream in = new FileInputStream(file); OutputStream out = cr.openOutputStream(uri)) {
            if (out == null) throw new IllegalStateException("cannot write to Movies");
            final byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        } catch (Exception e) {
            cr.delete(uri, null, null);
            throw e;
        }
        final ContentValues done = new ContentValues();
        done.put(MediaStore.Video.Media.IS_PENDING, 0);
        cr.update(uri, done, null, null);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
        Log.i(TAG, "saved " + display + " to Movies/Brawl Online");
        notifySaved(c, uri, display);
        return uri;
    }

    private static void notifySaved(Context c, Uri uri, String name) {
        LauncherNotifications.channels(c);
        final Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        final Notification n = new Notification.Builder(c, LauncherNotifications.CHANNEL_RECORDING)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("Highlight video saved")
                .setContentText(name + " · Movies/Brawl Online")
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(c, name.hashCode(), view,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .build();
        final NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.notify("video-" + name, 7303, n);
    }
}
