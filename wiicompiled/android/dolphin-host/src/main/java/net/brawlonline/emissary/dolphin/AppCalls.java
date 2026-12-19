package net.brawlonline.emissary.dolphin;

import android.util.Log;

import java.lang.reflect.Method;

/**
 * The app module's own classes, called by name from Dolphin's process: the app depends on this module, not the other
 * way round, and both are in the one APK. The network watch and log (NetworkWatch) and the heat log (PerfMonitor) the
 * app's GameActivity keeps, for a game played with Dolphin too. A class or method missing: a line in the log, nothing
 * else.
 */
final class AppCalls {
    private static final String TAG = "AppCalls";

    private AppCalls() {}

    static Object call(String className, String method, Class<?>[] types, Object... args) {
        try {
            final Method m = Class.forName("net.brawlonline.emissary." + className).getDeclaredMethod(method, types);
            m.setAccessible(true);
            return m.invoke(null, args);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            Log.w(TAG, className + "." + method + ": " + e);
            return null;
        }
    }
}
