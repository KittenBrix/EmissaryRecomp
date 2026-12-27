package net.brawlonline.emissary.dolphin;

import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import androidx.fragment.app.FragmentActivity;

import org.dolphinemu.dolphinemu.activities.EmulationActivity;
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting;
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig;
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.Iterator;

/**
 * The launcher's Play with Dolphin, in Dolphin's process: once Dolphin's directories are set up, the settings the
 * desktop launcher gives its netplay Dolphin (dolphin/netplay_args.ts, config.ts) go into Dolphin.ini, then
 * Project+'s netplay launcher boots, which loads the disc DefaultISO names. Extras (the app's DolphinEngine): the
 * launcher DOL to boot, the extracted disc's sys/main.dol, the online SD card.
 *
 * It turns the screen to Dolphin's "Screen Orientation During Emulation" first (it is not recreated by the turn:
 * configChanges) and starts the game once the screen has turned: the launcher is often upright, and an emulation
 * screen started there turns itself and is recreated, which left the touch controls unregistered from the
 * GameCube controller they drive (the old screen's overlay unregistered it after the new one registered).
 */
public class DolphinPlayActivity extends FragmentActivity {
    private static final String TAG = "BrawlOnlineDolphin";
    private static final String EXTRA_BOOT = "net.brawlonline.emissary.dolphin.BOOT";
    private static final String EXTRA_DISC = "net.brawlonline.emissary.dolphin.DISC";
    private static final String EXTRA_CARD = "net.brawlonline.emissary.dolphin.CARD";
    /** What goes on the card with the player's skins, or none (the app's SkinsNative.playCards). */
    private static final String EXTRA_CARD_LIST = "net.brawlonline.emissary.dolphin.CARD_LIST";
    /** Whether a texture pack of the player's is on. */
    private static final String EXTRA_TEXTURES = "net.brawlonline.emissary.dolphin.TEXTURES";
    private static final String EXTRA_ROOM = "net.brawlonline.emissary.dolphin.ROOM";
    /** Settings for this game alone, as JSON {"File.Section.Key": "value"} (the desktop's -C, the app's DesktopBackend). */
    private static final String EXTRA_CONFIG = "net.brawlonline.emissary.dolphin.CONFIG";
    private static final String EXTRA_REPLAY_COMM = "net.brawlonline.emissary.dolphin.REPLAY_COMM";
    /** A game added on the launcher's Games page (Brawl Online test build): its disc image, booted as it is. */
    private static final String EXTRA_GAME = "net.brawlonline.emissary.dolphin.GAME";

