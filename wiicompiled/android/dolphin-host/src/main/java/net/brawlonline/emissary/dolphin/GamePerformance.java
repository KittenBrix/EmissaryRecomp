package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.util.Log;
import android.view.InputDevice;
import android.widget.Toast;

/**
 * While a game is on screen (Dolphin's EmulationActivity here, through BrawlOnlineApplication; the app's GameActivity
 * has its own copy): Android's low-latency Wi-Fi, so the radio does not nap between packets (with rollback, a late packet is a rollback on both
 * players' screens), and sustained performance mode where the phone has it (a steady CPU speed instead of bursts and
 * throttling as the phone warms up). Released when the game leaves the screen. From lanehdh1-lab's Brawl Online
 * Android app (BrawlPerformance.kt).
 */
final class GamePerformance {
    private static final String TAG = "GamePerformance";
    private static WifiManager.WifiLock wifiLock;

    private GamePerformance() {}

    static void onResume(Activity activity) {
        // The heat log (User/Logs/heat.txt, in bug reports), as the app's GameActivity keeps it: PerfMonitor.
        AppCalls.call("PerfMonitor", "start", new Class<?>[] {Activity.class}, activity);
        // Controller sticks and finger moves as they come: Android otherwise hands a window its moves once per screen
        // refresh (up to 16 ms late at 60 Hz, 8 ms on average), which the game reads at its next frame. A Bluetooth or
        // USB controller's stick (SOURCE_CLASS_JOYSTICK) and the touch controls' drags (SOURCE_CLASS_POINTER); a
        // button press was never held back. A few more input events a frame, each a small call.
        try {
            activity.getWindow().getDecorView().requestUnbufferedDispatch(
                    InputDevice.SOURCE_CLASS_JOYSTICK | InputDevice.SOURCE_CLASS_POINTER);
        } catch (Throwable t) {
            Log.w(TAG, "unbuffered input: " + t);
        }
        try {
            if (wifiLock == null) {
                final WifiManager wifi = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "BrawlOnline:game");
                wifiLock.setReferenceCounted(false);
            }
            wifiLock.acquire();
        } catch (Throwable t) {
            Log.w(TAG, "Wi-Fi lock: " + t);
        }
        try {
            final PowerManager pm = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isSustainedPerformanceModeSupported()) activity.getWindow().setSustainedPerformanceMode(true);
        } catch (Throwable t) {
            Log.w(TAG, "sustained performance: " + t);
        }
    }

    /**
     * A game starting on a phone that is already hot: a short note that it may slow down mid-match (Android lowers the
     * CPU and GPU clocks from "moderate", and heat.txt shows it), so a player can let it cool between matches rather
     * than take the lag for the connection's. Nothing is changed; once per game start.
     */
    static void warnIfHot(Activity activity) {
        try {
            final PowerManager pm = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            final int status = pm.getCurrentThermalStatus();
            final float headroom = pm.getThermalHeadroom(0);
            Log.i(TAG, "thermal status " + status + ", headroom " + headroom + " at the game's start");
            if (status >= PowerManager.THERMAL_STATUS_MODERATE || (!Float.isNaN(headroom) && headroom >= 0.85f)) {
                Toast.makeText(activity, "Your phone is hot, so it may slow down during matches. Letting it cool between "
                        + "matches helps.", Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Log.w(TAG, "thermal status: " + t);
        }
    }

    static void onPause(Activity activity) {
        AppCalls.call("PerfMonitor", "stop", new Class<?>[0]);
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {
        }
        try {
            activity.getWindow().setSustainedPerformanceMode(false);
        } catch (Throwable ignored) {
        }
    }
}
