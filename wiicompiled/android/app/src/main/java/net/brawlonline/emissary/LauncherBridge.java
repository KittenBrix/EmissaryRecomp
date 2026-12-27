package net.brawlonline.emissary;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The launcher's main process on Android (brawlonline.net launcher/ANDROID.md): what the page's preload asks through
 * `AndroidLauncherBridge` (launcher/src/android/electron_shim.ts). IPC main endpoints (launcher/src/utils/ipc.ts) are
 * handlers keyed by name, each answering the endpoint's result; an endpoint with no handler is rejected and logged
 * (tag BrawlOnlineLauncher, and files/launcher-unhandled.txt), so the ones a screen needs show up as it is used.
 */
final class LauncherBridge {
    interface Handler {
        /** The endpoint's result (a JSONObject, JSONArray, String, Number, Boolean or JSONObject.NULL). */
        Object handle(JSONObject payload) throws Exception;
    }
    /** The same for a family of endpoints ({@link #handleAll}), told which one is asked. */
    interface FamilyHandler {
        Object handle(String name, JSONObject payload) throws Exception;
    }

    private final LauncherActivity activity;
    private final WebView webView;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    // The page's asynchronous file calls (android:fsAsync: fs.promises' reads and large writes), one at a time and in
    // the order the page made them, as a file's writes must be.
    private final ExecutorService fsPool = Executors.newSingleThreadExecutor(r -> new Thread(r, "launcher-fs"));
    private final Map<String, Handler> handlers = new HashMap<>();
    private final Map<String, FamilyHandler> families = new HashMap<>();
    final LauncherSettings settings;

    LauncherBridge(LauncherActivity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
        this.settings = new LauncherSettings(activity);
        LauncherEndpoints.register(this);
        // fs.promises (launcher/src/android/modules/fs.ts): the file is read or written here, off the page's thread,
        // which android:fs (sendSync) holds up for the whole read or write and its base64.
        handle(FS_ASYNC, p -> LauncherFiles.handle(activity, p));
    }

    private static final String FS_ASYNC = "android:fsAsync";

    Context context() { return activity; }

    LauncherActivity activity() { return activity; }

    void handle(String name, Handler handler) { handlers.put(name, handler); }

    /** Answers every endpoint whose name begins with prefix and that has no handler of its own. */
    void handleAll(String prefix, FamilyHandler handler) { families.put(prefix, handler); }

    private Handler handlerOf(String name) {
        final Handler own = handlers.get(name);
        if (own != null) return own;
        for (Map.Entry<String, FamilyHandler> family : families.entrySet()) {
            if (name.startsWith(family.getKey())) return payload -> family.getValue().handle(name, payload);
        }
        return null;
    }

    /** The launcher came to the front (started, or back from the game). */
    void onLauncherShown() {
        LauncherGame.onLauncherShown(this);
    }

    // --- what the page calls ------------------------------------------------------------------------------------

    @JavascriptInterface
    public void invoke(final int callId, final String name, final String payloadJson) {
        (FS_ASYNC.equals(name) ? fsPool : pool).execute(() -> {
            if (desktopAnswers(name)) {
                try {
                    final String answer = DesktopBackend.call(this, name, payloadJson);
                    if (answer != null) {
                        resolve(callId, "{\"result\":" + answer + ",\"payloadHash\":\"\"}");
                        return;
                    }
                } catch (Exception e) {
                    Log.w(LauncherActivity.TAG, name + " failed", e);
                    reject(callId, e.getMessage() != null ? e.getMessage() : e.toString());
                    return;
                }
            }
            final Handler handler = desktopAnswers(name) ? null : handlerOf(name);
            if (handler == null) {
                unhandled(name, payloadJson);
                reject(callId, "Not available on Android yet (" + name + ")");
                return;
            }
            try {
                final Object result = handler.handle(parse(payloadJson));
                final JSONObject response = new JSONObject();
                response.put("result", result == null ? JSONObject.NULL : result);
                response.put("payloadHash", "");
                resolve(callId, response.toString());
            } catch (Exception e) {
                Log.w(LauncherActivity.TAG, name + " failed", e);
                reject(callId, e.getMessage() != null ? e.getMessage() : e.toString());
            }
        });
    }