    private static final String DOLPHIN = "Dolphin", GFX = "GFX";
    private static final int BASE = NativeConfig.LAYER_BASE;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // A game the player added (a content:// document; Dolphin's ContentHandler opens it): no room, no replay, no
        // card of Brawl Online's (Project+'s card left alone), the player's own settings otherwise.
        final String game = getIntent().getStringExtra(EXTRA_GAME);
        if (game != null) {
            try {
                Os.unsetenv("PPR_MODS_ROOM");
                Os.unsetenv("BRAWL_ONLINE_REPLAY_COMM");
                Os.unsetenv("BRAWL_ONLINE_MOBILE_DATA");
                Os.unsetenv("BRAWL_ONLINE_SWING_DELAY");
                Os.unsetenv("BRAWL_ONLINE_STEADY_PATH");
            } catch (ErrnoException e) {
                Log.w(TAG, "unsetenv", e);
            }
            new AfterDirectoryInitializationRunner().runWithLifecycle(this, () -> {
                NativeConfig.setBoolean(BASE, DOLPHIN, "Core", "WiiSDCard", false);
                setCardList(null);
                NativeConfig.setBoolean(BASE, DOLPHIN, "Analytics", "PermissionAsked", true);
                NativeConfig.save(BASE);
                DolphinGamepad.askAdapterPermission(this, () -> {
                    if (!isFinishing() && !isDestroyed()) start(game, null);
                });
            });
            return;
        }
        final String boot = getIntent().getStringExtra(EXTRA_BOOT);
        final String disc = getIntent().getStringExtra(EXTRA_DISC);
        final String card = getIntent().getStringExtra(EXTRA_CARD);
        if (boot == null || disc == null || card == null) {
            finish();
            return;
        }
        // An Other Games room (the app's android:playRoom, the desktop's --mods-room): Dolphin's room code reads it from
        // PPR_MODS_ROOM before boot (Online::ModsRoom::FromEnvironment); any other game: none.
        try {
            final String room = getIntent().getStringExtra(EXTRA_ROOM);
            if (room != null) Os.setenv("PPR_MODS_ROOM", room, true);
            else Os.unsetenv("PPR_MODS_ROOM");
        } catch (ErrnoException e) {
            Log.w(TAG, "PPR_MODS_ROOM", e);
        }
        // A playback (the launcher's replays and spectating, Dolphin picked in Settings > Game): the comm file the
        // desktop gives its playback Dolphin as -i, read before boot (MainAndroid.cpp Run); any other game: none.
        final String replayComm = getIntent().getStringExtra(EXTRA_REPLAY_COMM);
        try {
            if (replayComm != null) Os.setenv("BRAWL_ONLINE_REPLAY_COMM", replayComm, true);
            else Os.unsetenv("BRAWL_ONLINE_REPLAY_COMM");
        } catch (ErrnoException e) {
            Log.w(TAG, "BRAWL_ONLINE_REPLAY_COMM", e);
        }
        // On mobile data a frame more of input delay on a profile (core GameplaySession.cpp MobileDataFrames), read at
        // each game's start: the app's NetworkWatch.onMobileData, from the network the game will be held on.
        try {
            if (Boolean.TRUE.equals(AppCalls.call("NetworkWatch", "onMobileData", new Class<?>[] {Context.class}, this))) {
                Os.setenv("BRAWL_ONLINE_MOBILE_DATA", "1", true);
                Log.i(TAG, "on mobile data: a frame more of input delay on a profile");
            } else {
                Os.unsetenv("BRAWL_ONLINE_MOBILE_DATA");
            }
            // The profile's delay follows how much the round trip swings before each game (core
            // GameplaySession.cpp SwingDelay): a phone's link, Wi-Fi or mobile data, swings more than a desktop's.
            Os.setenv("BRAWL_ONLINE_SWING_DELAY", "1", true);
            // A player with IPv4 and IPv6 is sent to over the steadier of the two (core SteadyPath).
            Os.setenv("BRAWL_ONLINE_STEADY_PATH", "1", true);
        } catch (ErrnoException e) {
            Log.w(TAG, "BRAWL_ONLINE_MOBILE_DATA", e);
        }
        new AfterDirectoryInitializationRunner().runWithLifecycle(this, () -> {
            applySettings(disc, card);
            setCardList(getIntent().getStringExtra(EXTRA_CARD_LIST));
            // A GameCube adapter: Android's question to use it now, over the launcher, not over the starting game (a
            // playback has nobody playing: nothing to ask).
            final Runnable start = () -> {
                if (!isFinishing() && !isDestroyed()) start(boot, replayComm);
            };
            if (replayComm != null) start.run();
            else DolphinGamepad.askAdapterPermission(this, start);
        });
    }

    /** The controller set up, then the game booted once the screen has turned (after askAdapterPermission). */
    private void start(String boot, String replayComm) {
        DolphinGamepad.setUp(this);
        NativeConfig.save(BASE);
        // Nothing plays in a playback: no touch controls, for this run only (the current run's layer, cleared when
        // the emulation ends), so the player's own setting stays.
        if (replayComm != null) {
            NativeConfig.setBoolean(NativeConfig.LAYER_CURRENT, DOLPHIN, "Android", "ShowInputOverlay", false);
        }
        // A texture pack is on: custom textures for this run, likewise, each read when the game first shows it (all of a
        // pack read at the start is more memory than a phone has).
        if (getIntent().getBooleanExtra(EXTRA_TEXTURES, false)) {
            NativeConfig.setBoolean(NativeConfig.LAYER_CURRENT, GFX, "Settings", "HiresTextures", true);
            NativeConfig.setBoolean(NativeConfig.LAYER_CURRENT, GFX, "Settings", "CacheHiresTextures", false);
        }
        applyConfig(getIntent().getStringExtra(EXTRA_CONFIG));
        try {
            if (!BrawlOnlineApplication.runningMarker(this).createNewFile()) Log.i(TAG, "game marker already there");
        } catch (IOException e) {
            Log.w(TAG, "game marker", e);
        }
        final int orientation = IntSetting.MAIN_EMULATION_ORIENTATION.getInt();
        setRequestedOrientation(orientation);
        pendingBoot = boot;
        if (turned(orientation)) {
            launch();
        } else {
            // Not before the screen has turned (onConfigurationChanged), and at the latest in a second.
            new Handler(Looper.getMainLooper()).postDelayed(this::launch, 1000);
        }
    }

    /** On the current run's layer: over the player's settings, and gone with the game. */
    private static void applyConfig(String json) {
        if (json == null) return;
        try {
            final JSONObject config = new JSONObject(json);
            for (Iterator<String> keys = config.keys(); keys.hasNext(); ) {
                final String key = keys.next();
                final String[] at = key.split("\\.", 3);
                NativeConfig.setString(NativeConfig.LAYER_CURRENT, at[0].equals("Graphics") ? GFX : at[0], at[1], at[2], config.getString(key));
            }
            Log.i(TAG, "for this game: " + json);
        } catch (JSONException e) {
            Log.e(TAG, "the game's settings", e);
        }
    }

    private String pendingBoot;

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (pendingBoot != null && turned(getRequestedOrientation())) launch();
    }

    private void launch() {
        final String boot = pendingBoot;
        if (boot == null || isFinishing()) return;
        pendingBoot = null;
        Log.i(TAG, "booting " + boot);
        EmulationActivity.launch(this, boot, false, true);
    }

    /** The screen already is as `orientation` wants it (any orientation for one that takes either). */
    private boolean turned(int orientation) {
        final int now = getResources().getConfiguration().orientation;
        switch (orientation) {
            case ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
                return now == Configuration.ORIENTATION_LANDSCAPE;
            case ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
                return now == Configuration.ORIENTATION_PORTRAIT;
            default:
                return true;
        }
    }

    /** Dolphin's own setting for it stays between games, so every start sets it: "" for none. */
    private static void setCardList(String list) {
        NativeConfig.setString(BASE, DOLPHIN, "Core", "WiiSDCardList", list == null ? "" : list);
        NativeConfig.save(BASE);
    }

    /** What the desktop launcher passes its netplay Dolphin, as settings (Android's Dolphin has no command line). */
    static void applySettings(String disc, String card) {
        // The disc Project+'s launcher boots; the online card (P+ with Brawl Online's plugin), image only.
        NativeConfig.setString(BASE, DOLPHIN, "Core", "DefaultISO", disc);
        NativeConfig.setString(BASE, DOLPHIN, "General", "WiiSDCardPath", card);
        NativeConfig.setBoolean(BASE, DOLPHIN, "Core", "WiiSDCard", true);
        NativeConfig.setBoolean(BASE, DOLPHIN, "Core", "WiiSDCardEnableFolderSync", false);
        // The settings every player's game must share (netplay_args.ts WII_SETTINGS_CONFIG_ARGS: 16:9).
        NativeConfig.setBoolean(BASE, "SYSCONF", "IPL", "AR", true);
        // No analytics question over the game.
        NativeConfig.setBoolean(BASE, DOLPHIN, "Analytics", "PermissionAsked", true);
        // The touch controls of GameCube controller 1 (Brawl Online's port) unless the player picked others.
        if (NativeConfig.getInt(BASE, DOLPHIN, "Android", "OverlayWiiController", -1) == -1) {
            NativeConfig.setInt(BASE, DOLPHIN, "Android", "OverlayWiiController", 0);
        }
        // A log a player can send (netplay_args.ts LOGGING_CONFIG_ARGS): Logs/dolphin.log in the User folder.
        NativeConfig.setBoolean(BASE, "Logger", "Options", "WriteToFile", true);
        NativeConfig.setInt(BASE, "Logger", "Options", "Verbosity", 4);
        for (String log : new String[] {"Brawlback", "NETPLAY", "MASTER", "BOOT", "CORE", "OSREPORT"}) {
            NativeConfig.setBoolean(BASE, "Logger", "Logs", log, true);
        }
        NativeConfig.save(BASE);
    }
}
