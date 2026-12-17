package net.brawlonline.emissary;

import android.app.Activity;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.util.Log;

/**
 * While a game is on screen (GameActivity here; the Dolphin process's copy is dolphin.GamePerformance): Android's
 * low-latency Wi-Fi, so the radio does not nap between packets (with rollback, a late packet is a rollback on both
 * players' screens), and sustained performance mode where the phone has it (a steady CPU speed instead of bursts and
 * throttling as the phone warms up). Released when the game leaves the screen. From lanehdh1-lab's Brawl Online
 * Android app (BrawlPerformance.kt).
 */
final class GamePerformance {
    private static final String TAG = "GamePerformance";
    private static WifiManager.WifiLock wifiLock;

    private GamePerformance() {}

    static void onResume(Activity activity) {
        PerfMonitor.start(activity);  // a test build's performance log; any other build's heat log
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

    static void onPause(Activity activity) {
        PerfMonitor.stop();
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
