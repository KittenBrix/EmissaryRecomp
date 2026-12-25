package net.brawlonline.emissary;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Skins page's live preview: a second Dolphin without a screen (dolphin-host's DolphinPreviewService, in the process
 * ":preview"), started and closed by the page's backend ({@link SkinsNative}). A game that starts closes it first
 * (LauncherGame.markStarted, DolphinEngine's screens): it never runs beside one. Its picture reaches the page through
 * {@link LiveStream}.
 */
final class PreviewEngine {
    private PreviewEngine() {}

    private static final String SERVICE = "net.brawlonline.emissary.dolphin.DolphinPreviewService";
    private static final String EXTRA = "net.brawlonline.emissary.dolphin.";
    private static final String PROCESS = ":preview";
    /** What {@link #state} answers: not started or closed from here, running, or gone by itself (it crashed). */
    static final int CLOSED = 0, OPEN = 1, DIED = 2;

    private static volatile int state = CLOSED;
    private static Context context;
    private static ServiceConnection connection;

    static int state() { return state; }

    /** dolphin-host's BrawlOnlineApplication.previewUserDir: its own settings, saves and shaders. */
    static File userDir(Context c) { return new File(c.getFilesDir(), "launcher/preview/User"); }

    /**
     * Starts it with the match of `comm`, the card seen through `overlay`; null, or why not. `otherDriver`: with the
     * graphics driver the player's games don't use (the usual one failed).
     */
    static String open(Context c, String comm, String overlay, boolean otherDriver) {
        try {
            if (!DolphinEngine.available(c)) return "This build of the app has no Dolphin.";
            if (LauncherGame.startingOrRunning(c)) return "Close the game first.";
            close();
            DolphinEngine.prepare(c);
            prepare(c);
            return bind(c.getApplicationContext(), new Intent().setClassName(c, SERVICE)
                    .putExtra(EXTRA + "BOOT", DolphinEngine.netplayLauncher(c).getAbsolutePath())
                    .putExtra(EXTRA + "DISC", new File(GameActivity.gameDir(c), "sys/main.dol").getAbsolutePath())
                    .putExtra(EXTRA + "CARD", Online.card(c).getAbsolutePath())
                    .putExtra(EXTRA + "OVERLAY", overlay)
                    .putExtra(EXTRA + "REPLAY_COMM", comm)
                    .putExtra(EXTRA + "BACKEND", vulkan(c) != otherDriver ? "Vulkan" : "OGL"));
        } catch (IOException | RuntimeException e) {
            Log.w(LauncherActivity.TAG, "preview", e);
            return e.getMessage() == null ? "The preview could not start." : e.getMessage();
        }
    }

    private static synchronized String bind(Context c, Intent service) {
        // (Looked at again with the lock held: a game that starts from here on closes this one.)
        if (LauncherGame.startingOrRunning(c)) return "Close the game first.";
        final ServiceConnection mine = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {}
            @Override public void onServiceDisconnected(ComponentName name) { died(this); }
            @Override public void onBindingDied(ComponentName name) { died(this); }
        };
        if (!c.bindService(service, mine, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT)) {
            c.unbindService(mine);
            return "The preview could not start.";
        }
        context = c;
        connection = mine;
        state = OPEN;
        return null;
    }

    /** Its process is gone, not by {@link #close}: unbound, or Android would start it again. */
    private static synchronized void died(ServiceConnection which) {
        if (which != connection) return;
        Log.w(LauncherActivity.TAG, "preview: its process ended by itself");
        context.unbindService(which);
        connection = null;
        state = DIED;
    }

    /** Ends it, its process gone when this returns. Nothing to do when none runs. */
    static synchronized void close() {
        state = CLOSED;
        if (connection == null) return;
        context.unbindService(connection);
        connection = null;
        final ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        for (int i = 0; i < 40; i++) {
            boolean up = false;
            final java.util.List<ActivityManager.RunningAppProcessInfo> all = am.getRunningAppProcesses();
            for (ActivityManager.RunningAppProcessInfo info : all == null ? new java.util.ArrayList<ActivityManager.RunningAppProcessInfo>() : all) {
                if (!info.processName.endsWith(PROCESS)) continue;
                up = true;
                android.os.Process.killProcess(info.pid);
            }
            if (!up) return;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Saves as a new install has them, each time: the last one was killed, and this one must not ask for a save file. */
    private static void prepare(Context c) throws IOException {
        final File user = userDir(c);
        Online.deleteRecursively(new File(user, "Wii"));
        final File template = new File(Online.netplaySave(c), "title/00010000/52534245");
        if (template.isDirectory()) Online.copyTree(template, new File(user, "Wii/title/00010000/52534245"));
        final File save = new File(user, "NetplaySave");
        if (!save.isDirectory() && Online.hasNetplaySave(c)) Online.copyTree(Online.netplaySave(c), save);
    }

    private static final Pattern BACKEND = Pattern.compile("(?m)^\\s*GFXBackend\\s*=\\s*Vulkan\\s*$");

    /** Whether the player's Dolphin draws with Vulkan (its default on Android is OpenGL). */
    private static boolean vulkan(Context c) {
        try {
            final File ini = new File(Online.userDir(c), "Config/Dolphin.ini");
            final Matcher m = BACKEND.matcher(new String(Files.readAllBytes(ini.toPath()), StandardCharsets.UTF_8));
            return m.find();
        } catch (IOException e) {
            return false;
        }
    }
}
