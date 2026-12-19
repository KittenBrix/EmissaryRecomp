package net.brawlonline.emissary;

import android.app.Activity;
import android.app.GameManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A test build's performance log (BuildConfig.PERF_LOG, the fork's android-test-build.yml; a release never has it),
 * for a phone with no computer to run tools/android/perf.ps1 on: while the game is on screen, every 10 seconds a line
 * in User/Logs/perf.txt (in Download logs and bug reports) with the phone's thermal status and headroom, the battery's
 * temperature, each CPU cluster's clock, and the busiest threads with the core each last ran on and its CPU share;
 * at the start the game mode and the renderer's pipeline cache (whether it is kept between runs). With the runtime's
 * `pacing:` lines (NSMBW_LOG_FPS, which a test build turns on: Online.prepareLaunch) this is what perf.ps1 measures.
 *
 * Every other build keeps the heat part alone, in User/Logs/heat.txt every 30 seconds (the thermal status and
 * headroom, the battery's temperature and the refresh rate: no reading of threads or clocks), so a bug report of a game
 * that slows down after a while shows whether the phone was throttling.
 */
final class PerfMonitor {
    private static final String TAG = "PerfMonitor";
    private static final long EVERY_MS = 10_000;
    private static final long HEAT_EVERY_MS = 30_000;
    private static final long HEAT_MAX_BYTES = 256 << 10;
    private static final int TOP_THREADS = 8;
    private static final long MAX_BYTES = 2 << 20;
    private static Thread thread;

    private PerfMonitor() {}

    static synchronized void start(Activity activity) {
        if (thread != null) return;
        final Context c = activity.getApplicationContext();
        final Display display = activity.getWindowManager().getDefaultDisplay();
        thread = new Thread(() -> {
            if (BuildConfig.PERF_LOG) run(c, display);
            else heat(c, display);
        }, "perf-monitor");
        thread.setDaemon(true);
        thread.start();
    }

    static synchronized void stop() {
        if (thread != null) thread.interrupt();
        thread = null;
    }

    private static void run(Context c, Display display) {
        final File file = new File(new File(Online.userDir(c), "Logs"), "perf.txt");
        //noinspection ResultOfMethodCallIgnored
        file.getParentFile().mkdirs();
        if (file.length() > MAX_BYTES) //noinspection ResultOfMethodCallIgnored
            file.delete();
        final long started = SystemClock.elapsedRealtime();
        write(file, "--- game on screen: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                + ", " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + ", game mode " + gameMode(c)
                + ", " + pipelineCache(c));
        Map<Integer, long[]> before = threads();
        long beforeAt = SystemClock.elapsedRealtime();
        final long ticksPerSecond = 100;  // USER_HZ, 100 on every Android kernel
        final int cores = Runtime.getRuntime().availableProcessors();
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(EVERY_MS);
                final Map<Integer, long[]> now = threads();
                final long nowAt = SystemClock.elapsedRealtime();
                final double seconds = (nowAt - beforeAt) / 1000.0;
                final List<long[]> busy = new ArrayList<>();
                for (Map.Entry<Integer, long[]> e : now.entrySet()) {
                    final long[] was = before.get(e.getKey());
                    final long ticks = e.getValue()[0] - (was == null ? 0 : was[0]);
                    if (ticks > 0) busy.add(new long[] {e.getKey(), ticks, e.getValue()[1]});
                }
                busy.sort((a, b) -> Long.compare(b[1], a[1]));
                final StringBuilder line = new StringBuilder();
                line.append(String.format(Locale.US, "t=%ds thermal %s headroom %s battery %s refresh %.0f Hz | cpu MHz %s | threads",
                        (nowAt - started) / 1000, thermalStatus(c), headroom(c), batteryTemp(c),
                        display.getRefreshRate(), clocks(cores)));
                for (int i = 0; i < Math.min(TOP_THREADS, busy.size()); i++) {
                    final long[] t = busy.get(i);
                    line.append(String.format(Locale.US, " %s[core %d] %.0f%%", name((int) t[0]), (int) t[2],
                            100.0 * t[1] / ticksPerSecond / seconds));
                }
                write(file, line.toString());
                before = now;
                beforeAt = nowAt;
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            Log.w(TAG, "stopped: " + e);
        }
        write(file, "--- game left the screen after " + (SystemClock.elapsedRealtime() - started) / 1000 + " s, "
                + pipelineCache(c));
    }

    /** A release's heat log (the class's comment). */
    private static void heat(Context c, Display display) {
        final File file = new File(new File(Online.userDir(c), "Logs"), "heat.txt");
        //noinspection ResultOfMethodCallIgnored
        file.getParentFile().mkdirs();
        if (file.length() > HEAT_MAX_BYTES) //noinspection ResultOfMethodCallIgnored
            file.delete();
        final long started = SystemClock.elapsedRealtime();
        write(file, "--- game on screen: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                + ", " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + ", game mode " + gameMode(c)
                + ", thermal " + thermalStatus(c) + " headroom " + headroom(c) + " battery " + batteryTemp(c));
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(HEAT_EVERY_MS);
                write(file, String.format(Locale.US, "t=%ds thermal %s headroom %s battery %s refresh %.0f Hz",
                        (SystemClock.elapsedRealtime() - started) / 1000, thermalStatus(c), headroom(c),
                        batteryTemp(c), display.getRefreshRate()));
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            Log.w(TAG, "heat log stopped: " + e);
        }
        write(file, "--- game left the screen after " + (SystemClock.elapsedRealtime() - started) / 1000 + " s");
    }

    private static void write(File file, String line) {
        Log.i(TAG, line);
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write " + file + ": " + e.getMessage());
        }
    }

    /** Each thread of this process: {utime + stime in ticks, the core it last ran on}, from /proc/self/task. */
    private static Map<Integer, long[]> threads() {
        final Map<Integer, long[]> out = new HashMap<>();
        final File[] tasks = new File("/proc/self/task").listFiles();
        if (tasks == null) return out;
        for (File t : tasks) {
            try {
                final String stat = read(new File(t, "stat"));
                // After the name's closing parenthesis (a name may hold spaces): field 3 onwards.
                final String[] f = stat.substring(stat.lastIndexOf(')') + 2).trim().split("\\s+");
                // fields 14, 15 (utime, stime) and 39 (processor), counted from 1 with pid and comm as 1 and 2
                out.put(Integer.parseInt(t.getName()), new long[] {Long.parseLong(f[11]) + Long.parseLong(f[12]),
                        f.length > 36 ? Long.parseLong(f[36]) : -1});
            } catch (IOException | RuntimeException ignored) {
            }
        }
        return out;
    }

    private static String name(int tid) {
        try {
            return read(new File("/proc/self/task/" + tid + "/comm")).trim().replace(' ', '_') + "#" + tid;
        } catch (IOException e) {
            return "#" + tid;
        }
    }

    /** The clock of the first core of each cluster (a cluster's cores share one): "0:1804 4:2419 7:2841". */
    private static String clocks(int cores) {
        final StringBuilder out = new StringBuilder();
        String last = null;
        for (int i = 0; i < cores; i++) {
            try {
                final String khz = read(new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq/scaling_cur_freq")).trim();
                final String related = read(new File("/sys/devices/system/cpu/cpu" + i + "/cpufreq/related_cpus")).trim();
                if (related.equals(last)) continue;
                last = related;
                out.append(out.length() == 0 ? "" : " ").append(i).append(':').append(Long.parseLong(khz) / 1000);
            } catch (IOException | RuntimeException ignored) {
            }
        }
        return out.length() == 0 ? "unreadable" : out.toString();
    }

    private static String thermalStatus(Context c) {
        final PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return "?";
        switch (pm.getCurrentThermalStatus()) {
            case PowerManager.THERMAL_STATUS_NONE: return "none";
            case PowerManager.THERMAL_STATUS_LIGHT: return "light";
            case PowerManager.THERMAL_STATUS_MODERATE: return "moderate";
            case PowerManager.THERMAL_STATUS_SEVERE: return "SEVERE";
            case PowerManager.THERMAL_STATUS_CRITICAL: return "CRITICAL";
            case PowerManager.THERMAL_STATUS_EMERGENCY: return "EMERGENCY";
            case PowerManager.THERMAL_STATUS_SHUTDOWN: return "SHUTDOWN";
            default: return "?";
        }
    }

    /** getThermalHeadroom: 1.0 is where the phone starts to throttle hard (NaN where unsupported). */
    private static String headroom(Context c) {
        final PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return "?";
        final float h = pm.getThermalHeadroom(0);
        return Float.isNaN(h) ? "n/a" : String.format(Locale.US, "%.2f", h);
    }

    private static String batteryTemp(Context c) {
        final Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return "?";
        final int tenths = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        return tenths == Integer.MIN_VALUE ? "?" : String.format(Locale.US, "%.1fC", tenths / 10.0);
    }

    private static String gameMode(Context c) {
        if (Build.VERSION.SDK_INT < 31) return "n/a";
        try {
            final GameManager gm = c.getSystemService(GameManager.class);
            if (gm == null) return "?";
            switch (gm.getGameMode()) {
                case GameManager.GAME_MODE_STANDARD: return "standard";
                case GameManager.GAME_MODE_PERFORMANCE: return "performance";
                case GameManager.GAME_MODE_BATTERY: return "battery";
                case GameManager.GAME_MODE_UNSUPPORTED: return "unsupported";
                default: return String.valueOf(gm.getGameMode());
            }
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /** The renderer's caches (runtime main.cpp: the app data folder's Cache): files and bytes, kept between runs. */
    private static String pipelineCache(Context c) {
        final File dir = new File(GameActivity.dataDir(c), "Cache");
        final long[] sum = new long[2];
        count(dir, sum, 0);
        return "pipeline cache " + (dir.isDirectory() ? sum[0] + " files " + (sum[1] >> 10) + " KB" : "none at " + dir);
    }

    private static void count(File f, long[] sum, int depth) {
        if (f.isFile()) {
            sum[0]++;
            sum[1] += f.length();
            return;
        }
        final File[] list = depth < 4 ? f.listFiles() : null;
        if (list != null) for (File g : list) count(g, sum, depth + 1);
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }
}
