package net.brawlonline.emissary;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.content.ComponentCallbacks2;
import android.webkit.ConsoleMessage;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Brawl Online's launcher, the desktop one's own UI (brawlonline.net launcher/, built with `npm run build:android`
 * into this APK's assets/launcher by tools/android/build.ps1), in a WebView. The desktop's Electron main process is
 * LauncherBridge; the game runs in its own process (GameActivity, android:process=":game"), so quitting it shows
 * this activity again. Without the launcher's files in the APK, it starts the game directly.
 */
public final class LauncherActivity extends Activity {
    /** Request code of pickFile's picker. */
    private static final int PICK_FILE = 0x51C;
    private java.util.concurrent.CompletableFuture<java.util.List<Uri>> pendingPick;

    /**
     * Android's file picker, for the page's showOpenDialog (LauncherEndpoints): the document chosen, or null when the
     * player backed out. Blocks the calling (bridge) thread until then.
     */
    Uri pickFile() throws Exception {
        final java.util.List<Uri> picked = pickFiles("*/*", false);
        return picked.isEmpty() ? null : picked.get(0);
    }

    /** The same picker for files of a type, `many` at once too: those chosen, or none. */
    java.util.List<Uri> pickFiles(String type, boolean many) throws Exception {
        final java.util.concurrent.CompletableFuture<java.util.List<Uri>> pick = new java.util.concurrent.CompletableFuture<>();
        synchronized (this) {
            if (pendingPick != null) pendingPick.complete(java.util.Collections.emptyList());
            pendingPick = pick;
        }
        runOnUiThread(() -> {
            final Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(type)
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many);
            try {
                startActivityForResult(intent, PICK_FILE);
            } catch (RuntimeException e) {
                Log.w(TAG, "file picker", e);
                pick.complete(java.util.Collections.emptyList());
            }
        });
        return pick.get();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_FILE) return;
        final java.util.concurrent.CompletableFuture<java.util.List<Uri>> pick;
        synchronized (this) {
            pick = pendingPick;
            pendingPick = null;
        }
        if (pick == null) return;
        final java.util.List<Uri> picked = new java.util.ArrayList<>();
        if (result == RESULT_OK && data != null) {
            // Several are in the clip data, one is the intent's own.
            final android.content.ClipData clip = data.getClipData();
            if (clip == null && data.getData() != null) picked.add(data.getData());
            for (int i = 0; clip != null && i < clip.getItemCount(); i++) picked.add(clip.getItemAt(i).getUri());
        }
        pick.complete(picked);
    }

    static final String TAG = "BrawlOnlineLauncher";
    /** The page's origin: an https one, so the page has localStorage and a secure context. */
    static final String ORIGIN = "https://launcher.emissary.android";
    static final String GAME_ASSET_PATH = "/game-asset/";

    private WebView webView;
    private LauncherBridge bridge;
    private AppUpdate update;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // (no disc yet: the launcher's quick start and Settings > Game ask for it, DiscImport)
        if (!hasLauncher()) {  // a build without the launcher's files: the game, as before there was a launcher
            startActivity(new Intent(this, GameActivity.class));
            finish();
            return;
        }
        new Thread(() -> EmissaryPack.dropBundledRuntime(getApplicationContext()), "drop-runtime").start();
        // A debuggable build's page can be inspected (chrome://inspect; tools/android/launcher_eval.mjs).
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        final WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        // The page sets its viewport's width (launcher/src/android/viewport.ts: the desktop's size, scaled to fit).
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        bridge = new LauncherBridge(this, webView);
        webView.addJavascriptInterface(bridge, "AndroidLauncherBridge");
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                final String line = message.message() + " (" + message.sourceId() + ":" + message.lineNumber() + ")";
                switch (message.messageLevel()) {
                    case ERROR: Log.e(TAG, line); LauncherLog.add(LauncherActivity.this, 'E', line); break;
                    case WARNING: Log.w(TAG, line); LauncherLog.add(LauncherActivity.this, 'W', line); break;
                    default: Log.i(TAG, line); LauncherLog.add(LauncherActivity.this, 'I', line); break;
                }
                return true;
            }
        });
        // The page's renderer is its own process: while the launcher is hidden (a game on screen) Android may end it
        // to give the game its memory, as it may when it crashes. Unhandled, Android ends the app with it (Android 8
        // and newer); onRenderProcessGone below starts the launcher again instead.
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                Log.w(TAG, "the launcher page's renderer " + (detail.didCrash() ? "crashed" : "was ended for memory")
                        + " (priority " + detail.rendererPriorityAtExit() + "): starting the page again");
                if (view == webView) {
                    webView = null;  // nothing of the gone page is saved (onSaveInstanceState): the page loads afresh
                    view.destroy();
                    recreate();
                }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return serveAsset(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                final Uri url = request.getUrl();
                if (url.toString().startsWith(ORIGIN)) return false;
                // Links out of the launcher open in the phone's browser, as the desktop's open in the system's.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (Exception e) {
                    Log.w(TAG, "cannot open " + url, e);
                }
                return true;
            }
        });
        setContentView(webView);
        update = new AppUpdate(this);
        // Nothing to restore (a first start, or the page started again after its renderer went): the page itself.
        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(ORIGIN + "/index.html");
        }
    }

    private boolean hasLauncher() {
        return hasLauncher(this);
    }

    /** Whether this APK has the launcher's files (build.ps1 copies them in when it finds a launcher build). */
    static boolean hasLauncher(android.content.Context context) {
        try (InputStream in = context.getAssets().open("launcher/index.html")) {
            return in != null;
        } catch (IOException e) {
            return false;
        }
    }

    private static final Map<String, String> TYPES = new HashMap<>();
    static {
        TYPES.put("html", "text/html");
        TYPES.put("js", "application/javascript");
        TYPES.put("css", "text/css");
        TYPES.put("json", "application/json");
        TYPES.put("svg", "image/svg+xml");
        TYPES.put("png", "image/png");
        TYPES.put("jpg", "image/jpeg");
        TYPES.put("webp", "image/webp");
        TYPES.put("gif", "image/gif");
        TYPES.put("woff", "font/woff");
        TYPES.put("woff2", "font/woff2");
        TYPES.put("ttf", "font/ttf");
        TYPES.put("mp4", "video/mp4");
        TYPES.put("webm", "video/webm");
        TYPES.put("ogg", "audio/ogg");
        TYPES.put("mp3", "audio/mpeg");
        TYPES.put("wav", "audio/wav");
    }

    /** The launcher's files from assets/launcher, at ORIGIN; anything else goes to the network as usual. */
    private WebResourceResponse serveAsset(Uri url) {
        if (!url.toString().startsWith(ORIGIN)) return null;
        String path = url.getPath();
        if (path == null || path.isEmpty() || path.equals("/")) path = "/index.html";
        final String ext = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1).toLowerCase() : "";
        final String type = TYPES.containsKey(ext) ? TYPES.get(ext) : "application/octet-stream";
        if (path.startsWith(LiveStream.PATH)) return LiveStream.open(path);
        // The stock icons taken off the player's disc (StockIcons), where the Android build's GAME_ASSET_BASE_URL
        // (game_assets/types.ts) points.
        if (path.startsWith(GAME_ASSET_PATH)) {
            final File file = StockIcons.file(this, path.substring(GAME_ASSET_PATH.length()));
            if (file == null) return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
            try {
                return new WebResourceResponse(type, null, new java.io.FileInputStream(file));
            } catch (IOException e) {
                return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
            }
        }
        try {
            final InputStream in = getAssets().open("launcher" + path);
            final WebResourceResponse response = new WebResourceResponse(type, "utf-8", in);
            final Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", ORIGIN);
            response.setResponseHeaders(headers);
            return response;
        } catch (IOException e) {
            Log.w(TAG, "no launcher file " + path);
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        if (bridge != null) bridge.onLauncherShown();
        if (update != null) update.onResume();
    }

    /** The app started anew (DesktopBackend's switch): its backend is chosen once a process. */
    void restart() {
        startActivity(Intent.makeRestartActivityTask(new android.content.ComponentName(this, LauncherActivity.class)));
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    @Override
    protected void onPause() {
        if (update != null) update.onPause();
        new Thread(DesktopBackend::save, "backend-save").start();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    /** Full screen, as the desktop launcher's window has the whole of it (a swipe shows the bars). */
    private void hideSystemBars() {
        getWindow().setDecorFitsSystemWindows(false);
        final WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            controller.hide(WindowInsets.Type.systemBars());
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    /**
     * Android short of memory with the launcher hidden (a game on screen): the page's in-memory cache goes (its files
     * are the APK's, read again when it shows), so the game keeps more of it.
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && webView != null) {
            webView.clearCache(false);
            Log.i(TAG, "memory trim " + level + ": the launcher page's memory cache cleared");
        }
    }

    @Override
    protected void onDestroy() {
        if (update != null) update.onDestroy();
        if (webView != null) webView.destroy();
        super.onDestroy();
    }
}
