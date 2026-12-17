package net.brawlonline.emissary;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The app updates itself from the recomp's GitHub releases (.github/workflows/android.yml publishes each as
 * android-v<VERSION>[-<n>] with EmissaryRecomp-<tag>-Android-arm64.apk and SHA256SUMS, never as /releases/latest).
 * The launcher and the game are one APK, so one update brings both, and with them the online core matchmaking holds
 * every build to.
 *
 * Whenever the launcher shows (at most every CHECK_EVERY_MS), it reads the releases. A newer one (versionCode from
 * the tag, as android.yml makes it) downloads in the background on an unmetered network (a metered one asks first),
 * resuming a download cut off, and is checked against SHA256SUMS and against this app's signing key. Then, while no
 * game runs (installing ends the app's processes), the launcher asks once to install it; Android's installer takes it
 * from there (on Android 12 and newer without a second confirmation once the app installed the version before:
 * UPDATE_PACKAGES_WITHOUT_USER_ACTION). The first time, Android asks the player to let the app install apps. Android
 * doesn't let the app open itself again after the update: the player opens it.
 *
 * A copy signed with the debug key (a local build) can't take a release over it: it is told about a new release once
 * and pointed to the release's page.
 *
 * Matchmaking holds a phone to the desktop's newest release, so between a desktop release and its Android build the
 * app can't play online. When there is no newer release, the check also reads the desktop's feed (DESKTOP_FEED):
 * while the desktop is ahead of this app, the player is told once per desktop version why online play waits, and the
 * releases are read again every CHECK_SOON_MS while the launcher shows, so the Android build (which the release
 * workflow publishes, docs/android-hooks-updater.md in brawlonline.net) downloads as soon as it is out.
 */
final class AppUpdate {
    static final String TAG = "EmissaryUpdate";
    private static final long CHECK_EVERY_MS = 15 * 60 * 1000;
    /** While the desktop is ahead of this app: its Android build is on its way. */
    private static final long CHECK_SOON_MS = 2 * 60 * 1000;
    /**
     * Back in the launcher after at least this long away (a game, most often): matchmaking may just have turned the
     * phone away for its version, so the releases are read again now (at most every BACK_RECHECK_MS).
     */
    private static final long BACK_AFTER_MS = 30 * 1000;
    private static final long BACK_RECHECK_MS = 60 * 1000;
    /** How long the update button waits for its check before the launcher hears "nothing found". */
    private static final long BUTTON_WAIT_MS = 20 * 1000;
    private static final String DESKTOP_FEED = "https://brawlonline.net/updates/launcher/latest.yml";
    private static final Pattern FEED_VERSION = Pattern.compile("(?m)^version:\\s*[\"']?(\\d+\\.\\d+\\.\\d+)");
    private static final Pattern VERSION = Pattern.compile("^(\\d+)\\.(\\d+)\\.(\\d+)");
    private static final String APK_SUFFIX = "-Android-arm64.apk";
    private static final Pattern RELEASE_TAG = Pattern.compile("^android-v(\\d{1,3})\\.(\\d{1,2})\\.(\\d{1,2})(?:-(\\d{1,2}))?$");
    private static final String PREFS = "app_update";
    /** A test build's release notes: "versionCode: N" and "brawlOnline: X.Y.Z" (the fork's android-test-build.yml). */
    private static final Pattern TEST_CODE = Pattern.compile("(?m)^versionCode:\\s*(\\d+)");
    private static final Pattern TEST_VERSION = Pattern.compile("(?m)^\\s*brawlOnline:\\s*(\\d+\\.\\d+\\.\\d+)");

    /** A published release this app could update to. */
    static final class Release {
        String tag;
        long versionCode;
        String apkName;
        String apkUrl;
        long apkSize;
        String sumsUrl;
        String page;
        /** A test build's version to show (its tag is the same for every build), else null. */
        String label;
        /** The release's changelog as plain text (its notes before the first "---" line), or "". */
        String notes = "";

        String version() {
            return label != null ? label : tag.substring("android-v".length());
        }

        /** The download's file here: a test build's carries its versionCode, its asset's name being the same each time. */
        String file() {
            return label != null ? versionCode + "-" + apkName : apkName;
        }
    }

    private enum State { IDLE, CHECKING, DOWNLOADING, READY, INSTALLING }

    private static WeakReference<AppUpdate> current = new WeakReference<>(null);

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private State state = State.IDLE;
    private long lastCheck;
    private boolean resumed;
    private Release release;     // the newest release found, while it is newer than this app
    private File apk;            // its verified download (READY)
    private String declined;     // the tag the player put off this time the app runs
    private String desktopAhead; // the desktop's version while it is newer than this app and no release matches it
    private boolean askedPermission;
    private AlertDialog dialog;
    private long pausedAt;           // when the launcher went away (onPause), 0 while it shows
    private CountDownLatch buttonDone; // the update button's check under way: counted down with its answer
    private boolean[] buttonFound;

    AppUpdate(Activity activity) {
        this.activity = activity;
        this.prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        current = new WeakReference<>(this);
    }

    // --- the launcher's lifecycle -----------------------------------------------------------------------------------

    void onResume() {
        resumed = true;
        final long away = pausedAt == 0 ? 0 : android.os.SystemClock.elapsedRealtime() - pausedAt;
        pausedAt = 0;
        if (state == State.READY) {
            offerInstall();
            return;
        }
        if (state != State.IDLE) return;
        final long now = android.os.SystemClock.elapsedRealtime();
        final long every = desktopAhead != null ? CHECK_SOON_MS : CHECK_EVERY_MS;
        final boolean back = away >= BACK_AFTER_MS && now - lastCheck >= BACK_RECHECK_MS;
        if (lastCheck != 0 && now - lastCheck < every && !back) return;
        lastCheck = now;
        check();
    }

    void onPause() {
        resumed = false;
        pausedAt = android.os.SystemClock.elapsedRealtime();
        main.removeCallbacks(checkSoon);
    }

    /** While the desktop is ahead and the launcher shows: the releases again in CHECK_SOON_MS. */
    private final Runnable checkSoon = this::checkSoon;

    private void checkSoon() {
        if (!resumed || state != State.IDLE || activity.isFinishing()) return;
        lastCheck = android.os.SystemClock.elapsedRealtime();
        check();
    }

    void onDestroy() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    // --- the update button -----------------------------------------------------------------------------------------

    /**
     * The launcher's update button (the logo at the top left: checkForUpdate, on a bridge thread). Reads the releases
     * and the desktop's version now, whatever the time since the last check. A newer Brawl Online for Android
     * downloads (on mobile data it asks first) and then asks to install over this one, keeping its settings and
     * files; one already downloaded asks at once. While the desktop is ahead and its Android build isn't out yet,
     * the player is told so again. True when the player was told something here (the launcher then doesn't say
     * "up to date").
     */
    static boolean checkFromButton() {
        final AppUpdate u = current.get();
        if (u == null) return false;
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] found = {false};
        u.main.post(() -> u.buttonCheck(found, done));
        boolean answered = false;
        try {
            answered = done.await(BUTTON_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!answered) {  // a slow connection: the check goes on and says what it finds; not "No update available"
            u.main.post(() -> u.toast("Still checking for updates..."));
            return true;
        }
        return found[0];
    }

    private void buttonCheck(boolean[] found, CountDownLatch done) {
        declined = null;
        if (state == State.READY) {
            offerInstall();
            found[0] = true;
            done.countDown();
            return;
        }
        if (state == State.DOWNLOADING || state == State.INSTALLING) {
            if (state == State.DOWNLOADING && progressText != null) {
                showProgress();
            } else if (release != null) {
                toast("Brawl Online " + release.version() + " is downloading. It asks to install when it's done.");
            }
            found[0] = true;
            done.countDown();
            return;
        }
        if (buttonDone != null) buttonDone.countDown();  // an earlier press still waiting: this one answers
        buttonFound = found;
        buttonDone = done;
        if (state == State.IDLE) {
            lastCheck = android.os.SystemClock.elapsedRealtime();
            check();
        }  // CHECKING: the check under way answers the button
    }

    /** The button's check is done: tell the player what it found, and the launcher whether anything was. */
    private void answerButton(Release r, String ahead, boolean read) {
        if (buttonDone == null) return;
        boolean told = true;
        if (!read) {
            toast("Couldn't check for updates. Check the connection and try again.");
        } else if (r != null) {
            if (state == State.DOWNLOADING) showProgress();
        } else if (ahead != null) {
            tellDesktopAhead(ahead);
        } else {
            told = false;
        }
        buttonFound[0] = told;
        buttonDone.countDown();
        buttonDone = null;
        buttonFound = null;
    }

    // --- checking -------------------------------------------------------------------------------------------------

    private void check() {
        state = State.CHECKING;
        new Thread(() -> {
            Release found = null;
            boolean read = false;
            try {
                found = BuildConfig.UPDATE_TEST_RELEASE.isEmpty() ? newest(BuildConfig.UPDATE_FEED)
                        : testBuild(BuildConfig.UPDATE_TEST_RELEASE);
                read = true;
            } catch (Exception e) {
                Log.w(TAG, "releases unread (" + BuildConfig.UPDATE_FEED + "): " + e);
                // GitHub's API answers 60 reads an hour to an address, and a phone on mobile data often shares its
                // address with many: then the release page's own "latest" link, which has no such limit.
                if (BuildConfig.UPDATE_TEST_RELEASE.isEmpty()) {
                    try {
                        found = latestFromPage(BuildConfig.UPDATE_FEED);
                        read = true;
                    } catch (Exception e2) {
                        Log.w(TAG, "release page unread too: " + e2);
                    }
                }
            }
            final String ahead = found == null && read ? desktopAhead() : null;
            final Release r = found;
            final boolean wasRead = read;
            main.post(() -> {
                desktopAhead = ahead;
                onChecked(r);
                if (ahead != null) desktopAhead(ahead);
                answerButton(r, ahead, wasRead);
            });
        }, "app-update-check").start();
    }

    /** The newest android-v* release with an arm64 APK, when it is newer than this app; else null. */
    private Release newest(String feed) throws Exception {
        final JSONArray releases = new JSONArray(new String(get(feed, 1 << 22), StandardCharsets.UTF_8));
        Release best = null;
        for (int i = 0; i < releases.length(); i++) {
            final JSONObject r = releases.getJSONObject(i);
            if (r.optBoolean("draft") || r.optBoolean("prerelease")) continue;
            final String tag = r.optString("tag_name");
            final long code = versionCode(tag);
            if (code <= 0 || (best != null && code <= best.versionCode)) continue;
            final Release release = new Release();
            release.tag = tag;
            release.versionCode = code;
            release.page = r.optString("html_url");
            release.notes = changelog(r.optString("body"));
            final JSONArray assets = r.optJSONArray("assets");
            for (int j = 0; assets != null && j < assets.length(); j++) {
                final JSONObject a = assets.getJSONObject(j);
                final String name = a.optString("name");
                final String url = a.optString("browser_download_url");
                if (!url.startsWith("https://") && !BuildConfig.DEBUG) continue;
                if (name.endsWith(APK_SUFFIX)) {
                    release.apkName = name;
                    release.apkUrl = url;
                    release.apkSize = a.optLong("size");
                } else if (name.equals("SHA256SUMS")) {
                    release.sumsUrl = url;
                }
            }
            if (release.apkUrl != null && release.sumsUrl != null) best = release;
        }
        final long installed = installedVersionCode();
        Log.i(TAG, "newest release: " + (best == null ? "none" : best.tag + " (" + best.versionCode + ")")
                + ", this app " + installed);
        return best != null && best.versionCode > installed ? best : null;
    }

    /**
     * The newest release without GitHub's API (check()'s fallback): github.com/<repo>/releases/latest redirects to the
     * newest release's tag that is neither a draft nor a prerelease, and android.yml names its files after the tag.
     * No size and no changelog (the API's); the download is checked as any (SHA256SUMS, the signing key).
     */
    private Release latestFromPage(String feed) throws Exception {
        final Matcher repo = Pattern.compile("^https://api\\.github\\.com/repos/([^/]+/[^/]+)/releases").matcher(feed);
        if (!repo.find()) throw new Exception("not a GitHub releases feed: " + feed);
        final String base = "https://github.com/" + repo.group(1) + "/releases";
        final HttpURLConnection conn = open(base + "/latest");
        conn.setInstanceFollowRedirects(false);
        final String location;
        try {
            final int status = conn.getResponseCode();
            location = conn.getHeaderField("Location");
            if (status / 100 != 3 || location == null) throw new Exception("HTTP " + status + " from " + base + "/latest");
        } finally {
            conn.disconnect();
        }
        final Matcher tag = Pattern.compile("/releases/tag/(android-v[0-9][0-9A-Za-z.\\-]*)$").matcher(location);
        if (!tag.find()) throw new Exception("the latest release isn't an Android one: " + location);
        final Release release = new Release();
        release.tag = tag.group(1);
        release.versionCode = versionCode(release.tag);
        if (release.versionCode <= 0) throw new Exception("no version in " + release.tag);
        release.page = base + "/tag/" + release.tag;
        release.apkName = "BrawlOnline-" + release.tag + APK_SUFFIX;
        release.apkUrl = base + "/download/" + release.tag + "/" + release.apkName;
        release.sumsUrl = base + "/download/" + release.tag + "/SHA256SUMS";
        final long installed = installedVersionCode();
        Log.i(TAG, "newest release (release page): " + release.tag + " (" + release.versionCode + "), this app " + installed);
        return release.versionCode > installed ? release : null;
    }

    /**
     * The changelog in a release's notes, as plain text for the install popup: what comes before the first "---" line
     * (android.yml writes the robot's changelog there, then the install notes), when it starts with a "#" heading.
     * "## Heading" lines become "Heading:", "- item" lines "\u2022 item", the "# Title" line is left out (the popup
     * names the version), and it is cut at about 1500 characters.
     */
    static String changelog(String body) {
        if (body == null || !body.startsWith("# ")) return "";
        final StringBuilder out = new StringBuilder();
        for (String line : body.replace("\r", "").split("\n")) {
            if (line.trim().equals("---")) break;
            String t = line.trim();
            if (t.startsWith("# ")) continue;
            if (t.startsWith("## ")) t = t.substring(3).trim() + ":";
            else if (t.startsWith("- ") || t.startsWith("* ")) t = "\u2022 " + t.substring(2).trim();
            if (t.isEmpty() && (out.length() == 0 || out.toString().endsWith("\n\n"))) continue;
            if (out.length() + t.length() > 1500) {
                out.append("\u2026");
                break;
            }
            out.append(t).append('\n');
        }
        return out.toString().trim();
    }

    /**
     * A test build (EMISSARY_UPDATE_TEST_TAG): the one prerelease its workflow replaces with each build, with the
     * build's versionCode in its notes; the APK is checked as a release's is (SHA256SUMS, the same signing key).
     */
    private Release testBuild(String url) throws Exception {
        final JSONObject r = new JSONObject(new String(get(url, 1 << 20), StandardCharsets.UTF_8));
        final String notes = r.optString("body");
        final Matcher code = TEST_CODE.matcher(notes);
        if (r.optBoolean("draft") || !code.find()) return null;
        final Matcher version = TEST_VERSION.matcher(notes);
        final Release release = new Release();
        release.tag = r.optString("tag_name");
        release.versionCode = Long.parseLong(code.group(1));
        release.label = (version.find() ? version.group(1) : "") + " test (" + release.versionCode + ")";
        release.page = r.optString("html_url");
        final JSONArray assets = r.optJSONArray("assets");
        for (int j = 0; assets != null && j < assets.length(); j++) {
            final JSONObject a = assets.getJSONObject(j);
            final String name = a.optString("name");
            final String url2 = a.optString("browser_download_url");
            if (!url2.startsWith("https://")) continue;
            if (name.endsWith("-arm64.apk")) {
                release.apkName = name;
                release.apkUrl = url2;
                release.apkSize = a.optLong("size");
            } else if (name.equals("SHA256SUMS")) {
                release.sumsUrl = url2;
            }
        }
        final long installed = installedVersionCode();
        Log.i(TAG, "test build: " + release.versionCode + ", this app " + installed);
        return release.apkUrl != null && release.sumsUrl != null && release.versionCode > installed ? release : null;
    }

    /** The desktop's version when it is newer than this app's Brawl Online version (its versionName), else null. */
    private String desktopAhead() {
        try {
            final Matcher feed = FEED_VERSION.matcher(new String(get(DESKTOP_FEED, 1 << 16), StandardCharsets.UTF_8));
            if (!feed.find()) return null;
            final String desktop = feed.group(1);
            final String mine = installedInfo(0).versionName;
            final long d = versionNumber(desktop);
            final long m = versionNumber(mine);
            Log.i(TAG, "desktop " + desktop + ", this app " + mine);
            return d > 0 && m > 0 && d > m ? desktop : null;
        } catch (Exception e) {
            Log.w(TAG, "desktop feed unread: " + e);
            return null;
        }
    }

    /** major.minor.patch at the start of `version` as one number (major*10000 + minor*100 + patch); 0: not one. */
    static long versionNumber(String version) {
        final Matcher m = VERSION.matcher(version == null ? "" : version);
        if (!m.find()) return 0;
        return Long.parseLong(m.group(1)) * 10000 + Long.parseLong(m.group(2)) * 100 + Long.parseLong(m.group(3));
    }

    /** The desktop is ahead (no release matches it yet): said once per desktop version; the releases read again soon. */
    private void desktopAhead(String desktop) {
        main.removeCallbacks(checkSoon);
        if (resumed) main.postDelayed(checkSoon, CHECK_SOON_MS);
        if (desktop.equals(prefs.getString("told_desktop", null))) return;
        tellDesktopAhead(desktop);
    }

    private void tellDesktopAhead(String desktop) {
        prefs.edit().putString("told_desktop", desktop).apply();
        show(new AlertDialog.Builder(activity)
                .setTitle("Brawl Online " + desktop + " is out")
                .setMessage("Matchmaking takes this phone again once Brawl Online " + desktop + " for Android is out. "
                        + "It's on its way: the app gets it as soon as it's published (by itself on Wi-Fi) and then "
                        + "asks to install it.")
                .setPositiveButton("OK", null));
    }

    /** android.yml's versionCode of a release tag: major*1000000 + minor*10000 + patch*100 + build. 0: not one. */
    static long versionCode(String tag) {
        final Matcher m = RELEASE_TAG.matcher(tag == null ? "" : tag);
        if (!m.matches()) return 0;
        final long build = m.group(4) == null ? 0 : Long.parseLong(m.group(4));
        return Long.parseLong(m.group(1)) * 1000000 + Long.parseLong(m.group(2)) * 10000
                + Long.parseLong(m.group(3)) * 100 + build;
    }

    private void onChecked(Release r) {
        state = State.IDLE;
        release = r;
        if (r == null) {
            deleteDownloads(null);
            return;
        }
        if (!Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a")) {
            Log.i(TAG, r.tag + " is for arm64 phones; this one is " + Build.SUPPORTED_ABIS[0]);
            return;
        }
        if (debugSigned() && !BuildConfig.UPDATE_FEED_OVERRIDDEN) {
            // A local build: a release (the release key) cannot install over it.
            if (!r.tag.equals(prefs.getString("told", null))) {
                prefs.edit().putString("told", r.tag).apply();
                show(new AlertDialog.Builder(activity)
                        .setTitle("Brawl Online " + r.version() + " is out")
                        .setMessage("This copy is a local build, signed with a debug key, so it can't update itself. "
                                + "To get releases from now on, uninstall it and install the release's APK.")
                        .setPositiveButton("Open the release", (d, w) -> openPage(r))
                        .setNegativeButton("Later", null));
            }
            return;
        }
        final File done = downloaded(r);
        if (done.isFile()) {
            verifyThenReady(r, done);
        } else if (!isMetered()) {
            download(r);
        } else if (!r.tag.equals(declined)) {
            show(new AlertDialog.Builder(activity)
                    .setTitle("Update available")
                    .setMessage("Brawl Online " + r.version() + " is out (" + megabytes(r.apkSize)
                            + "). You're on mobile data: download it now?")
                    .setPositiveButton("Download", (d, w) -> download(r))
                    .setNegativeButton("On Wi-Fi", (d, w) -> declined = r.tag));
        }
    }

    // --- downloading ----------------------------------------------------------------------------------------------

    private File updateDir() {
        final File dir = new File(activity.getCacheDir(), "update");
        dir.mkdirs();
        return dir;
    }

    private File downloaded(Release r) {
        return new File(updateDir(), r.file());
    }

    /** Deletes every download but `keep`'s (an older release's, a newer one's left half done). */
    private void deleteDownloads(Release keep) {
        final File[] files = updateDir().listFiles();
        if (files == null) return;
        for (File f : files) {
            if (keep != null && (f.getName().equals(keep.file()) || f.getName().equals(keep.file() + ".part"))) continue;
            if (f.delete()) Log.i(TAG, "deleted " + f.getName());
        }
    }

    private void download(Release r) {
        state = State.DOWNLOADING;
        deleteDownloads(r);
        progressTitle = "Downloading Brawl Online " + r.version();
        progressText = "Starting (" + megabytes(r.apkSize) + ")";
        progressPercent = 0;
        showProgress();
        new Thread(() -> {
            String error = null;
            final File part = new File(updateDir(), r.file() + ".part");
            try {
                fetchTo(r.apkUrl, part, r.apkSize, (have, total) -> main.post(() -> progress(have, total)));
                final File done = downloaded(r);
                if (!part.renameTo(done)) throw new Exception("could not rename " + part);
            } catch (Exception e) {
                Log.w(TAG, "download of " + r.tag + " failed", e);
                error = e.getMessage();
            }
            final String failed = error;
            main.post(() -> {
                state = State.IDLE;
                hideProgress();
                if (failed != null) {
                    lastCheck = 0;  // the next time the launcher shows, it goes on from where it stopped
                    toast("The update's download stopped (" + failed + "); it goes on next time.");
                } else {
                    verifyThenReady(r, downloaded(r));
                }
            });
        }, "app-update-download").start();
    }

    interface Bytes {
        void at(long have, long total);
    }

    /** Downloads `url` into `part`, going on from its end when it is there (a Range request); `bytes` every ~1%. */
    private static void fetchTo(String url, File part, long size, Bytes bytes) throws Exception {
        final long have = part.isFile() ? part.length() : 0;
        final HttpURLConnection conn = open(url);
        if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            final int status = conn.getResponseCode();
            final boolean append = have > 0 && status == HttpURLConnection.HTTP_PARTIAL;
            if (status == 416 && have > 0) return;  // already whole
            if (status != HttpURLConnection.HTTP_OK && !append) throw new Exception("HTTP " + status);
            Log.i(TAG, (append ? "resuming at " + have + " bytes: " : "downloading: ") + url);
            long have2 = append ? have : 0;
            final long total = size > 0 ? size : (append ? have : 0) + Math.max(0, conn.getContentLengthLong());
            long told = -1;
            try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                final byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    have2 += n;
                    final long step = total > 0 ? have2 * 100 / total : have2 >> 20;
                    if (step != told) {
                        told = step;
                        bytes.at(have2, total);
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    /** The download's SHA-256 against the release's SHA256SUMS, then its package against this app's; READY when both match. */
    private void verifyThenReady(Release r, File file) {
        state = State.DOWNLOADING;
        new Thread(() -> {
            String problem;
            boolean otherKey = false;
            try {
                final String want = expectedSha256(r);
                final String have = sha256(file);
                if (want == null) {
                    problem = "SHA256SUMS does not list " + r.apkName;
                } else if (!want.equalsIgnoreCase(have)) {
                    problem = "the download is damaged (SHA-256 " + have + ", not " + want + ")";
                } else {
                    problem = checkPackage(file, r);
                    otherKey = problem != null && problem.startsWith("signed");
                }
            } catch (Exception e) {
                problem = String.valueOf(e.getMessage());
            }
            final String failed = problem;
            final boolean signedOtherwise = otherKey;
            main.post(() -> {
                if (failed == null) {
                    Log.i(TAG, r.tag + " downloaded and verified");
                    state = State.READY;
                    apk = file;
                    offerInstall();
                    return;
                }
                Log.w(TAG, r.tag + " not installed: " + failed);
                state = State.IDLE;
                file.delete();
                if (signedOtherwise) {
                    show(new AlertDialog.Builder(activity)
                            .setTitle("Brawl Online " + r.version() + " can't update this copy")
                            .setMessage("The release is signed with another key than this copy of the app, so Android "
                                    + "won't install it over it. Uninstall this one, then install the release's APK.")
                            .setPositiveButton("Open the release", (d, w) -> openPage(r))
                            .setNegativeButton("Later", null));
                } else {
                    lastCheck = 0;
                }
            });
        }, "app-update-verify").start();
    }

    private String expectedSha256(Release r) throws Exception {
        final String sums = new String(get(r.sumsUrl, 1 << 16), StandardCharsets.UTF_8);
        for (String line : sums.split("\n")) {
            final String[] parts = line.trim().split("\\s+", 2);
            if (parts.length == 2 && parts[1].replaceFirst("^\\*", "").equals(r.apkName)) return parts[0];
        }
        return null;
    }

    /** Null when the APK is this app, the release's version, and signed with this app's key; else why not. */
    private String checkPackage(File file, Release r) throws Exception {
        final PackageManager pm = activity.getPackageManager();
        final PackageInfo archive = pm.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (archive == null) return "the download is not an APK Android can read";
        if (!activity.getPackageName().equals(archive.packageName)) return "the download is " + archive.packageName;
        if (archive.getLongVersionCode() <= installedVersionCode()) {
            return "the download's version " + archive.getLongVersionCode() + " is not newer";
        }
        if (archive.signingInfo == null) return "signed with no key";
        final Signature[] mine = installedInfo(PackageManager.GET_SIGNING_CERTIFICATES).signingInfo.getSigningCertificateHistory();
        for (Signature theirs : archive.signingInfo.getApkContentsSigners()) {
            for (Signature s : mine) if (s.equals(theirs)) return null;
        }
        return "signed with another key";
    }

    // --- installing -----------------------------------------------------------------------------------------------

    private void offerInstall() {
        if (state != State.READY || release == null || apk == null || !resumed) return;
        if (gameRunning()) {
            Log.i(TAG, release.tag + " is ready: installing waits until the game is closed");
            return;
        }
        if (release.tag.equals(declined)) return;
        show(new AlertDialog.Builder(activity)
                .setTitle("Update ready")
                .setMessage("Brawl Online " + release.version() + " is downloaded. Installing closes the app for a "
                        + "moment; open it again when it's done."
                        + (release.notes.isEmpty() ? "" : "\n\nWhat's new:\n" + release.notes))
                .setPositiveButton("Install", (d, w) -> install())
                .setNegativeButton("Later", (d, w) -> declined = release.tag));
    }

    private void install() {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            if (askedPermission) {
                // Back from the setting without turning it on.
                askedPermission = false;
                toast("Updates need \"Install unknown apps\" turned on for this app.");
                return;
            }
            askedPermission = true;
            show(new AlertDialog.Builder(activity)
                    .setTitle("Allow updates")
                    .setMessage("To install its updates, this app needs Android's \"Install unknown apps\" permission. "
                            + "Turn it on, then come back.")
                    .setPositiveButton("Open settings", (d, w) -> activity.startActivity(new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.getPackageName()))))
                    .setNegativeButton("Later", (d, w) -> {
                        askedPermission = false;
                        declined = release.tag;
                    }));
            return;
        }
        askedPermission = false;
        state = State.INSTALLING;
        final File file = apk;
        final Release r = release;
        new Thread(() -> {
            try {
                commit(file, r);
            } catch (Exception e) {
                Log.e(TAG, "install of " + r.tag + " failed to start", e);
                main.post(() -> installFailed(e.getMessage()));
            }
        }, "app-update-install").start();
    }

    private void commit(File file, Release r) throws Exception {
        final PackageInstaller installer = activity.getPackageManager().getPackageInstaller();
        final PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(activity.getPackageName());
        params.setSize(file.length());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        final int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = session.openWrite("base.apk", 0, file.length())) {
                final byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                session.fsync(out);
            }
            final Intent status = new Intent(activity, Status.class).putExtra("tag", r.tag)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            final PendingIntent pending = PendingIntent.getActivity(activity, id, status,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            Log.i(TAG, "installing " + r.tag + " (session " + id + ")");
            session.commit(pending.getIntentSender());
        }
    }

    private void installFailed(String message) {
        state = State.READY;
        declined = release == null ? null : release.tag;
        show(new AlertDialog.Builder(activity)
                .setTitle("The update didn't install")
                .setMessage(message == null || message.isEmpty() ? "Android gave no reason." : message)
                .setPositiveButton("OK", null));
    }

    /**
     * Android's answers to the install (the session's status), as an activity without a window, so the confirmation
     * Android may need can be shown from it (the app is in front then). Success needs nothing: the app's processes
     * have ended, and Android lets no app open itself again from the background, so the player opens it.
     */
    public static final class Status extends Activity {
        @Override
        protected void onCreate(android.os.Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            final Intent intent = getIntent();
            final int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            final String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            Log.i(TAG, "install of " + intent.getStringExtra("tag") + ": status " + status
                    + (message == null ? "" : " (" + message + ")"));
            try {
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    @SuppressWarnings("deprecation")  // getParcelableExtra(String, Class) is Android 13's
                    final Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) startActivity(confirm);
                } else if (status != PackageInstaller.STATUS_SUCCESS) {
                    final AppUpdate update = current.get();
                    final String why = status == PackageInstaller.STATUS_FAILURE_ABORTED ? "The install was cancelled."
                            : status == PackageInstaller.STATUS_FAILURE_STORAGE ? "There isn't enough space on the phone."
                            : status == PackageInstaller.STATUS_FAILURE_CONFLICT || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE
                            ? "Android refused it over this copy (" + message + ")." : message;
                    if (update != null) update.main.post(() -> update.installFailed(why));
                }
            } catch (Exception e) {
                Log.w(TAG, "install status " + status + " not handled", e);
            }
            finish();
        }
    }

    // --- helpers --------------------------------------------------------------------------------------------------

    private void show(AlertDialog.Builder builder) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        dialog = builder.setCancelable(true).show();
    }

    // --- download progress: a dialog with a bar; Hide keeps the download going (the button shows it again) -------------

    private String progressTitle;
    private String progressText;
    private int progressPercent;
    private AlertDialog progressDialog;
    private ProgressBar progressBar;
    private TextView progressLabel;

    private void progress(long have, long total) {
        if (state != State.DOWNLOADING) return;
        progressPercent = total > 0 ? (int) Math.min(100, have * 100 / total) : 0;
        progressText = total > 0 ? megabytes(have) + " of " + megabytes(total) + " (" + progressPercent + "%)"
                : megabytes(have);
        if (progressDialog != null && progressDialog.isShowing()) {
            progressBar.setIndeterminate(total <= 0);
            progressBar.setProgress(progressPercent);
            progressLabel.setText(progressText);
        }
    }

    private void showProgress() {
        if (activity.isFinishing() || activity.isDestroyed() || progressTitle == null) return;
        if (progressDialog != null && progressDialog.isShowing()) return;
        final float dp = activity.getResources().getDisplayMetrics().density;
        final LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        final int pad = (int) (24 * dp);
        box.setPadding(pad, (int) (12 * dp), pad, 0);
        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(progressPercent);
        progressLabel = new TextView(activity);
        progressLabel.setText(progressText);
        progressLabel.setPadding(0, (int) (8 * dp), 0, 0);
        box.addView(progressBar);
        box.addView(progressLabel);
        progressDialog = new AlertDialog.Builder(activity)
                .setTitle(progressTitle)
                .setView(box)
                .setPositiveButton("Hide", null)
                .setCancelable(true)
                .show();
    }

    private void hideProgress() {
        if (progressDialog != null && progressDialog.isShowing()) progressDialog.dismiss();
        progressDialog = null;
        progressTitle = null;
        progressText = null;
    }

    private void toast(String text) {
        if (!activity.isFinishing()) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }

    private void openPage(Release r) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(r.page)));
        } catch (Exception e) {
            Log.w(TAG, "cannot open " + r.page, e);
        }
    }

    private boolean gameRunning() {
        final ActivityManager am = activity.getSystemService(ActivityManager.class);
        final String game = activity.getPackageName() + ":game";
        if (am == null || am.getRunningAppProcesses() == null) return false;
        for (ActivityManager.RunningAppProcessInfo p : am.getRunningAppProcesses()) {
            if (game.equals(p.processName)) return true;
        }
        return false;
    }

    private boolean isMetered() {
        final ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
        return cm != null && cm.isActiveNetworkMetered();
    }

    private PackageInfo installedInfo(int flags) throws PackageManager.NameNotFoundException {
        return activity.getPackageManager().getPackageInfo(activity.getPackageName(), flags);
    }

    private long installedVersionCode() {
        try {
            return installedInfo(0).getLongVersionCode();
        } catch (PackageManager.NameNotFoundException e) {
            return Long.MAX_VALUE;
        }
    }

    /** Whether this copy is signed with an Android debug key (a local build). */
    private boolean debugSigned() {
        try {
            final CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (Signature s : installedInfo(PackageManager.GET_SIGNING_CERTIFICATES).signingInfo.getApkContentsSigners()) {
                final X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(s.toByteArray()));
                if (cert.getSubjectX500Principal().getName().contains("CN=Android Debug")) return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "signing key unread", e);
        }
        return false;
    }

    private static HttpURLConnection open(String url) throws Exception {
        final HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "EmissaryRecomp-Android");
        if (url.contains("api.github.com")) conn.setRequestProperty("Accept", "application/vnd.github+json");
        return conn;
    }

    private static byte[] get(String url, int limit) throws Exception {
        final HttpURLConnection conn = open(url);
        try {
            final int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new Exception("HTTP " + status + " from " + url);
            try (InputStream in = conn.getInputStream()) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                final byte[] buf = new byte[1 << 14];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    if (out.size() > limit) throw new Exception(url + " is over " + limit + " bytes");
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String sha256(File file) throws Exception {
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            final byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) digest.update(buf, 0, n);
        }
        final StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
        return hex.toString();
    }

    private static String megabytes(long bytes) {
        return bytes > 0 ? String.format(Locale.ROOT, "%.0f MB", bytes / 1e6) : "about 220 MB";
    }
}
