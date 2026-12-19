package net.brawlonline.emissary;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The launcher page's console (its [mods], [android] and other lines) kept in User/Logs/launcher.log, which bug reports
 * and Download logs include (LauncherGame.logsZip). Logcat keeps only its last lines, and when Android ends the app
 * (low memory) the lines of that run are soon gone from it: bug report #759 had none from the start of Smash REX
 * that failed. At 512 KB the file becomes launcher.prev.log and a new one starts. Written on a thread of its own.
 */
final class LauncherLog {
    private static final long MAX_BYTES = 512 * 1024;
    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "launcher-log");
        t.setDaemon(true);
        return t;
    });
    private static final SimpleDateFormat TIME = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private LauncherLog() {}

    static void add(Context c, char level, String line) {
        final Context app = c.getApplicationContext();
        final String text;
        synchronized (TIME) {
            text = TIME.format(new Date()) + " " + android.os.Process.myPid() + " " + level + " " + line + "\n";
        }
        WRITER.execute(() -> {
            try {
                final File dir = new File(Online.userDir(app), "Logs");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                final File file = new File(dir, "launcher.log");
                if (file.length() > MAX_BYTES) {
                    final File prev = new File(dir, "launcher.prev.log");
                    //noinspection ResultOfMethodCallIgnored
                    prev.delete();
                    //noinspection ResultOfMethodCallIgnored
                    file.renameTo(prev);
                }
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
                // A full disk: logcat still has it.
            }
        });
    }
}
