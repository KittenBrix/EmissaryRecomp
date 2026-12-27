package net.brawlonline.emissary;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Looper;

import org.json.JSONArray;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowNetworkInfo;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Random;

/** The app's own updates: which release is offered, what of a download is trusted, and when it may install. */
@RunWith(RobolectricTestRunner.class)
public class AppUpdateTest {
    private static final Signature OURS = new Signature("aabb"), THEIRS = new Signature("ccdd");
    private static final String BASE = "https://github.com/KittenBrix/brawlonline.net/releases";
    private static final String APK = "BrawlOnline-android-v0.2.78-Android-arm64.apk";
    private static final String APK_URL = BASE + "/download/android-v0.2.78/" + APK;
    private static final String SUMS_URL = BASE + "/download/android-v0.2.78/SHA256SUMS";
    private static final String DESKTOP = "https://brawlonline.net/updates/launcher/latest.yml";

    private Phone phone;
    private AppUpdate update;
    private File cached;
    private final byte[] apk = new byte[300_000];

    @Before
    public void phoneOn0277() throws Exception {
        phone = new Phone();
        phone.running();
        new Random(1).nextBytes(apk);
        final PackageInfo mine = installed();
        mine.setLongVersionCode(27700);
        mine.versionName = "0.2.77";
        mine.signingInfo = signedWith(OURS);
        shadowOf(phone.activity.getPackageManager()).installPackage(mine);
        wifi(true);
        ShadowBuild.setSupportedAbis(new String[] {"arm64-v8a"});
        cached = new File(phone.activity.getCacheDir(), "update/" + APK);
        FakeWeb.put(DESKTOP, "version: 0.2.77\n");
        release(false);
        FakeWeb.put(APK_URL, apk);
        FakeWeb.put(SUMS_URL, "00  other.apk\n" + sha256(apk) + " *" + APK + "\n");
        theDownloadIs(27800, phone.activity.getPackageName(), OURS);
        update = new AppUpdate(phone.activity);
    }

    private PackageInfo installed() throws Exception {
        return phone.activity.getPackageManager().getPackageInfo(phone.activity.getPackageName(), 0);
    }

    private static SigningInfo signedWith(Signature... keys) {
        final SigningInfo info = new SigningInfo();
        shadowOf(info).setSignatures(keys);
        shadowOf(info).setPastSigningCertificates(keys);
        return info;
    }

