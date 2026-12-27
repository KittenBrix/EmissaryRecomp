package net.brawlonline.emissary;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Looper;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import org.json.JSONObject;
import org.json.JSONTokener;
import org.robolectric.Robolectric;
import org.robolectric.shadows.ShadowStatFs;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** The app on a made-up phone: the launcher's screen, its bridge, and the page's side of it. */
final class Phone {
    final LauncherActivity activity;
    final LauncherBridge bridge;
    /** Every script the app ran in the page: answers and events. */
    private final List<String> scripts = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();

    Phone() {
        FakeWeb.reset();
        activity = Robolectric.buildActivity(LauncherActivity.class).get();
        final WebView page = new WebView(activity) {
            @Override
            public void evaluateJavascript(String script, ValueCallback<String> done) {
                synchronized (scripts) {
                    scripts.add(script);
                }
            }
        };
        bridge = new LauncherBridge(activity, page);
        ShadowStatFs.registerStats(activity.getFilesDir().getPath(), 1 << 20, 1 << 20, 1 << 20);
    }

    File data() {
        return GameActivity.dataDir(activity);
    }

    File file(String path) {
        return new File(data(), path);
    }

    File write(String path, byte[] bytes) throws Exception {
        final File f = file(path);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), bytes);
        return f;
    }

    File write(String path, String text) throws Exception {
        return write(path, text.getBytes(StandardCharsets.UTF_8));
    }

    static String read(File f) throws Exception {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** Runs what waits on the app's main thread until `done`. */
    static void until(String what, BooleanSupplier done) throws Exception {
        final long end = System.currentTimeMillis() + 30_000;
        while (true) {
            shadowOf(Looper.getMainLooper()).idle();
            if (done.getAsBoolean()) return;
            if (System.currentTimeMillis() > end) fail("still waiting for " + what);
            Thread.sleep(5);
        }
    }

    private String script(String start) {
        synchronized (scripts) {
            for (String s : scripts) if (s.startsWith(start)) return s;
        }
        return null;
    }

    /** The page calls `name`: its result, or an exception with the error the page gets. */
    Object call(String name, JSONObject payload) throws Exception {
        final int id = calls.incrementAndGet();
        final String yes = "window.__androidBridge.resolve(" + id + ",", no = "window.__androidBridge.reject(" + id + ",";
        bridge.invoke(id, name, payload.toString());
        until(name, () -> script(yes) != null || script(no) != null);
        final String error = script(no);
        if (error != null) throw new Exception((String) new JSONTokener(error.substring(no.length())).nextValue());
        final String answer = (String) new JSONTokener(script(yes).substring(yes.length())).nextValue();
        return new JSONObject(answer).get("result");
    }

    /** The page got an answer to its own call `id`, whichever. */
    boolean answered(int id) {
        return script("window.__androidBridge.resolve(" + id + ",") != null || script("window.__androidBridge.reject(" + id + ",") != null;
    }

    /** The error `name` is refused with. */
    String refused(String name, JSONObject payload) throws Exception {
        final Object result;
        try {
            result = call(name, payload);
        } catch (Exception e) {
            return e.getMessage();
        }
        throw new AssertionError(name + " was not refused: " + result);
    }

    /** The events `name` the page was sent. */
    List<JSONObject> events(String name) throws Exception {
        final String start = "window.__androidBridge&&window.__androidBridge.emit(\"" + name + "\",";
        final List<JSONObject> found = new ArrayList<>();
        synchronized (scripts) {
            for (String s : scripts) {
                if (s.startsWith(start)) found.add(new JSONObject((String) new JSONTokener(s.substring(start.length())).nextValue()));
            }
        }
        return found;
    }

    /** The app's processes besides the launcher's, by the end of their names (":dolphin", ":game"). */
    void running(String... suffixes) {
        final List<ActivityManager.RunningAppProcessInfo> all = new ArrayList<>();
        int pid = 900_000;
        for (String suffix : suffixes) {
            all.add(new ActivityManager.RunningAppProcessInfo(activity.getPackageName() + suffix, ++pid, new String[0]));
        }
        shadowOf((ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE)).setProcesses(all);
    }

    /** EmissaryRecomp as its download leaves it; `mods`: one that plays mods of Project+ (EmissaryPack.playsMods). */
    void hasEmissary(boolean mods) throws Exception {
        final File pack = new File(EmissaryPack.root(activity), "v1");
        assertTrue(new File(pack, "lib").mkdirs() || new File(pack, "lib").isDirectory());
        Files.write(new File(pack, "lib/libmain.so").toPath(), (mods ? "x BRAWL_SD_IMAGE x" : "a program").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(EmissaryPack.root(activity), "current").toPath(), "v1".getBytes(StandardCharsets.UTF_8));
    }

    /** This build has Dolphin in it (dolphin-host's screens are in the manifest). */
    void hasDolphin() {
        final ActivityInfo info = new ActivityInfo();
        info.packageName = activity.getPackageName();
        info.name = DolphinEngine.PLAY_ACTIVITY;
        shadowOf(activity.getPackageManager()).addOrUpdateActivity(info);
    }

    void dolphinPlays() throws Exception {
        running(":dolphin");
        Files.write(new File(activity.getFilesDir(), DolphinEngine.RUNNING_MARKER).toPath(), new byte[0]);
    }

    void dolphinClosed() {
        running();
        assertTrue(new File(activity.getFilesDir(), DolphinEngine.RUNNING_MARKER).delete());
    }

    /** The screen the app opened last, or null. */
    Intent opened() {
        shadowOf(Looper.getMainLooper()).idle();
        return shadowOf(activity).getNextStartedActivity();
    }

    static JSONObject json(Object... pairs) throws Exception {
        final JSONObject o = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) o.put((String) pairs[i], pairs[i + 1]);
        return o;
    }

    static ComponentName component(Intent i) {
        return i == null ? null : i.getComponent();
    }
}
