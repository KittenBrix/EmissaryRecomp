package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.util.Log;
import android.view.Display;
import android.view.Window;
import android.view.WindowManager;

/**
 * The screen's refresh rate while Dolphin's game is up: the fastest mode the display has at its current resolution
 * that is a whole multiple of 60 Hz (120 Hz or 60 Hz), the rate Brawl runs at.
 *
 * Nothing asked Android for a rate, so a phone kept its own: 90 Hz on a Galaxy A15, where 60 frames a second cannot be
 * shown evenly (a frame stays 11 ms, the next 22 ms: uneven motion and uneven time to the screen). On a 120 Hz screen
 * every frame stays two refreshes. A display with no such mode, or already on it, is left as it is; the window's
 * preference goes with the window (Android's own rate again in the launcher). Google's advice for a 60 fps game on a
 * 90 Hz screen (developer.android.com/media/optimize/performance/frame-rate). Android may still say no (battery saver).
 */
final class MatchRefreshRate {
    private static final String TAG = "MatchRefreshRate";

    private MatchRefreshRate() {}

    static void apply(Activity activity) {
        try {
            final Display display = activity.getDisplay();
            if (display == null) return;
            final Display.Mode current = display.getMode();
            Display.Mode best = null;
            for (Display.Mode m : display.getSupportedModes()) {
                if (m.getPhysicalWidth() != current.getPhysicalWidth()
                        || m.getPhysicalHeight() != current.getPhysicalHeight()) continue;
                final float hz = m.getRefreshRate();
                final long times = Math.round(hz / 60.0);
                if (times < 1 || Math.abs(hz - 60.0 * times) > 1.0) continue;
                if (best == null || hz > best.getRefreshRate()) best = m;
            }
            final Window window = activity.getWindow();
            final WindowManager.LayoutParams lp = window.getAttributes();
            if (best == null || lp.preferredDisplayModeId == best.getModeId()) return;
            // Already on it, and nothing asked otherwise: left to Android.
            if (best.getModeId() == current.getModeId() && lp.preferredDisplayModeId == 0) return;
            Log.i(TAG, "display " + current.getRefreshRate() + " Hz; asking for " + best.getRefreshRate() + " Hz (mode "
                    + best.getModeId() + ")");
            lp.preferredDisplayModeId = best.getModeId();
            window.setAttributes(lp);
        } catch (RuntimeException e) {
            Log.w(TAG, "refresh rate: " + e);
        }
    }
}
