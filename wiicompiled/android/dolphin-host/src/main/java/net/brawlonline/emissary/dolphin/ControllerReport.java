package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.util.Log;
import android.widget.Toast;

import org.dolphinemu.dolphinemu.utils.ControllerTiming;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * When a game with Dolphin ends: each controller's report rate and delivery delay (Dolphin's ControllerTiming), a line
 * each in User/Logs/controller-timing.txt (in Download logs and bug reports), and a tip, once per controller, when
 * one is slow: a controller that reports every 8 ms or more (a Bluetooth controller often does) adds half that on
 * average before the game sees a press, where a USB cable or a 2.4 GHz receiver reports every 1-4 ms. Also once: a
 * tip when Bluetooth headphones were on with a controller (they share the phone's radio with it).
 */
final class ControllerReport {
    private static final String TAG = "ControllerReport";
    private static final long MAX_BYTES = 64 << 10;
    /** Reports timed before a controller's rate counts (a few seconds of stick movement). */
    private static final int MIN_GAPS = 200;
    private static final int SLOW_MS = 8;

    private ControllerReport() {}

    static void gameEnded(Activity activity) {
        final List<ControllerTiming.Device> devices;
        try {
            devices = ControllerTiming.takeAll();
        } catch (Throwable t) {
            Log.w(TAG, "controller timing: " + t);
            return;
        }
        if (devices.isEmpty()) return;
        final Context c = activity.getApplicationContext();
        final SharedPreferences prefs = c.getSharedPreferences("controller_tips", Context.MODE_PRIVATE);
        final StringBuilder lines = new StringBuilder();
        final String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        String tip = null;
        for (ControllerTiming.Device d : devices) {
            lines.append(String.format(Locale.US,
                    "%s %s (%04x:%04x%s): stick reports every %s ms (90%%: %s ms, %d timed), delivered after %s ms (90%%: %s ms, %d)%n",
                    now, d.name, d.vendorId, d.productId, d.external ? "" : ", built in", ms(d.gapMs(0.5)),
                    ms(d.gapMs(0.9)), d.gapCount(), ms(d.waitMs(0.5)), ms(d.waitMs(0.9)), d.waitCount()));
            final int gap = d.gapMs(0.5);
            final String key = "slow:" + d.vendorId + ":" + d.productId + ":" + d.name;
            if (tip == null && d.gapCount() >= MIN_GAPS && gap >= SLOW_MS && !prefs.getBoolean(key, false)) {
                prefs.edit().putBoolean(key, true).apply();
                tip = d.name + " reports every " + gap + " ms, which adds about " + (gap / 2)
                        + " ms before the game sees a press. A USB cable or a 2.4 GHz receiver reports every 1-4 ms.";
            }
        }
        if (tip == null && bluetoothAudio(c) && !prefs.getBoolean("bluetooth_audio", false)) {
            prefs.edit().putBoolean("bluetooth_audio", true).apply();
            tip = "Bluetooth headphones share the phone's radio with your controller and can slow it down. The phone's "
                    + "speaker or wired headphones avoid that.";
        }
        if (tip != null) Toast.makeText(c, tip, Toast.LENGTH_LONG).show();
        final File file = new File(new File(BrawlOnlineApplication.userDir(c), "Logs"), "controller-timing.txt");
        final String text = lines.toString();
        new Thread(() -> {
            try {
                //noinspection ResultOfMethodCallIgnored
                file.getParentFile().mkdirs();
                if (file.length() > MAX_BYTES) //noinspection ResultOfMethodCallIgnored
                    file.delete();
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                Log.w(TAG, "controller-timing.txt: " + e);
            }
        }, "controller-report").start();
    }

    private static String ms(int value) {
        return value < 0 ? "?" : Integer.toString(value);
    }

    private static boolean bluetoothAudio(Context c) {
        try {
            final AudioManager am = c.getSystemService(AudioManager.class);
            if (am == null) return false;
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                final int type = d.getType();
                if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || type == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }
}
