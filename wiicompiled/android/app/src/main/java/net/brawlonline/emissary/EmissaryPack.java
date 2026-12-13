package net.brawlonline.emissary;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * EmissaryRecomp on Android, the add-on BrawlOnline downloads beside its built-in Dolphin, as the desktop launcher
 * downloads EmissaryRecomp (launcher/src/dolphin/emissary): the game's program (libmain.so, the recompiled game and
 * the runtime) and its runtime files (runtime/: Sys, the DSP coefficients, GPU drivers), from EmissaryRecomp's GitHub
 * release as EmissaryRecomp-&lt;tag&gt;-Android-&lt;abi&gt;.zip (tools/android/build.ps1 makes it, android.yml
 * publishes it), checked against the release's SHA256SUMS and unpacked into files/emissary/&lt;tag&gt;/.
 * GameActivity loads the program from there (its own Java and SDL's stay in the app).
 *
 * A development build may carry the program in the APK instead (build.ps1 -EmissaryInApk): then that one is what
 * plays, with nothing to download.
 *
 * The launcher's endpoints are the desktop's (emissary_getState, emissary_install, emissary_cancel, emissary_remove;
 * the emissary_state event), answered with its EmissaryState (launcher/src/dolphin/emissary/types.ts).
 */
final class EmissaryPack {
    private EmissaryPack() {}

    private static final String TAG = "EmissaryPack";
    static final String REPO = "kalomaze/EmissaryRecomp";
    /** The pack's format: GameActivity loads lib/libmain.so and sets WIICOMPILED_RUNTIME_DIR to runtime/. */
    static final int PACK_FORMAT = 1;
    private static final long RELEASES_EVERY_MS = 15 * 60 * 1000;
    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");

    /** What the newest release with an Android pack has. */
    static final class Release {
        String tag;
        String assetName;
        String url;
        long size;
        String sha256;
        String manifestUrl;
        JSONObject manifest;
        String page;

        /**
         * The pack's EmissaryRecomp version (manifest-android.json `version`, "v0.7.17"). The release's tag is the
         * app's ("android-v0.2.42"), whose numbers are not EmissaryRecomp's: compared with them, v0.7.16 looked newer
         * than android-v0.2.42, and no phone took the pack that fixed bug report #581.
         */
        String version() {
            return manifest != null && !manifest.optString("version").isEmpty() ? manifest.optString("version") : tag;
        }

        /**
         * The EmissaryRecomp commit it was built from (manifest-android.json `commit`), or null (packs before it was
         * written). A runtime change between EmissaryRecomp's versions keeps the version, and only this tells it.
         */
        String commit() {
            return manifest == null || manifest.optString("commit").isEmpty() ? null : manifest.optString("commit");
        }

        /** The Brawl Online core it was built against (manifest-android.json `brawlOnline`), or null. */
        String brawlOnline() {
            return manifest == null || manifest.optString("brawlOnline").isEmpty() ? null : manifest.optString("brawlOnline");
        }
    }

    /**
     * Whether the pack installed (its manifest.json's `version`, `brawlOnline` and `commit`) is at least the release's: a
     * newer EmissaryRecomp, the same one built against a newer core, or the same version and core from another commit
     * (the release is the newest one) is an update.
     */
    static boolean atLeast(String installedVersion, String installedCore, String installedCommit, Release r) {
        final int byVersion = compare(installedVersion, r.version());
        if (byVersion != 0) return byVersion > 0;
        final String core = r.brawlOnline();
        if (core != null && installedCore != null) {
            final int byCore = compare(installedCore, core);
            if (byCore != 0) return byCore > 0;
        }
        return r.commit() == null || r.commit().equals(installedCommit);
    }

    private static Release latest;
    private static String latestError;
    private static long latestAt;
    private static JSONObject job;
    private static String error;
    private static final AtomicBoolean cancel = new AtomicBoolean();

    // --- where it is ----------------------------------------------------------------------------------------------

    static String abi() {
        return Arrays.asList(Build.SUPPORTED_ABIS).contains("arm64-v8a") ? "arm64" : "x86_64";
    }

    static File root(Context c) {
        return new File(c.getFilesDir(), "emissary");
    }

    /** The unpacked pack in use, or null. */
    static File installed(Context c) {
        try {
            final String tag = new String(Files.readAllBytes(new File(root(c), "current").toPath()), StandardCharsets.UTF_8).trim();
            final File dir = new File(root(c), tag);
            return new File(dir, "lib/libmain.so").isFile() ? dir : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * A development build's program in the APK (build.ps1 -EmissaryInApk). Asked of the class loader: the APK keeps its
     * libraries uncompressed, so there is no libmain.so file in nativeLibraryDir to look for.
     */
    static boolean bundled(Context c) {
        return bundledPath(c) != null;
    }

    private static String bundledPath(Context c) {
        final ClassLoader loader = c.getClassLoader();
        return loader instanceof dalvik.system.BaseDexClassLoader
                ? ((dalvik.system.BaseDexClassLoader) loader).findLibrary("main") : null;
    }

    /** The program GameActivity loads: the APK's when it has one, else the downloaded pack's; null when neither. */
    static File program(Context c) {
        if (bundled(c)) return new File(bundledPath(c));
        final File pack = installed(c);
        return pack == null ? null : new File(pack, "lib/libmain.so");
    }

    /** The runtime's files: the pack's runtime/, or (a program in the APK) the APK's assets unpacked to files/runtime. */
    static File runtimeDir(Context c) {
        final File pack = bundled(c) ? null : installed(c);
        return pack != null ? new File(pack, "runtime") : new File(c.getFilesDir(), "runtime");
    }

    /**
     * The runtime's files an APK with the program in it unpacked (files/runtime), once the program is the downloaded
     * pack's: they are only the old APK's.
     */
    static void dropBundledRuntime(Context c) {
        if (!bundled(c)) Online.deleteRecursively(new File(c.getFilesDir(), "runtime"));
    }

    static boolean available(Context c) {
        return program(c) != null;
    }

    /** Programs found to play mods of Project+ or not, by path, size and time (a scan reads the whole program). */
    private static final java.util.Map<String, Boolean> playsModsSeen = new java.util.HashMap<>();
    private static final byte[] MODS_MARKER = "BRAWL_SD_IMAGE".getBytes(StandardCharsets.US_ASCII);

    /**
     * Whether the program plays a mod of Project+ on its own card: it reads BRAWL_SD_IMAGE
     * (runtime/src/hle/storage/sd_card.cpp), as the desktop asks a release for BRAWL_ONLINE_BOOT_FILE
     * (emissary.ts releaseFeatures plusFamily). An older one would play P+'s card with the mod's codes. A program in the
     * APK is this build's own runtime.
     */
    static boolean playsMods(Context c) {
        if (bundled(c)) return true;
        final File program = program(c);
        if (program == null) return false;
        final String key = program.getAbsolutePath() + ":" + program.length() + ":" + program.lastModified();
        synchronized (playsModsSeen) {
            final Boolean seen = playsModsSeen.get(key);
            if (seen != null) return seen;
        }
        boolean found = false;
        try (java.io.InputStream in = new java.io.FileInputStream(program)) {
            // The marker's first byte occurs nowhere else in it, so a match that breaks restarts at that byte (or none).
            final byte[] buf = new byte[1 << 20];
            int matched = 0;
            scan:
            for (int n; (n = in.read(buf)) > 0; ) {
                for (int i = 0; i < n; i++) {
                    if (buf[i] == MODS_MARKER[matched]) {
                        if (++matched == MODS_MARKER.length) {
                            found = true;
                            break scan;
                        }
                    } else {
                        matched = buf[i] == MODS_MARKER[0] ? 1 : 0;
                    }
                }
            }
        } catch (IOException e) {
            Log.w(TAG, "could not read " + program + ": " + e.getMessage());
            return false;
        }
        synchronized (playsModsSeen) {
            playsModsSeen.put(key, found);
        }
        Log.i(TAG, program + (found ? " plays" : " doesn't play") + " mods of Project+ on their own cards");
        return found;
    }

    private static JSONObject installedManifest(Context c) {
        final File pack = installed(c);
        if (pack == null) return null;
        try {
            return new JSONObject(new String(Files.readAllBytes(new File(pack, "manifest.json").toPath()), StandardCharsets.UTF_8));
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    // --- the launcher's EmissaryState --------------------------------------------------------------------------------

    static synchronized JSONObject state(Context c, boolean refresh) throws JSONException {
        if (refresh || latestAt == 0 || System.currentTimeMillis() - latestAt > RELEASES_EVERY_MS) readLatest();
        final boolean disc = new File(GameActivity.gameDir(c), "sys/main.dol").isFile();
        final boolean bundled = bundled(c);
        final File pack = installed(c);
        final JSONObject manifest = installedManifest(c);
        JSONObject installedJson = null;
        String installedVersion = null;
        if (bundled) {
            installedVersion = "v" + LauncherGame.appVersionName(c);
        } else if (manifest != null) {
            installedVersion = manifest.optString("version", pack.getName());
        }
        if (installedVersion != null) {
            installedJson = new JSONObject()
                    .put("version", installedVersion)
                    .put("programBytes", program(c).length())
                    .put("installedAt", "")
                    .put("playsOnline", Online.hasOnlineCard(c))
                    .put("brawlOnline", manifest == null ? JSONObject.NULL : manifest.optString("brawlOnline", null));
        }
        final boolean upToDate = bundled || latest == null || installedVersion == null
                || atLeast(installedVersion, manifest == null ? null : manifest.optString("brawlOnline", null),
                        manifest == null ? null : manifest.optString("commit", null), latest);
        final String status;
        if (LauncherGame.emissaryRunning(c)) status = "running";
        else if (job != null) status = "downloading";
        else if (!disc) status = "needsDisc";
        else if (installedVersion == null) status = latest == null && latestError == null ? "unavailable" : "notInstalled";
        else if (!upToDate) status = "updateAvailable";
        else status = "ready";
        return new JSONObject()
                .put("status", status)
                .put("folder", root(c).getAbsolutePath())
                .put("supported", true)
                .put("installed", installedJson == null ? JSONObject.NULL : installedJson)
                .put("gameFiles", disc ? new JSONObject().put("bytes", 0) : JSONObject.NULL)
                .put("gameFilesCurrent", disc)
                .put("discReady", disc)
                .put("latest", latest == null ? JSONObject.NULL : releaseJson(latest))
                .put("latestError", latestError == null ? JSONObject.NULL : latestError)
                .put("upToDate", upToDate)
                .put("downloadBytes", latest == null ? 0 : latest.size)
                .put("diskBytes", latest == null ? 0 : latest.manifest != null && latest.manifest.has("unpackedBytes")
                        ? latest.manifest.optLong("unpackedBytes") : latest.size * 3)
                .put("staged", JSONObject.NULL)
                .put("job", job == null ? JSONObject.NULL : job)
                .put("running", LauncherGame.emissaryRunning(c))
                .put("error", error == null ? JSONObject.NULL : error);
    }

    private static JSONObject releaseJson(Release r) throws JSONException {
        return new JSONObject()
                .put("assetName", r.assetName)
                .put("url", r.url)
                .put("size", r.size)
                .put("sha256", r.sha256 == null ? JSONObject.NULL : r.sha256)
                .put("version", r.version())
                .put("oldCpu", JSONObject.NULL)
                .put("manifestUrl", r.manifestUrl == null ? JSONObject.NULL : r.manifestUrl)
                .put("manifest", r.manifest == null ? JSONObject.NULL : r.manifest);
    }

    /** The newest release (not a draft or, but in a test build with EMISSARY_PACK_PRERELEASES, a prerelease) with this phone's pack. */
    private static void readLatest() {
        latestAt = System.currentTimeMillis();
        try {
            final JSONArray releases = new JSONArray(new String(get(BuildConfig.EMISSARY_PACK_FEED, 1 << 22),
                    StandardCharsets.UTF_8));
            final String suffix = "-Android-" + abi() + ".zip";
            Release best = null;
            for (int i = 0; i < releases.length() && best == null; i++) {
                final JSONObject r = releases.getJSONObject(i);
                if (r.optBoolean("draft") || (r.optBoolean("prerelease") && !BuildConfig.EMISSARY_PACK_PRERELEASES)) continue;
                final Release release = new Release();
                release.tag = r.optString("tag_name");
                release.page = r.optString("html_url");
                String sums = null;
                final JSONArray assets = r.optJSONArray("assets");
                for (int j = 0; assets != null && j < assets.length(); j++) {
                    final JSONObject a = assets.getJSONObject(j);
                    final String name = a.optString("name");
                    if (name.endsWith(suffix)) {
                        release.assetName = name;
                        release.url = a.optString("browser_download_url");
                        release.size = a.optLong("size");
                    } else if (name.equals("SHA256SUMS-android")
                            || (name.equals("SHA256SUMS") && sums == null)) {
                        // The pack's own sums on a release the desktop's SHA256SUMS is already on (android.yml).
                        sums = a.optString("browser_download_url");
                    } else if (name.equals("manifest-android.json")) {
                        release.manifestUrl = a.optString("browser_download_url");
                    }
                }
                if (release.url == null) continue;
                if (sums != null) release.sha256 = sumFor(sums, release.assetName);
                if (release.manifestUrl != null) {
                    release.manifest = new JSONObject(new String(get(release.manifestUrl, 1 << 16), StandardCharsets.UTF_8));
                }
                best = release;
            }
            latest = best;
            latestError = null;
            Log.i(TAG, "newest Android pack: " + (best == null ? "none" : best.tag + " " + best.assetName));
        } catch (Exception e) {
            latestError = "EmissaryRecomp's releases couldn't be read: " + e.getMessage();
            Log.w(TAG, latestError);
        }
    }

    private static String sumFor(String url, String name) throws IOException {
        for (String line : new String(get(url, 1 << 16), StandardCharsets.UTF_8).split("\n")) {
            final String[] parts = line.trim().split("\\s+", 2);
            if (parts.length == 2 && parts[1].replaceFirst("^\\*", "").equals(name)) return parts[0].toLowerCase(Locale.ROOT);
        }
        return null;
    }

    // --- install, cancel, remove ---------------------------------------------------------------------------------

    interface Progress {
        void changed();
    }

    /** emissary_install: the newest pack, downloaded (going on from a cut-off one), checked and unpacked. */
    static void install(Context c, Progress progress) throws IOException, JSONException {
        Release r;
        synchronized (EmissaryPack.class) {
            if (job != null) throw new IOException("EmissaryRecomp is already downloading.");
            readLatest();
            r = latest;
            if (r == null) throw new IOException(latestError != null ? latestError : "EmissaryRecomp has no Android release yet.");
            if (r.manifest != null && r.manifest.optInt("packFormat", PACK_FORMAT) > PACK_FORMAT) {
                throw new IOException("EmissaryRecomp " + r.tag + " needs a newer BrawlOnline app: update the app first.");
            }
            cancel.set(false);
            error = null;
            job = new JSONObject().put("kind", installed(c) == null ? "install" : "update").put("phase", "download")
                    .put("current", 0).put("total", r.size);
        }
        progress.changed();
        final File root = root(c);
        //noinspection ResultOfMethodCallIgnored
        root.mkdirs();
        final File part = new File(root, r.assetName + ".part");
        final File unpacked = new File(root, r.tag + ".partial");
        try {
            download(r, part, progress);
            if (r.sha256 != null) {
                final String have = sha256(part);
                if (!have.equals(r.sha256)) {
                    //noinspection ResultOfMethodCallIgnored
                    part.delete();
                    throw new IOException("the download is damaged (SHA-256 " + have + ", not " + r.sha256 + ")");
                }
            }
            synchronized (EmissaryPack.class) {
                job.put("phase", "unpack").put("current", 0).put("total", part.length());
            }
            progress.changed();
            Online.deleteRecursively(unpacked);
            unzip(part, unpacked);
            final File lib = new File(unpacked, "lib/libmain.so");
            if (!lib.isFile() || !new File(unpacked, "runtime").isDirectory()) {
                throw new IOException(r.assetName + " is not an EmissaryRecomp pack (no lib/libmain.so or runtime/)");
            }
            // Android 14 loads downloaded code only from a file that cannot be written.
            if (!lib.setReadOnly()) throw new IOException("cannot make " + lib + " read-only");
            if (!new File(unpacked, "manifest.json").isFile()) {
                final JSONObject written = new JSONObject().put("version", r.version());
                if (r.brawlOnline() != null) written.put("brawlOnline", r.brawlOnline());
                Files.write(new File(unpacked, "manifest.json").toPath(), written.toString().getBytes(StandardCharsets.UTF_8));
            }
            final File dir = new File(root, r.tag);
            Online.deleteRecursively(dir);
            if (!unpacked.renameTo(dir)) throw new IOException("cannot move " + unpacked + " into place");
            final File previous = installed(c);
            Files.write(new File(root, "current").toPath(), r.tag.getBytes(StandardCharsets.UTF_8));
            if (previous != null && !previous.equals(dir)) Online.deleteRecursively(previous);
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            Log.i(TAG, "EmissaryRecomp " + r.tag + " installed in " + dir);
        } catch (IOException | RuntimeException e) {
            Online.deleteRecursively(unpacked);
            synchronized (EmissaryPack.class) {
                error = cancel.get() ? null : e.getMessage();
            }
            if (cancel.get()) throw new IOException("cancelled");
            throw e;
        } finally {
            synchronized (EmissaryPack.class) {
                job = null;
            }
            progress.changed();
        }
    }

    /**
     * Play's check before EmissaryRecomp starts: a newer pack than the one installed is put in place first (one
     * downloading already is waited for), so an old pack with a bug a release fixed never runs while the fix is out.
     * A pack that can't be had (no network) leaves the installed one to play.
     */
    static void ensureCurrent(Context c, Progress progress) throws JSONException {
        if (bundled(c)) return;
        while (true) {
            synchronized (EmissaryPack.class) {
                if (job == null) break;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (!"updateAvailable".equals(state(c, true).optString("status"))) return;
        try {
            install(c, progress);
        } catch (IOException e) {
            Log.w(TAG, "EmissaryRecomp update before Play: " + e.getMessage() + "; the installed one plays");
        }
    }

    static boolean cancelled() {
        return cancel.get();
    }

    static void cancel() {
        cancel.set(true);
    }

    /** emissary_remove: the downloaded pack (not a program in the APK). */
    static synchronized void remove(Context c) {
        Online.deleteRecursively(root(c));
        error = null;
    }

    private static void download(Release r, File part, Progress progress) throws IOException, JSONException {
        long have = part.isFile() ? part.length() : 0;
        final HttpURLConnection conn = open(r.url);
        if (have > 0) conn.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            final int status = conn.getResponseCode();
            final boolean append = have > 0 && status == HttpURLConnection.HTTP_PARTIAL;
            if (!(have > 0 && status == 416)) {
                if (status != HttpURLConnection.HTTP_OK && !append) throw new IOException("HTTP " + status + " for " + r.assetName);
                if (!append) have = 0;
                try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                    final byte[] buf = new byte[1 << 16];
                    long last = 0;
                    for (int n; (n = in.read(buf)) > 0; ) {
                        if (cancel.get()) throw new IOException("cancelled");
                        out.write(buf, 0, n);
                        have += n;
                        if (have - last >= (2 << 20)) {
                            last = have;
                            synchronized (EmissaryPack.class) {
                                job.put("current", have);
                            }
                            progress.changed();
                        }
                    }
                }
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void unzip(File zip, File dir) throws IOException {
        final String root = dir.getCanonicalPath() + File.separator;
        try (ZipInputStream in = new ZipInputStream(new FileInputStream(zip))) {
            final byte[] buf = new byte[1 << 16];
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                if (cancel.get()) throw new IOException("cancelled");
                final File out = new File(dir, e.getName());
                if (!out.getCanonicalPath().startsWith(root)) throw new IOException("bad entry " + e.getName());
                if (e.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    out.mkdirs();
                    continue;
                }
                //noinspection ResultOfMethodCallIgnored
                out.getParentFile().mkdirs();
                try (OutputStream o = new FileOutputStream(out)) {
                    for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                }
            }
        }
    }

    // --- helpers --------------------------------------------------------------------------------------------------

    /** v0.7.11 against v0.7.12: by their three numbers. */
    static int compare(String a, String b) {
        final Matcher ma = VERSION.matcher(a), mb = VERSION.matcher(b);
        if (!ma.find() || !mb.find()) return a.compareTo(b);
        for (int i = 1; i <= 3; i++) {
            final int d = Integer.compare(Integer.parseInt(ma.group(i)), Integer.parseInt(mb.group(i)));
            if (d != 0) return d;
        }
        return 0;
    }

    private static HttpURLConnection open(String url) throws IOException {
        final HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "BrawlOnline-Android");
        if (url.contains("api.github.com")) conn.setRequestProperty("Accept", "application/vnd.github+json");
        return conn;
    }

    private static byte[] get(String url, int limit) throws IOException {
        final HttpURLConnection conn = open(url);
        try {
            final int status = conn.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new IOException("HTTP " + status + " from " + url);
            try (InputStream in = conn.getInputStream()) {
                final ByteArrayOutputStream out = new ByteArrayOutputStream();
                final byte[] buf = new byte[1 << 14];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    if (out.size() > limit) throw new IOException(url + " is over " + limit + " bytes");
                }
                return out.toByteArray();
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String sha256(File file) throws IOException {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new FileInputStream(file)) {
                final byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) digest.update(buf, 0, n);
            }
            final StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }
}
