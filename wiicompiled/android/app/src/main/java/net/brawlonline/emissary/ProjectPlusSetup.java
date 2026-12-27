package net.brawlonline.emissary;

import android.content.Context;
import android.net.ConnectivityManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Project+ for the launcher, as the desktop's start-up install (dolphin/manager.ts installDolphin, getProjectPlus):
 * Project+'s SD card and netplay save template with Brawl Online's plugin ({@link ProjectPlusDownload}), its progress
 * the launcher's own (DOWNLOAD_START, DOWNLOAD_PROGRESS with the phases the Play button names, DOWNLOAD_COMPLETE).
 * One download at a time: a second caller waits for the one running. At start-up only on an unmetered network (the
 * card is 1.7 GB); Play and Settings > Mod Versions' download start it on any.
 */
final class ProjectPlusSetup {
    private static final String TAG = "BrawlOnlineLauncher";
    private static CompletableFuture<Void> running;

    private ProjectPlusSetup() {}

    static boolean ready(Context c) {
        return Online.hasOnlineCard(c) && Online.hasNetplaySave(c);
    }

    static boolean canDownload(Context c) {
        return ProjectPlusDownload.available(c);
    }

    /** At start-up: whether the download may start by itself (an unmetered network). */
    static boolean automatic(Context c) {
        final ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        return cm != null && !cm.isActiveNetworkMetered();
    }

    /** Downloads Project+ unless it is here (or joins the download running); throws why it failed. */
    static void ensure(LauncherBridge bridge) throws Exception {
        final Context c = bridge.context();
        if (ready(c)) return;
        if (!canDownload(c)) throw new IOException("This build of the app cannot download Project+.");
        final CompletableFuture<Void> job;
        boolean mine = false;
        synchronized (ProjectPlusSetup.class) {
            if (running == null || running.isDone()) {
                running = new CompletableFuture<>();
                mine = true;
            }
            job = running;
        }
        if (mine) {
            try {
                download(bridge);
                job.complete(null);
            } catch (Exception e) {
                job.completeExceptionally(e);
            }
        }
        try {
            job.get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e;
        }
    }

    /** Starts the download without waiting (Play): a failure is told as a toast. */
    static void start(LauncherBridge bridge) {
        new Thread(() -> {
            try {
                ensure(bridge);
            } catch (Exception e) {
                Log.w(TAG, "Project+ download", e);
                toast(bridge, "Project+'s download failed: " + e.getMessage());
            }
        }, "pplus-setup").start();
    }

    static boolean downloading() {
        synchronized (ProjectPlusSetup.class) {
            return running != null && !running.isDone();
        }
    }

    private static void download(LauncherBridge bridge) throws Exception {
        final Context c = bridge.context();
        event(bridge, new JSONObject().put("type", "DOWNLOAD_START"));
        final long[] last = {0};
        try {
            final File partial = ProjectPlusDownload.run(c, (text, done, total) -> {
                final long now = SystemClock.elapsedRealtime();
                if (now - last[0] < 250 && total > 0 && done < total) return;
                last[0] = now;
                final String phase = text.startsWith("Putting") ? "prepareSdCard" : "downloadProjectPlus";
                try {
                    event(bridge, new JSONObject().put("type", "DOWNLOAD_PROGRESS").put("progress",
                            new JSONObject().put("current", done).put("total", total).put("phase", phase)));
                } catch (JSONException ignored) {
                }
            }, new AtomicBoolean(false));
            event(bridge, new JSONObject().put("type", "DOWNLOAD_PROGRESS").put("progress",
                    new JSONObject().put("current", 0).put("total", 0).put("phase", "prepareSdCard")));
            ProjectPlusDownload.adoptCard(c, partial);
            if (!ready(c)) throw new IOException("Project+'s card has no Brawl Online plugin.");
            if (DesktopBackend.on(c)) DesktopBackend.place(c, true);
        } finally {
            event(bridge, new JSONObject().put("type", "DOWNLOAD_COMPLETE")
                    .put("dolphinVersion", LauncherGame.versionName(c)));
        }
        toast(bridge, "Project+ is ready.");
    }

    private static void event(LauncherBridge bridge, JSONObject event) throws JSONException {
        bridge.emit("dolphin_dolphinEvent", event.put("dolphinType", "netplay"));
    }

    static void toast(LauncherBridge bridge, String text) {
        bridge.activity().runOnUiThread(() ->
                android.widget.Toast.makeText(bridge.activity(), text, android.widget.Toast.LENGTH_LONG).show());
    }
}
