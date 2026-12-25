package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;

import org.dolphinemu.dolphinemu.DolphinApplication;
import org.dolphinemu.dolphinemu.activities.EmulationActivity;
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization;

import java.io.File;

/**
 * The app's Application: Dolphin's, which starts Dolphin (its native library, its directories) in Dolphin's own
 * process (":dolphin") only: the launcher's and EmissaryRecomp's (":game") processes never load it. There Dolphin's
 * user folder is the launcher's User folder (the app's net.brawlonline.emissary.Online.userDir), as the desktop
 * launcher starts its Dolphin with -u <User>.
 */
public class BrawlOnlineApplication extends DolphinApplication {
    /** DolphinPlayActivity's game marker (the app's DolphinEngine.RUNNING_MARKER). */
    static final String RUNNING_MARKER = "dolphin-game-running";

    static boolean isDolphinProcess() {
        final String name = Application.getProcessName();
        return name != null && name.endsWith(":dolphin");
    }

    /** The Skins page's live preview (DolphinPreviewService). */
    private static boolean isPreviewProcess() {
        final String name = Application.getProcessName();
        return name != null && name.endsWith(":preview");
    }

    @Override
    protected boolean startsDolphin() {
        return isDolphinProcess() || isPreviewProcess();
    }

    @Override
    public void onCreate() {
        if (isDolphinProcess()) {
            DirectoryInitialization.setUserDirectoryOverride(userDir(this));
            registerActivityLifecycleCallbacks(new GameEnd());
        } else if (isPreviewProcess()) {
            DirectoryInitialization.setUserDirectoryOverride(previewUserDir(this));
        }
        super.onCreate();
    }

    /** The app's GameActivity.dataDir: its internal files/data once made, else the external files folder. */
    static File dataDir(Context context) {
        final File internal = new File(context.getFilesDir(), "data");
        final File external = context.getExternalFilesDir(null);
        return internal.isDirectory() || external == null ? internal : external;
    }

    static File userDir(Context context) {
        return new File(dataDir(context), "User");
    }

    /** The live preview's own (the app's PreviewEngine.userDir). */
    static File previewUserDir(Context context) {
        return new File(context.getFilesDir(), "launcher/preview/User");
    }

    static File runningMarker(Context context) {
        return new File(context.getFilesDir(), RUNNING_MARKER);
    }

    /**
     * A game's emulation screen closing ends "the game running" for the launcher (LauncherGame.gameRunning); while it is
     * on screen, low-latency Wi-Fi and steady performance (GamePerformance), and a controller connecting or going
     * sets itself up (ControllerHotPlug). From its start to its end, the game is held on the network it started on and
     * the network is logged (the app's NetworkWatch, as for GameActivity); at its start, a note if the phone is hot and
     * the screen at a refresh rate that shows 60 frames evenly (MatchRefreshRate).
     */
    private static final class GameEnd implements ActivityLifecycleCallbacks {
        @Override
        public void onActivityDestroyed(Activity activity) {
            if (activity instanceof EmulationActivity && activity.isFinishing()) {
                //noinspection ResultOfMethodCallIgnored
                runningMarker(activity).delete();
                AppCalls.call("NetworkWatch", "stop", new Class<?>[0]);
            }
        }

        @Override
        public void onActivityCreated(Activity a, Bundle b) {
            if (a instanceof EmulationActivity) {
                MatchRefreshRate.apply(a);
                AppCalls.call("NetworkWatch", "start", new Class<?>[] {Context.class}, a);
                if (b == null) GamePerformance.warnIfHot(a);
                a.getWindow().getDecorView().post(() -> PlaybackMenu.add((EmulationActivity) a));
            }
        }
        @Override public void onActivityStarted(Activity a) {}
        @Override
        public void onActivityResumed(Activity a) {
            if (a instanceof EmulationActivity) {
                GamePerformance.onResume(a);
                ControllerHotPlug.resumed(a);
            }
        }

        @Override
        public void onActivityPaused(Activity a) {
            if (a instanceof EmulationActivity) {
                GamePerformance.onPause(a);
                ControllerHotPlug.paused(a);
                // The game's controllers' timing, its log line and a tip (ControllerReport).
                if (a.isFinishing()) ControllerReport.gameEnded(a);
            }
        }
        @Override public void onActivityStopped(Activity a) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    }
}