    private static String sha256(byte[] data) throws Exception {
        final StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) hex.append(String.format("%02x", b));
        return hex.toString();
    }

    private void wifi(boolean on) {
        final int type = on ? ConnectivityManager.TYPE_WIFI : ConnectivityManager.TYPE_MOBILE;
        final ConnectivityManager network = (ConnectivityManager) phone.activity.getSystemService(Context.CONNECTIVITY_SERVICE);
        shadowOf(network).setDefaultNetworkActive(true);
        shadowOf(network).setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true,
                NetworkInfo.State.CONNECTED));
    }

    private void theDownloadIs(long version, String name, Signature key) {
        final PackageInfo archive = new PackageInfo();
        archive.packageName = name;
        archive.setLongVersionCode(version);
        archive.signingInfo = signedWith(key);
        shadowOf(phone.activity.getPackageManager()).setPackageArchiveInfo(cached.getPath(), archive);
    }

    private static org.json.JSONObject entry(String tag, boolean prerelease) throws Exception {
        final String apk = "BrawlOnline-" + tag + "-Android-arm64.apk";
        return Phone.json("tag_name", tag, "prerelease", prerelease, "html_url", BASE + "/tag/" + tag,
                "body", "# Title\n\n## New\n- A thing\n---\nInstall notes", "assets", new JSONArray()
                        .put(Phone.json("name", apk, "size", 300_000, "browser_download_url", BASE + "/download/" + tag + "/" + apk))
                        .put(Phone.json("name", "SHA256SUMS", "browser_download_url", BASE + "/download/" + tag + "/SHA256SUMS")));
    }

    private static void release(boolean prerelease) throws Exception {
        FakeWeb.put(BuildConfig.UPDATE_FEED, new JSONArray()
                .put(entry("android-v0.2.76", false))
                .put(entry("android-v0.2.78", prerelease))
                .put(entry("android-v0.2.77", false))
                .put(Phone.json("tag_name", "ios-v0.3.0", "assets", new JSONArray())).toString());
    }

    private static String dialog() {
        shadowOf(Looper.getMainLooper()).idle();
        final AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
        return d == null || !d.isShowing() || shadowOf(d).getTitle() == null ? null : shadowOf(d).getTitle().toString();
    }

    private void waitForDialog(String title) throws Exception {
        Phone.until("the dialog \"" + title + "\"", () -> title.equals(dialog()));
    }

    /** What is on its way has ended: no dialog came of it. */
    private void settle() throws Exception {
        // (Once for each step, look, download, check: the end of one starts the next on the main thread.)
        for (int i = 0; i < 4; i++) {
            Phone.until("the check's end", () -> Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().startsWith("app-update")));
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    @Test
    public void versionsAreNumbersAndroidCanCompare() {
        assertEquals(27700, AppUpdate.versionCode("android-v0.2.77"));
        assertEquals(27704, AppUpdate.versionCode("android-v0.2.77-4"));
        assertTrue(AppUpdate.versionCode("android-v0.3.0") > AppUpdate.versionCode("android-v0.2.99-99"));
        assertTrue(AppUpdate.versionCode("android-v1.0.0") > AppUpdate.versionCode("android-v0.99.99"));
        for (String no : new String[] {null, "", "v0.2.77", "ios-v0.2.77", "android-v0.2", "android-v0.2.77-beta", "android-v0.2.777"}) {
            assertEquals(no, 0, AppUpdate.versionCode(no));
        }
        assertEquals(277, AppUpdate.versionNumber("0.2.77-4"));
        assertEquals(0, AppUpdate.versionNumber("test"));
    }

    @Test
    public void changelogIsTheNotesBeforeTheLine() {
        assertEquals("New:\n\u2022 One\n\u2022 Two", AppUpdate.changelog("# 0.2.78\r\n\r\n## New\r\n- One\r\n* Two\r\n---\r\n- Install"));
        assertEquals("", AppUpdate.changelog("Install notes"));
        assertEquals("", AppUpdate.changelog(null));
        assertTrue(AppUpdate.changelog("# T\n" + "- a line of it\n".repeat(400)).length() <= 1510);
    }

    @Test
    public void aNewReleaseDownloadsOnWifiAndAsksToInstall() throws Exception {
        update.onResume();
        waitForDialog("Update ready");
        assertArrayEquals(apk, Files.readAllBytes(cached.toPath()));
        final String text = shadowOf(ShadowAlertDialog.getLatestAlertDialog()).getMessage().toString();
        assertTrue(text, text.contains("0.2.78") && text.contains("A thing") && !text.contains("Install notes"));
    }

    @Test
    public void aPrereleaseIsNeverOffered() throws Exception {
        release(true);
        update.onResume();
        settle();
        assertNull(dialog());
        assertFalse(cached.exists());
    }

    @Test
    public void onMobileDataItAsksBeforeItDownloads() throws Exception {
        wifi(false);
        update.onResume();
        waitForDialog("Update available");
        assertFalse(FakeWeb.asked.contains(APK_URL));
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        waitForDialog("Update ready");
    }

    @Test
    public void withoutGithubsApiTheReleasePageIsRead() throws Exception {
        FakeWeb.put(BuildConfig.UPDATE_FEED, "").status = 403;
        final FakeWeb.Page latest = FakeWeb.put(BASE + "/latest", "");
        latest.status = 302;
        latest.location = BASE + "/tag/android-v0.2.78";
        update.onResume();
        waitForDialog("Update ready");
    }

    @Test
    public void aStoppedDownloadGoesOnFromWhereItStopped() throws Exception {
        final FakeWeb.Page file = FakeWeb.put(APK_URL, apk);
        file.drops = 1;
        file.dropAfter = 100_000;
        update.onResume();
        settle();
        assertNull(dialog());
        assertEquals(100_000, new File(cached.getPath() + ".part").length());
        update.onResume();
        waitForDialog("Update ready");
        assertTrue(FakeWeb.asked.toString(), FakeWeb.asked.contains(APK_URL + " 100000-"));
        assertArrayEquals(apk, Files.readAllBytes(cached.toPath()));
    }

    @Test
    public void aDamagedDownloadIsThrownAway() throws Exception {
        FakeWeb.put(SUMS_URL, "00" + sha256(apk).substring(2) + "  " + APK + "\n".replace("00", "ff"));
        FakeWeb.put(APK_URL, new byte[300_000]);
        update.onResume();
        settle();
        assertNull(dialog());
        assertFalse(cached.exists());
    }

    /** The checksum list could not be read: that says nothing about the download, which is kept for the next try. */
    @Test
    public void aGoodDownloadIsKeptWhenItCannotBeCheckedYet() throws Exception {
        FakeWeb.remove(SUMS_URL);
        update.onResume();
        settle();
        assertNull(dialog());
        assertTrue("the download was thrown away", cached.isFile());
        FakeWeb.put(SUMS_URL, sha256(apk) + "  " + APK + "\n");
        FakeWeb.asked.clear();
        update.onResume();
        waitForDialog("Update ready");
        assertFalse("downloaded again", FakeWeb.asked.contains(APK_URL));
    }

    @Test
    public void anotherAppsOrAnotherKeysApkIsNotInstalled() throws Exception {
        theDownloadIs(27800, "com.example.other", OURS);
        update.onResume();
        settle();
        assertNull(dialog());
        assertFalse(cached.exists());
        theDownloadIs(27800, phone.activity.getPackageName(), THEIRS);
        update.onResume();
        waitForDialog("Brawl Online 0.2.78 can't update this copy");
        assertFalse(cached.exists());
    }

    @Test
    public void aDownloadNoNewerThanThisAppIsNotInstalled() throws Exception {
        theDownloadIs(27700, phone.activity.getPackageName(), OURS);
        update.onResume();
        settle();
        assertNull(dialog());
    }

    @Test
    public void nothingIsInstalledOverARunningGame() throws Exception {
        for (String engine : new String[] {":game", ":dolphin"}) {
            phone = new Phone();
            phoneOn0277();
            if (engine.equals(":dolphin")) phone.dolphinPlays();
            else phone.running(engine);
            update.onResume();
            settle();
            assertNull("asked to install while " + engine + " runs", dialog());
            assertTrue(cached.isFile());
            // The game closed and the launcher is back.
            if (engine.equals(":dolphin")) phone.dolphinClosed();
            else phone.running();
            update.onPause();
            update.onResume();
            waitForDialog("Update ready");
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
        }
    }

    /** Dolphin's process stays after its game (its settings were open): that is no game. */
    @Test
    public void anIdleDolphinDoesNotHoldAnUpdateBack() throws Exception {
        phone.running(":dolphin");
        update.onResume();
        waitForDialog("Update ready");
    }

    @Test
    public void laterMeansNotAgainThisTime() throws Exception {
        update.onResume();
        waitForDialog("Update ready");
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        settle();
        update.onPause();
        update.onResume();
        settle();
        assertNull(dialog());
    }

    @Test
    public void releasesAreReadEveryQuarterHourOrAfterAGame() throws Exception {
        release(true);  // nothing to offer
        update.onResume();
        settle();
        final Runnable backAndForth = () -> {
            update.onPause();
            update.onResume();
        };
        FakeWeb.asked.clear();
        backAndForth.run();
        settle();
        assertEquals("[]", FakeWeb.asked.toString());
        update.onPause();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(90));
        update.onResume();
        settle();
        assertTrue(FakeWeb.asked.contains(BuildConfig.UPDATE_FEED));
        FakeWeb.asked.clear();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(16));
        backAndForth.run();
        settle();
        assertTrue(FakeWeb.asked.contains(BuildConfig.UPDATE_FEED));
    }

    @Test
    public void theDesktopBeingAheadIsSaidOnce() throws Exception {
        release(true);
        FakeWeb.put(DESKTOP, "version: \"0.2.78\"\npath: x\n");
        update.onResume();
        waitForDialog("Brawl Online 0.2.78 is out");
        ShadowAlertDialog.getLatestAlertDialog().dismiss();
        FakeWeb.asked.clear();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(3));
        settle();
        assertTrue("its Android build is looked for", FakeWeb.asked.contains(BuildConfig.UPDATE_FEED));
        assertNull(dialog());
    }

    @Test
    public void theUpdateButtonSaysWhetherItFoundAnything() throws Exception {
        release(true);
        update.onResume();
        settle();
        assertFalse(press());
        release(false);
        assertTrue(press());
        waitForDialog("Update ready");
    }

    private boolean press() throws Exception {
        final java.util.concurrent.CompletableFuture<Boolean> answer = new java.util.concurrent.CompletableFuture<>();
        new Thread(() -> answer.complete(AppUpdate.checkFromButton())).start();
        Phone.until("the button's answer", answer::isDone);
        assertNotNull(answer.get());
        return answer.get();
    }
}
