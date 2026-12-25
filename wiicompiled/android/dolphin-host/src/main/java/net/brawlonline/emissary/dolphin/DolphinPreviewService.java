package net.brawlonline.emissary.dolphin;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import org.dolphinemu.dolphinemu.NativeLibrary;
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig;
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner;

import java.io.File;

/**
 * The Skins page's live preview: a Dolphin without a screen, in a process (":preview") and with a User folder of its own
 * ({@link BrawlOnlineApplication#previewUserDir}), as the desktop's render Dolphin. It plays the comm file's match, and
 * the page shows the picture it serves on 127.0.0.1 (Dolphin's LiveView). The app's PreviewEngine binds it to start it;
 * its process ends with it, and never holds up a game: nothing here is the game's but the card, which is only read.
 */
public class DolphinPreviewService extends Service {
    private static final String TAG = "BrawlOnlinePreview";
    private static final String EXTRA = "net.brawlonline.emissary.dolphin.";
    private static final String DOLPHIN = "Dolphin", GFX = "GFX";
    private static final int BASE = NativeConfig.LAYER_BASE;

    private boolean started;

    @Override
    public IBinder onBind(Intent intent) {
        start(intent);
        return new Binder();
    }

    /** (The release's emulator check starts it as root, with a program that needs no disc.) */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) start(intent);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        Process.killProcess(Process.myPid());
    }

    private void start(Intent intent) {
        if (started) return;
        started = true;
        final String boot = intent.getStringExtra(EXTRA + "BOOT");
        new AfterDirectoryInitializationRunner().runWithoutLifecycle(() -> {
            try {
                Os.setenv("BRAWL_ONLINE_HEADLESS", "1", true);
                Os.setenv("BRAWL_ONLINE_REPLAY_COMM", extra(intent, "REPLAY_COMM"), true);
            } catch (ErrnoException e) {
                Log.e(TAG, "setenv", e);
            }
            final File cache = new File(BrawlOnlineApplication.previewUserDir(this), "Cache");
            //noinspection ResultOfMethodCallIgnored
            new File(cache, "Shaders").mkdirs();
            NativeLibrary.SetCacheDirectory(cache.getPath());
            DolphinPlayActivity.applySettings(extra(intent, "DISC"), extra(intent, "CARD"));
            applySettings(extra(intent, "OVERLAY"), extra(intent, "BACKEND"));
            NativeLibrary.SetIsBooting();
            new Thread(() -> {
                Log.i(TAG, "booting " + boot + " with " + extra(intent, "BACKEND"));
                NativeLibrary.Run(new String[] {boot}, false);
                Log.i(TAG, "ended");
                Process.killProcess(Process.myPid());
            }, "NativeEmulation").start();
        });
    }

    private static String extra(Intent intent, String name) {
        final String value = intent.getStringExtra(EXTRA + name);
        return value == null ? "" : value;
    }

    /** What the desktop gives the previews' Dolphin (netplay_args.rs build_render_dolphin_args and card_overlay_args). */
    private static void applySettings(String overlay, String backend) {
        NativeConfig.setString(BASE, DOLPHIN, "Core", "GFXBackend", backend);
        NativeConfig.setString(BASE, DOLPHIN, "Core", "WiiSDCardList", "");
        NativeConfig.setString(BASE, DOLPHIN, "Core", "WiiSDCardOverlay", overlay);
        NativeConfig.setBoolean(BASE, DOLPHIN, "Core", "WiiSDCardAllowWrites", false);
        // As fast as it goes until the match shows; Dolphin sets full speed itself then (GameplaySession.cpp).
        NativeConfig.setFloat(BASE, DOLPHIN, "Core", "EmulationSpeed", 0f);
        NativeConfig.setString(BASE, DOLPHIN, "DSP", "Backend", "No Audio Output");
        NativeConfig.setBoolean(BASE, DOLPHIN, "Online", "Music", false);
        NativeConfig.setBoolean(BASE, DOLPHIN, "Online", "PotatoMode", false);
        NativeConfig.setBoolean(BASE, DOLPHIN, "Online", "SaveReplays", false);
        NativeConfig.setInt(BASE, GFX, "Settings", "InternalResolution", 1);
        // (Else what is drawn while its shader compiles is missing from the picture.)
        NativeConfig.setInt(BASE, GFX, "Settings", "ShaderCompilationMode", 0);
        NativeConfig.save(BASE);
    }
}