    @JavascriptInterface
    public void send(String name, String payloadJson) {
        if (desktopAnswers(name)) {
            pool.execute(() -> {
                try {
                    if (DesktopBackend.call(this, name, payloadJson) == null) unhandled(name, payloadJson);
                } catch (Exception e) {
                    Log.w(LauncherActivity.TAG, name + " failed", e);
                }
            });
            return;
        }
        final Handler handler = handlerOf(name);
        if (handler == null) {
            unhandled(name, payloadJson);
            return;
        }
        pool.execute(() -> {
            try {
                handler.handle(parse(payloadJson));
            } catch (Exception e) {
                Log.w(LauncherActivity.TAG, name + " failed", e);
            }
        });
    }

    @JavascriptInterface
    public String sendSync(String name, String payloadJson) {
        try {
            switch (name) {
                case "getAppBootstrapSync":
                    return bootstrap().toString();
                case "takeLegacyLocalStorage":
                    return "null";
                case "getAppSettingsSync":
                    return DesktopBackend.on(activity) ? DesktopBackend.settings().toString() : settings.get().toString();
                case "android:paths": {
                    final JSONObject paths = new JSONObject();
                    paths.put("data", GameActivity.dataDir(activity).getAbsolutePath());
                    paths.put("replays", new File(GameActivity.dataDir(activity), "User/Replays").getAbsolutePath());
                    paths.put("launcher", new File(activity.getFilesDir(), "launcher").getAbsolutePath());
                    paths.put("cache", activity.getCacheDir().getAbsolutePath());
                    paths.put("online", new File(Online.userDir(activity), "Online").getAbsolutePath());
                    paths.put("pplusRelease", ProjectPlusDownload.RELEASE);
                    paths.put("card", Online.card(activity).getAbsolutePath());
                    final File disc = GameActivity.gameDir(activity);
                    paths.put("disc", new File(disc, "sys/main.dol").isFile() ? disc.getAbsolutePath() : "");
                    // The desktop's backend answers the page (launcher/src/android/desktop_backend.ts), but for these.
                    if (DesktopBackend.on(activity)) paths.put("desktopBackend", DesktopBackend.appsOwn());
                    return paths.toString();
                }
                case "android:gameRunning":
                    return String.valueOf(LauncherGame.gameRunning(activity));
                case "android:fs":
                    return LauncherFiles.handle(activity, parse(payloadJson)).toString();
                case "android:pathExists": {
                    final String path = parse(payloadJson).optString("path", "");
                    return path.isEmpty() ? "false" : String.valueOf(new File(path).exists());
                }
                default:
                    unhandled(name, payloadJson);
                    return "null";
            }
        } catch (Exception e) {
            Log.w(LauncherActivity.TAG, name + " failed", e);
            return "null";
        }
    }

