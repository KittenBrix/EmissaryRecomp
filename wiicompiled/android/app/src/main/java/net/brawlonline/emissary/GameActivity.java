package net.brawlonline.emissary;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import android.util.Log;
import android.os.PowerManager;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.RelativeLayout;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Brawl on Android: SDL's activity running libmain.so (the translated game, its runtime and SDL in
 * one library).
 *
 * <ul>
 * <li>Runtime files (DSP coefficients, Wii bootstrap NAND, CA bundle) travel in the APK's
 * assets/runtime and are unpacked to internal storage once per install or update; the runtime
 * finds them through WIICOMPILED_RUNTIME_DIR.</li>
 * <li>User data (Config.toml, NAND, caches, logs) and the extracted disc (game/sys, game/files)
 * live in Android/data/net.brawlonline.emissary/files, reachable over USB and adb;
 * WIICOMPILED_DATA_DIR.</li>
 * </ul>
 */
public final class GameActivity extends SDLActivity {
    private static final String TAG = "Emissary";
    /** A playback (the launcher's spectate or replays): the comm file the core plays (BRAWL_ONLINE_REPLAY_COMM). */
    static final String EXTRA_REPLAY_COMM = "replayComm";
    /** What goes on Project+'s card with the player's skins (BRAWL_SD_CARD_LIST, SkinsNative.playCards). */
    static final String EXTRA_CARD_LIST = "cardList";
    /** The folders of the player's texture packs (BRAWL_TEXTURE_FOLDERS, SkinsNative.playCards). */
    static final String EXTRA_TEXTURES = "textures";
    /** A mod of Project+ played online (LauncherGame android:playMod): its card, boot file, folder and name. */
    static final String EXTRA_MOD_CARD = "modCard", EXTRA_MOD_BOOT = "modBoot", EXTRA_MOD_FOLDER = "modFolder",
            EXTRA_MOD_NAME = "modName";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        if (!EmissaryPack.available(this)) {
            // The add-on isn't downloaded (the launcher checks before it starts this; a shortcut may not).
            Toast.makeText(this, "EmissaryRecomp isn't downloaded: get it in Brawl Online's Settings > Add-ons.",
                    Toast.LENGTH_LONG).show();
            super.onCreate(savedInstanceState);
            finish();
            return;
        }
        final String modCard = getIntent().getStringExtra(EXTRA_MOD_CARD);
        final Online.Mod mod = modCard == null ? null : new Online.Mod(new File(modCard),
                new File(getIntent().getStringExtra(EXTRA_MOD_BOOT)), getIntent().getStringExtra(EXTRA_MOD_FOLDER),
                getIntent().getStringExtra(EXTRA_MOD_NAME));
        try {
            prepareRuntime(this);
            writeConfig(this);
            // Read by runtime/src/platform/host_platform.cpp before anything else starts.
            Os.setenv("WIICOMPILED_RUNTIME_DIR", runtimeDir(this).getAbsolutePath(), true);
            Os.setenv("WIICOMPILED_DATA_DIR", dataDir(this).getAbsolutePath(), true);
            // Brawl Online: the online card's codes, the netplay save, the core's User folder (or none, offline).
            Online.prepareLaunch(this, getIntent().getStringExtra(EXTRA_REPLAY_COMM), mod,
                    getIntent().getStringExtra(EXTRA_CARD_LIST), getIntent().getStringExtra(EXTRA_TEXTURES));
        } catch (Exception e) {
            Log.e(TAG, "could not prepare the game's files", e);
            Toast.makeText(this, "Could not prepare the game's files: " + e.getMessage(), Toast.LENGTH_LONG).show();
            if (mod != null) {
                // Not a mod on P+'s card and codes: no game.
                super.onCreate(savedInstanceState);
                finish();
                return;
            }
        }
        // Before the game's first socket: it stays on the network it starts on, and changes are logged.
        NetworkWatch.start(this);
        if (savedInstanceState == null) GamePerformance.warnIfHot(this);
        if (!new File(gameDir(this), "sys/main.dol").isFile()) {
            Toast.makeText(this, "No extracted Brawl disc in " + gameDir(this), Toast.LENGTH_LONG).show();
        }
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        requestFastDisplay();
        // The on-screen GameCube controller (TouchControls: shown while the settings' control device is Touch; its
        // own setting): over the game in landscape, under it in portrait, where the game takes the top third. Never in a
        // playback (a replay, a spectated game): nothing plays, so the game has the whole screen.
        final boolean playback = getIntent().getStringExtra(EXTRA_REPLAY_COMM) != null;
        if (!playback && !mBrokenLibraries && mLayout != null && mSurface != null) {
            mLayout.addView(new TouchControls(this, mSurface), new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            mLayout.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                    fitSurface(right - left, bottom - top));
        }
        if (playback && !mBrokenLibraries) MenuButton.add(this, GameActivity::openMenu);
        // The system Back (button or gesture) opens and works the game's options menu (settings_overlay.cpp takes SDL's
        // AC_BACK as Escape). From Android 13, with predictive back, the system hands Back to a callback instead of
        // sending the activity a key (Android 17 calls it a key gesture), so SDL never saw it: the callback sends one.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !mBrokenLibraries) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> {
                // As Escape: a KEYCODE_BACK sent this way never reached the game (Galaxy S24 Ultra, Android 16), and
                // Escape is the same thing to the menu (open, back, cancel the mapping wizard).
                Log.i(TAG, "system Back: sent to the game as Escape");
                openMenu();
            });
        }
    }

    /** Opens the game's options menu, or goes back in it. */
    private static void openMenu() {
        SDLActivity.onNativeKeyDown(KeyEvent.KEYCODE_ESCAPE);
        SDLActivity.onNativeKeyUp(KeyEvent.KEYCODE_ESCAPE);
    }

    /**
     * The display at its fastest refresh, and the CPU and GPU clocks kept steady (bug reports #640, #655: choppy at a
     * steady 60/120 on the FPS counter). Nothing asked for a refresh rate, so One UI's adaptive refresh ran the game at
     * 60 Hz: with frame interpolation at 120 every other inserted frame was dropped, unevenly, and motion juddered.
     */
    private void requestFastDisplay() {
        try {
            final Display display = getWindowManager().getDefaultDisplay();
            final Display.Mode current = display.getMode();
            final Display.Mode best = fastestEvenMode(display.getSupportedModes(), current);
            final WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.preferredDisplayModeId = best.getModeId();
            lp.preferredRefreshRate = best.getRefreshRate();
            getWindow().setAttributes(lp);
            if (mSurface != null && mSurface.getHolder().getSurface() != null
                    && mSurface.getHolder().getSurface().isValid()) {
                mSurface.getHolder().getSurface().setFrameRate(best.getRefreshRate(),
                        Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
            }
            final PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isSustainedPerformanceModeSupported()) {
                getWindow().setSustainedPerformanceMode(true);
            }
            Log.i(TAG, "display: asked for " + best.getRefreshRate() + " Hz (was " + current.getRefreshRate() + " Hz)");
        } catch (RuntimeException e) {
            Log.w(TAG, "could not set the display's refresh rate", e);
        }
    }

    /**
     * The fastest mode at the screen's resolution whose refresh is a multiple of 60 Hz: the game's frames are 60 a
     * second (or 120, 180, 240 with frame interpolation), so each shows for the same number of refreshes. A 90, 144
     * or 165 Hz mode shows some frames longer than others (judder); 120 Hz is taken over 144 Hz, and 60 Hz over 90 Hz.
     * None at a multiple of 60: the fastest, as before.
     */
    static Display.Mode fastestEvenMode(Display.Mode[] modes, Display.Mode current) {
        Display.Mode even = null;
        Display.Mode fastest = current;
        for (Display.Mode m : modes) {
            if (m.getPhysicalWidth() != current.getPhysicalWidth() || m.getPhysicalHeight() != current.getPhysicalHeight()) {
                continue;
            }
            if (m.getRefreshRate() > fastest.getRefreshRate()) fastest = m;
            if (evenFor60(m.getRefreshRate()) && (even == null || m.getRefreshRate() > even.getRefreshRate())) even = m;
        }
        return even != null ? even : fastest;
    }

    /** A refresh rate that is a whole multiple of 60 Hz (59.94 and 119.88 count: a panel's rate is rarely exact). */
    static boolean evenFor60(float hz) {
        final float times = hz / 60f;
        return Math.round(times) >= 1 && Math.abs(times - Math.round(times)) < 0.02f;
    }

    /** SDL is linked into libmain.so, so that one library is all there is to load. */
    @Override
    protected String[] getLibraries() {
        return new String[] {"main"};
    }

    /** EmissaryRecomp's program: the downloaded pack's (EmissaryPack), or a development APK's own. */
    @Override
    public void loadLibraries() {
        if (EmissaryPack.bundled(this)) {
            super.loadLibraries();
            return;
        }
        final File program = EmissaryPack.program(this);
        if (program == null) throw new UnsatisfiedLinkError("EmissaryRecomp is not downloaded (Settings > Add-ons)");
        System.load(program.getAbsolutePath());
    }

    @Override
    protected String getMainSharedObject() {
        if (EmissaryPack.bundled(this)) return super.getMainSharedObject();
        final File program = EmissaryPack.program(this);
        return program != null ? program.getAbsolutePath() : super.getMainSharedObject();
    }

    /**
     * Landscape or portrait, as the phone is held (within its rotation lock). SDL would pick from the window's
     * size (always landscape); the manifest's fullUser is what this keeps.
     */
    @Override
    public void setOrientationBis(int w, int h, boolean resizable, String hint) {
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_FULL_USER);
    }

    /** Portrait: the game's surface is the screen's top third (the touch controls take the rest); landscape, all. */
    private void fitSurface(int width, int height) {
        if (width <= 0 || height <= 0) return;
        final int surfaceHeight = TouchControls.isPortrait(width, height)
                ? TouchControls.portraitGameHeight(height) : ViewGroup.LayoutParams.MATCH_PARENT;
        final ViewGroup.LayoutParams current = mSurface.getLayoutParams();
        if (current != null && current.width == ViewGroup.LayoutParams.MATCH_PARENT && current.height == surfaceHeight) {
            return;
        }
        // Not inside this layout pass: the next one.
        mLayout.post(() -> {
            final RelativeLayout.LayoutParams params =
                    new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, surfaceHeight);
            params.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            mSurface.setLayoutParams(params);
            Log.i(TAG, "game surface: " + (surfaceHeight > 0 ? "top " + surfaceHeight + " of " + height : "full screen"));
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        GamePerformance.onResume(this);
    }

    @Override
    protected void onPause() {
        GamePerformance.onPause(this);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
        // The surface exists by now (in onCreate it may not yet): its frame rate is set again.
        if (hasFocus && !mBrokenLibraries) requestFastDisplay();
    }

    @Override
    protected void onDestroy() {
        NetworkWatch.stop();
        super.onDestroy();
        if (isFinishing()) {
            // The runtime starts once per process; the next start must get a fresh one.
            Process.killProcess(Process.myPid());
        }
    }

    private void hideSystemBars() {
        getWindow().setDecorFitsSystemWindows(false);
        final WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            controller.hide(WindowInsets.Type.systemBars());
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    // --- files ---------------------------------------------------------------------------------

    /**
     * Where the disc, the cards, saves, settings and logs live: the external files folder (a PC can
     * reach it over USB), or internal storage's files/data once that folder exists. tools/android/
     * device.ps1 fills that one over `adb exec-in run-as` on a phone without root, where files adb
     * pushes to the external folder stay the shell's and the game can't read them. The runtime's
     * fallback (host_platform.cpp AndroidAppDirectory) follows the same rule.
     */
    static File dataDir(Context context) {
        final File internal = new File(context.getFilesDir(), "data");
        final File external = context.getExternalFilesDir(null);
        final File dir = internal.isDirectory() || external == null ? internal : external;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    static File gameDir(Context context) { return new File(dataDir(context), "game"); }

    /** The runtime's files: the pack's runtime/, or a development APK's assets unpacked (EmissaryPack.runtimeDir). */
    static File runtimeDir(Context context) { return EmissaryPack.runtimeDir(context); }

    /** Points the game at the extracted disc; keeps every other setting of an existing Config.toml. */
    static void writeConfig(Context context) throws IOException {
        final File config = new File(dataDir(context), "Config.toml");
        final String setting = "dvd_root = '" + gameDir(context).getAbsolutePath() + "'";
        String text = readText(config, 1 << 20);
        if (text.matches("(?s).*(^|\\n)dvd_root\\s*=.*")) {
            text = text.replaceAll("(?m)^dvd_root\\s*=.*$", java.util.regex.Matcher.quoteReplacement(setting));
        } else if (text.matches("(?s).*(^|\\n)\\[paths\\]\\s*(\\n.*|$)")) {
            text = text.replaceFirst("(?m)^\\[paths\\]\\s*$", java.util.regex.Matcher.quoteReplacement("[paths]\n" + setting));
        } else {
            text = text + "\n[paths]\n" + setting + "\n";
        }
        text = lowTierResolution(context, text);
        writeText(config, text);
    }

    /**
     * A phone that is new to the app and, by Android's own measure, low-end starts at 720p instead of the runtime's
     * 1080p (resolution_multiplier 1.5; its 2.25 is main.cpp's default), so its first match plays smoothly. Low-end:
     * no media performance class (Android declares one on phones that pass its performance tests: 31 and up) and under
     * 6 GB of memory, or Android's low-RAM flag. Only on the app's first install, only while the player has never set
     * the resolution (the Graphics settings keep every choice), so no phone that updates changes.
     */
    static String lowTierResolution(Context context, String text) {
        if (text.matches("(?s).*(^|\\n)\\s*resolution_multiplier\\s*=.*")) return text;
        try {
            final PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (info.firstInstallTime != info.lastUpdateTime) return text;  // an update: as it was
        } catch (PackageManager.NameNotFoundException e) {
            return text;
        }
        if (!lowTier(context)) return text;
        Log.i(TAG, "a low-end phone's first start: 720p (resolution_multiplier 1.5); Graphics settings change it");
        return Online.setTomlValue(text, "video", "resolution_multiplier", "1.5");
    }

    static boolean lowTier(Context context) {
        final android.app.ActivityManager am =
                (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return false;
        if (am.isLowRamDevice()) return true;
        final android.app.ActivityManager.MemoryInfo mem = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mem);
        return Build.VERSION.MEDIA_PERFORMANCE_CLASS < Build.VERSION_CODES.S && mem.totalMem < 6L * 1000 * 1000 * 1000;
    }

    /** Unpacks assets/runtime when this APK has not done it yet. */
    static void prepareRuntime(Context context) throws IOException {
        if (!EmissaryPack.bundled(context)) return;  // a downloaded pack's runtime/ is already unpacked
        final File dir = runtimeDir(context);
        final File stampFile = new File(dir, ".apk-stamp");
        final String stamp = apkStamp(context);
        if (stamp.equals(readText(stampFile, 4096))) {
            return;
        }
        deleteRecursively(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("cannot create " + dir);
        }
        copyAssetTree(context.getAssets(), "runtime", dir);
        writeText(stampFile, stamp);
    }

    private static String apkStamp(Context context) {
        try {
            final PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.getLongVersionCode() + ":" + info.lastUpdateTime;
        } catch (PackageManager.NameNotFoundException e) {
            return "unknown";
        }
    }

    /** Copies an asset directory recursively. AssetManager.list() is empty for a file. */
    private static void copyAssetTree(AssetManager assets, String path, File target) throws IOException {
        final String[] children = assets.list(path);
        if (children == null || children.length == 0) {
            try (InputStream in = assets.open(path); OutputStream out = new FileOutputStream(target)) {
                final byte[] buffer = new byte[1 << 16];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            }
            return;
        }
        if (!target.mkdirs() && !target.isDirectory()) {
            throw new IOException("cannot create " + target);
        }
        for (String child : children) {
            copyAssetTree(assets, path + "/" + child, new File(target, child));
        }
    }

    private static void deleteRecursively(File file) {
        final File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private static String readText(File file, int limit) {
        if (!file.isFile()) return "";
        try (InputStream in = new FileInputStream(file)) {
            final byte[] bytes = new byte[(int) Math.min(file.length(), limit)];
            int total = 0, read;
            while (total < bytes.length && (read = in.read(bytes, total, bytes.length - total)) > 0) total += read;
            return new String(bytes, 0, total, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeText(File file, String text) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