    @JavascriptInterface
    public void shell(String action, String argument) {
        if ("openExternal".equals(action)) {
            activity.runOnUiThread(() -> {
                try {
                    activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(argument)));
                } catch (Exception e) {
                    Log.w(LauncherActivity.TAG, "cannot open " + argument, e);
                }
            });
        } else if ("openPath".equals(action) || "showItemInFolder".equals(action)) {
            // A folder of the app's files (a game's, the cards'): the Files app on them (AppFilesProvider).
            activity.runOnUiThread(() -> AppFilesProvider.open(activity, argument));
        } else {
            Log.i(LauncherActivity.TAG, "shell." + action + " has no Android counterpart: " + argument);
        }
    }

    // --- answering it -----------------------------------------------------------------------------------------------

    private void resolve(int callId, String resultJson) {
        js("window.__androidBridge.resolve(" + callId + "," + JSONObject.quote(resultJson) + ")");
    }

    private void reject(int callId, String message) {
        js("window.__androidBridge.reject(" + callId + "," + JSONObject.quote(message) + ")");
    }

    /** A main-to-renderer event (Electron's webContents.send). */
    void emit(String name, Object payload) {
        js("window.__androidBridge&&window.__androidBridge.emit(" + JSONObject.quote(name) + ","
                + JSONObject.quote(String.valueOf(payload)) + ")");
    }

    /** An event of the desktop's backend, its values as that sends them. */
    void emitFromBackend(String name, String payloadJson) {
        js("window.__androidBridge&&window.__androidBridge.emitDesktop(" + JSONObject.quote(name) + ","
                + JSONObject.quote(payloadJson) + ")");
    }

    private boolean desktopAnswers(String name) {
        return !DesktopBackend.appsOwn(name) && DesktopBackend.on(activity);
    }

    // --- HTTP bodies (LauncherHttp) ---------------------------------------------------------------------------------
    // The body's pieces go to the page as window.__androidBridge.streams([[id, "base64"], [id, null, 1], ...]): base64
    // is safe in a JavaScript string as it is, so a piece is not put in JSON and quoted again (each crossing was a
    // JSON encode in Java and a parse in the page), and every piece waiting is sent in one script, so a fast download
    // is a few calls per frame on the UI thread, not one per 64 KB.
    private final java.util.concurrent.ConcurrentLinkedQueue<String> streamQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicBoolean streamFlushPosted = new java.util.concurrent.atomic.AtomicBoolean();
    private static final int STREAM_SCRIPT_MAX = 1 << 20;

    void streamChunk(int id, byte[] buf, int length) {
        queueStream("[" + id + ",\"" + android.util.Base64.encodeToString(buf, 0, length, android.util.Base64.NO_WRAP) + "\"]");
    }

    void streamEnd(int id) {
        queueStream("[" + id + ",null,1]");
    }

    void streamError(int id, String message) {
        queueStream("[" + id + ",null,0," + JSONObject.quote(String.valueOf(message)) + "]");
    }

    private void queueStream(String item) {
        streamQueue.add(item);
        if (streamFlushPosted.compareAndSet(false, true)) activity.runOnUiThread(this::flushStreams);
    }

    private void flushStreams() {
        streamFlushPosted.set(false);
        final StringBuilder script = new StringBuilder("window.__androidBridge&&window.__androidBridge.streams([");
        boolean any = false;
        for (String item; script.length() < STREAM_SCRIPT_MAX && (item = streamQueue.poll()) != null; any = true) {
            if (any) script.append(',');
            script.append(item);
        }
        if (!any) return;
        webView.evaluateJavascript(script.append("])").toString(), null);
        // More than one script's worth waiting: the rest in the next.
        if (!streamQueue.isEmpty() && streamFlushPosted.compareAndSet(false, true)) activity.runOnUiThread(this::flushStreams);
    }

    private void js(String script) {
        activity.runOnUiThread(() -> webView.evaluateJavascript(script, null));
    }

    private static JSONObject parse(String json) throws JSONException {
        if (json == null || json.isEmpty() || json.equals("null")) return new JSONObject();
        final Object value = new org.json.JSONTokener(json).nextValue();
        if (value instanceof JSONObject) return (JSONObject) value;
        final JSONObject wrapped = new JSONObject();
        wrapped.put("value", value);
        return wrapped;
    }

    private void unhandled(String name, String payloadJson) {
        final String payload = payloadJson == null ? "" : payloadJson.length() > 300 ? payloadJson.substring(0, 300) + "..." : payloadJson;
        Log.w(LauncherActivity.TAG, "UNHANDLED " + name + " " + payload);
        // One line per endpoint and run (the page asks for some every few seconds), and the file starts over past
        // 64 KB: Download logs and bug reports carry it as launcher-unhandled.txt (LauncherGame.logsZip).
        if (!unhandledThisRun.add(name)) return;
        final File file = new File(activity.getFilesDir(), "launcher-unhandled.txt");
        try (FileOutputStream out = new FileOutputStream(file, file.length() < 64 * 1024)) {
            out.write((name + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private final java.util.Set<String> unhandledThisRun = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    /** launcher/src/main/bootstrap.ts AppBootstrap. */
    private JSONObject bootstrap() throws JSONException {
        final JSONObject flags = new JSONObject();
        flags.put("enableI18n", true);
        final JSONObject b = new JSONObject();
        b.put("operatingSystem", "Android " + Build.VERSION.RELEASE + " (" + Build.MANUFACTURER + " " + Build.MODEL + ")");
        b.put("flags", flags);
        b.put("isDevelopment", false);
        b.put("isMac", false);
        b.put("isLinux", false);
        b.put("isWindows", false);
        b.put("isAndroid", true);
        b.put("arch", "arm64");
        b.put("locale", Locale.getDefault().toLanguageTag());
        b.put("launcherUpdateMode", "download");
        b.put("testMode", false);
        return b;
    }
}
