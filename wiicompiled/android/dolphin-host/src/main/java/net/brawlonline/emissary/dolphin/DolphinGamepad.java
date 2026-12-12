package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;

import androidx.core.content.ContextCompat;

import org.dolphinemu.dolphinemu.features.input.model.ControllerInterface;
import org.dolphinemu.dolphinemu.features.input.model.MappingCommon;
import org.dolphinemu.dolphinemu.features.input.model.controlleremu.EmulatedController;
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * A controller for the game, set up before each Dolphin start (DolphinPlayActivity), on the launcher's controller
 * menu > Configure (DolphinControllersActivity) and when a controller connects or goes while a game is on screen
 * (HotPlug), from lanehdh1-lab's Brawl Online Android app (BrawlGamepad.kt):
 * <ul>
 * <li>a GameCube controller adapter (Nintendo's, or a Mayflash / other adapter switched to "Wii U") plays as the desktop
 *   has it: every GameCube port is the adapter, so the controller plays from whichever of the adapter's four ports it
 *   is in (online the core takes the first port with a controller in it, Machine::PickLocal). Android's question to let
 *   the app use it is asked before the game starts (askAdapterPermission), over the launcher, not over the game;</li>
 * <li>a Mayflash adapter switched to "PC" (and its EVORETRO-style clones, 0079:1843/1844/1846) is four plain gamepads to
 *   Android, each with numbered buttons: port 1 gets the desktop's Mayflash layout (Sys/Profiles/GCPad/Controller
 *   setup.ini) in Android's names;</li>
 * <li>a Bluetooth or USB gamepad (Xbox, PlayStation, Switch Pro, 8BitDo, most Android pads) gets port 1 mapped to it,
 *   laid out as a GameCube controller: A south, B west, X east, Y north, Z on the right bumper, L/R on the triggers
 *   (analog, a full press shields) and the left bumper as a second L, the right stick as the C-Stick. Which of the
 *   pad's axes are its right stick and which its triggers depends on whether Android knows the pad (a key layout
 *   file: LTRIGGER/RTRIGGER/BRAKE/GAS) or only its kernel driver does (xpad and friends: right stick RX/RY, triggers
 *   Z/RZ; a plain HID pad: right stick Z/RZ): see layoutOf. When that can't be told, the C-Stick and the analog
 *   triggers are left unmapped (a trigger read as a stick would hold the C-Stick down all game) and Configure says
 *   so;</li>
 * <li>a plain HID gamepad with only numbered buttons (no Android layout, no gamepad driver) gets the common
 *   PlayStation-style DirectInput order guessed: 1 triangle, 2 circle, 3 cross, 4 square, 5/6 L1/R1, 7/8 L2/R2,
 *   10 Start.</li>
 * </ul>
 * The touch controls are hidden while a controller plays and come back when it is gone. A mapping changed by hand in
 * Dolphin's controller settings for the same controller is kept: port 1 is rewritten only when it is not that
 * controller's, or when it still is the layout this class wrote for it before and that layout has changed since
 * (an older version's guess). What this set (the adapter's ports, the hidden touch controls) is put back when the
 * controller is gone, so a later start without it still has a controller.
 *
 * Each setUp writes what it saw to the User folder's Logs/controllers.txt, which the launcher's Download logs and bug
 * reports carry, so a controller that doesn't play can be looked at from a player's logs.
 */
final class DolphinGamepad {
    private static final String TAG = "BrawlOnlineDolphin";
    private static final String DOLPHIN = "Dolphin";
    private static final int BASE = NativeConfig.LAYER_BASE;
    private static final int SI_NONE = 0;          // SIDEVICE_NONE
    private static final int GC_CONTROLLER = 6;    // SIDEVICE_GC_CONTROLLER
    private static final int WIIU_ADAPTER = 12;    // SIDEVICE_WIIU_ADAPTER
    private static final int PORTS = 4;
    private static final int NINTENDO_VID = 0x057E;
    private static final int GC_ADAPTER_PID = 0x0337;
    private static final int DRAGONRISE_VID = 0x0079;
    private static final String PROFILE_NAME = "Brawl Online Controller";
    private static final String PREFS = "brawl_gamepad";
    private static final String KEY_OVERLAY_HIDDEN = "overlay_hidden_for_pad";
    /** An older version's marker: it set port 1 (only) to the adapter. */
    private static final String KEY_ADAPTER_SET = "port1_adapter_set";
    /** What GameCube port i was before this set it to the adapter (present only for the ports it set). */
    private static final String KEY_SI_BEFORE = "si_before_adapter_";
    private static final String ACTION_ADAPTER_PERMISSION = "net.brawlonline.emissary.dolphin.GC_ADAPTER_PERMISSION";
    private static final long PERMISSION_WAIT_MS = 30_000;

    private DolphinGamepad() {}

    /** What setUp found: the adapter, a gamepad, or nothing (the touch controls). */
    enum Found { ADAPTER, PAD, NONE }

    /** The last setUp's word for the player, or null (DolphinControllersActivity shows it). */
    static volatile String note;
    /** The last setUp found a pad Dolphin's input list didn't have yet (ControllerHotPlug tries again). */
    static volatile boolean padNotListed;

    /** Before NativeConfig.save of the base layer (DolphinPlayActivity, after askAdapterPermission). */
    static void setUp(Context c) {
        setUpNow(c, false);
    }

    /** setUp, saying what it found (DolphinControllersActivity opens the settings for it). */
    static Found setUpNow(Context c) {
        return setUpNow(c, false);
    }

    /**
     * `padsOnly`: a game is on screen (HotPlug): only a gamepad's mapping and the touch controls change, the GameCube
     * ports stay as the game started with them.
     */
    static synchronized Found setUpNow(Context c, boolean padsOnly) {
        final SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        final StringBuilder report = new StringBuilder();
        note = null;
        padNotListed = false;

        final UsbManager usb = c.getSystemService(UsbManager.class);
        final UsbDevice adapterDevice = usb == null ? null : gcAdapter(usb);
        final boolean adapterAllowed = adapterDevice != null && usb.hasPermission(adapterDevice);
        final boolean adapterInUse = adapterSet(prefs);
        report.append("USB devices:\n");
        if (usb != null) {
            for (UsbDevice d : usb.getDeviceList().values()) {
                report.append(String.format(Locale.US, "  %04x:%04x %s / %s, permission %s\n", d.getVendorId(),
                        d.getProductId(), d.getManufacturerName(), d.getProductName(), usb.hasPermission(d)));
            }
        }

        final boolean adapter;
        if (padsOnly) {
            adapter = adapterInUse;
        } else {
            adapter = adapterAllowed;
            if (adapterDevice != null && !adapterAllowed) {
                note = "The GameCube adapter can't be used until Android is allowed to: tap Configure again and "
                        + "allow BrawlOnline to use it.";
            }
        }
        final InputDevice pad = adapter ? null : gamepad(report);
        final boolean controller = adapter || pad != null;

        if (controller) {
            if (NativeConfig.getBoolean(BASE, DOLPHIN, "Android", "ShowInputOverlay", true)) {
                NativeConfig.setBoolean(BASE, DOLPHIN, "Android", "ShowInputOverlay", false);
                prefs.edit().putBoolean(KEY_OVERLAY_HIDDEN, true).apply();
            }
        } else if (prefs.getBoolean(KEY_OVERLAY_HIDDEN, false)) {
            NativeConfig.setBoolean(BASE, DOLPHIN, "Android", "ShowInputOverlay", true);
            prefs.edit().putBoolean(KEY_OVERLAY_HIDDEN, false).apply();
        }

        if (!padsOnly) {
            if (adapter) {
                useAdapter(prefs);
                Log.i(TAG, "controller: GameCube adapter plays every GameCube port");
            } else {
                stopUsingAdapter(prefs);
            }
        }

        if (pad != null) mapPort1(c, pad, report);

        report.append("Result: ").append(adapter ? "GameCube adapter" : pad != null ? "gamepad " + pad.getName()
                : "touch controls").append(padsOnly ? " (while a game is on screen)" : "").append('\n');
        report.append("GameCube ports (Dolphin.ini SIDevice0-3):");
        for (int i = 0; i < PORTS; i++) {
            report.append(' ').append(NativeConfig.getInt(BASE, DOLPHIN, "Core", "SIDevice" + i,
                    i == 0 ? GC_CONTROLLER : SI_NONE));
        }
        report.append("\nTouch controls shown: ")
                .append(NativeConfig.getBoolean(BASE, DOLPHIN, "Android", "ShowInputOverlay", true)).append('\n');
        if (note != null) report.append("Note: ").append(note).append('\n');
        writeReport(c, report);
        return adapter ? Found.ADAPTER : pad != null ? Found.PAD : Found.NONE;
    }

    // ---- The GameCube adapter ----

    private static UsbDevice gcAdapter(UsbManager usb) {
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (d.getVendorId() == NINTENDO_VID && d.getProductId() == GC_ADAPTER_PID) return d;
        }
        return null;
    }

    private static boolean adapterSet(SharedPreferences prefs) {
        if (prefs.getBoolean(KEY_ADAPTER_SET, false)) return true;
        for (int i = 0; i < PORTS; i++) {
            if (prefs.contains(KEY_SI_BEFORE + i)) return true;
        }
        return false;
    }

    /** Every GameCube port the adapter, as the desktop's Dolphin has them, keeping what each was. */
    private static void useAdapter(SharedPreferences prefs) {
        final SharedPreferences.Editor e = prefs.edit();
        boolean port1Kept = prefs.contains(KEY_SI_BEFORE + 0);
        for (int i = 0; i < PORTS; i++) {
            final int now = NativeConfig.getInt(BASE, DOLPHIN, "Core", "SIDevice" + i, i == 0 ? GC_CONTROLLER : SI_NONE);
            if (now == WIIU_ADAPTER) continue;
            if (!prefs.contains(KEY_SI_BEFORE + i)) {
                e.putInt(KEY_SI_BEFORE + i, now);
                if (i == 0) port1Kept = true;
            }
            NativeConfig.setInt(BASE, DOLPHIN, "Core", "SIDevice" + i, WIIU_ADAPTER);
        }
        // An older version set port 1 alone (KEY_ADAPTER_SET): port 1 was a standard controller before it.
        if (prefs.getBoolean(KEY_ADAPTER_SET, false) && !port1Kept) e.putInt(KEY_SI_BEFORE + 0, GC_CONTROLLER);
        e.remove(KEY_ADAPTER_SET).apply();
    }

    /** The ports this set to the adapter back to what they were (a port changed since by hand is left alone). */
    private static void stopUsingAdapter(SharedPreferences prefs) {
        if (!adapterSet(prefs)) return;
        final SharedPreferences.Editor e = prefs.edit();
        for (int i = 0; i < PORTS; i++) {
            final boolean legacyPort1 = i == 0 && prefs.getBoolean(KEY_ADAPTER_SET, false);
            if (!prefs.contains(KEY_SI_BEFORE + i) && !legacyPort1) continue;
            final int before = prefs.getInt(KEY_SI_BEFORE + i, GC_CONTROLLER);
            if (NativeConfig.getInt(BASE, DOLPHIN, "Core", "SIDevice" + i, SI_NONE) == WIIU_ADAPTER) {
                NativeConfig.setInt(BASE, DOLPHIN, "Core", "SIDevice" + i, before);
            }
            e.remove(KEY_SI_BEFORE + i);
        }
        e.remove(KEY_ADAPTER_SET).apply();
        Log.i(TAG, "controller: GameCube adapter gone, its ports put back");
    }

    /**
     * Android's question to let the app use a connected GameCube adapter, asked now (before Play boots, or on
     * Configure) so it shows over the launcher rather than over a starting game, where Dolphin would otherwise ask.
     * `then` runs on the main thread once it is answered, at once when there is nothing to ask, and after
     * PERMISSION_WAIT_MS at the latest. Once the player ticks "Always open BrawlOnline" for the adapter
     * (UsbAttachActivity) Android doesn't ask again.
     */
    static void askAdapterPermission(Activity activity, Runnable then) {
        final UsbManager usb = activity.getSystemService(UsbManager.class);
        final UsbDevice dev = usb == null ? null : gcAdapter(usb);
        if (dev == null || usb.hasPermission(dev)) {
            then.run();
            return;
        }
        final Context app = activity.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        final BroadcastReceiver[] receiver = new BroadcastReceiver[1];
        final boolean[] done = {false};
        final Runnable finish = () -> {
            if (done[0]) return;
            done[0] = true;
            try {
                app.unregisterReceiver(receiver[0]);
            } catch (IllegalArgumentException ignored) {
                // already gone
            }
            Log.i(TAG, "GameCube adapter: USB permission " + (usb.hasPermission(dev) ? "granted" : "not granted"));
            then.run();
        };
        receiver[0] = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                main.post(finish);
            }
        };
        ContextCompat.registerReceiver(app, receiver[0], new IntentFilter(ACTION_ADAPTER_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        // Explicit (this app's package), so it may be mutable: Android adds whether it was granted.
        final Intent answer = new Intent(ACTION_ADAPTER_PERMISSION).setPackage(app.getPackageName());
        final int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
        Log.i(TAG, "GameCube adapter: asking for USB permission");
        usb.requestPermission(dev, PendingIntent.getBroadcast(app, 0x6763, answer, flags));
        main.postDelayed(finish, PERMISSION_WAIT_MS);
    }

    // ---- Gamepads ----

    /**
     * How a pad's controls are named to Android, so which of Dolphin's names port 1 takes: its buttons (named, as
     * Android's gamepad keys, or numbered, a plain HID pad's), the axes of its right stick (the C-Stick: `cv`
     * vertical, `ch` horizontal, -1 none) and of its analog triggers (`l`, `r`: any of them, none for digital ones).
     */
    static final class Layout {
        final String name;
        final boolean numbered;
        final boolean mayflash;
        final int cv;
        final int ch;
        final int[] l;
        final int[] r;
        /** The right stick and the triggers couldn't be told apart: neither is mapped. */
        final boolean unsure;

        Layout(String name, boolean numbered, boolean mayflash, int cv, int ch, int[] l, int[] r, boolean unsure) {
            this.name = name;
            this.numbered = numbered;
            this.mayflash = mayflash;
            this.cv = cv;
            this.ch = ch;
            this.l = l;
            this.r = r;
            this.unsure = unsure;
        }

        @Override
        public String toString() {
            return name + (numbered ? ", numbered buttons" : "") + (cv < 0 ? ", no C-Stick" : ", C-Stick axes " + cv
                    + "/" + ch) + ", trigger axes " + java.util.Arrays.toString(l) + "/" + java.util.Arrays.toString(r);
        }
    }

    private static final int[] NONE = {};
    /** Android's trigger axes (LTRIGGER or BRAKE, RTRIGGER or GAS): all named, as this class always wrote them. */
    private static final int[] ANDROID_L = {MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE};
    private static final int[] ANDROID_R = {MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS};

    /**
     * The gamepad to play with (not the phone's own keys), or null: one with sticks before one with buttons only (a
     * remote or a keyboard cover that says it has gamepad keys), the first of each in Android's order (the adapter's
     * port 1 first for a Mayflash in PC mode). Every input device is written to `report`.
     */
    private static InputDevice gamepad(StringBuilder report) {
        InputDevice sticks = null;
        InputDevice buttons = null;
        report.append("Input devices:\n");
        for (int id : InputDevice.getDeviceIds()) {
            final InputDevice d = InputDevice.getDevice(id);
            if (d == null) continue;
            final int s = d.getSources();
            report.append(String.format(Locale.US, "  #%d %s %04x:%04x sources %08x%s%s", id, d.getName(),
                    d.getVendorId(), d.getProductId(), s, d.isExternal() ? " external" : "",
                    d.isVirtual() ? " virtual" : ""));
            final boolean joystick = (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
            final boolean gamepad = (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
            if (joystick || gamepad) {
                report.append(", layout ").append(layoutOf(d)).append(", axes");
                for (InputDevice.MotionRange r : d.getMotionRanges()) {
                    report.append(String.format(Locale.US, " %d(flat %.2f)", r.getAxis(), r.getFlat()));
                }
            }
            report.append('\n');
            if (d.isVirtual() || !d.isExternal()) continue;
            if (joystick && sticks == null) sticks = d;
            else if (gamepad && buttons == null) buttons = d;
        }
        return sticks != null ? sticks : buttons;
    }

    static Layout layoutOf(InputDevice d) {
        final int pid = d.getProductId();
        if (d.getVendorId() == DRAGONRISE_VID && (pid == 0x1843 || pid == 0x1844 || pid == 0x1846)) {
            return new Layout("Mayflash GameCube adapter (PC)", true, true, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
                    new int[] {MotionEvent.AXIS_RX}, new int[] {MotionEvent.AXIS_RY}, false);
        }
        final boolean[] keys = d.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_1);
        final boolean numbered = !keys[0] && keys[1];
        final boolean triggers = has(d, MotionEvent.AXIS_LTRIGGER) || has(d, MotionEvent.AXIS_BRAKE)
                || has(d, MotionEvent.AXIS_RTRIGGER) || has(d, MotionEvent.AXIS_GAS);
        final boolean z = has(d, MotionEvent.AXIS_Z) && has(d, MotionEvent.AXIS_RZ);
        final boolean rr = has(d, MotionEvent.AXIS_RX) && has(d, MotionEvent.AXIS_RY);
        if (triggers) {
            // Android knows the pad (a key layout file): its triggers are trigger axes, its right stick Z/RZ.
            return z || !rr ? stickZ("Android's layout", numbered, ANDROID_L, ANDROID_R)
                    : stickR("Android's layout", numbered, ANDROID_L, ANDROID_R);
        }
        if (z && rr) {
            // Both pairs and no trigger axes: one pair is the right stick, the other the triggers. A kernel gamepad
            // driver (xpad and friends) gives its sticks a dead zone ("flat") and its triggers none.
            final boolean zFlat = flat(d, MotionEvent.AXIS_Z) > 0 && flat(d, MotionEvent.AXIS_RZ) > 0;
            final boolean rFlat = flat(d, MotionEvent.AXIS_RX) > 0 && flat(d, MotionEvent.AXIS_RY) > 0;
            if (rFlat && !zFlat) {
                return stickR("gamepad driver's layout", numbered, new int[] {MotionEvent.AXIS_Z},
                        new int[] {MotionEvent.AXIS_RZ});
            }
            if (zFlat && !rFlat) {
                return stickZ("HID layout", numbered, new int[] {MotionEvent.AXIS_RX}, new int[] {MotionEvent.AXIS_RY});
            }
            return new Layout("right stick and triggers unclear", numbered, false, -1, -1, NONE, NONE, true);
        }
        if (rr && !z) return stickR("RX/RY right stick", numbered, NONE, NONE);
        // Z/RZ or no right stick: the layout this class always wrote (a pad whose Z/RZ isn't there just has no C-Stick).
        return stickZ("Z/RZ right stick", numbered, ANDROID_L, ANDROID_R);
    }

    private static Layout stickZ(String name, boolean numbered, int[] l, int[] r) {
        return new Layout(name, numbered, false, MotionEvent.AXIS_RZ, MotionEvent.AXIS_Z, l, r, false);
    }

    private static Layout stickR(String name, boolean numbered, int[] l, int[] r) {
        return new Layout(name, numbered, false, MotionEvent.AXIS_RY, MotionEvent.AXIS_RX, l, r, false);
    }

    private static boolean has(InputDevice d, int axis) {
        return d.getMotionRange(axis) != null;
    }

    private static float flat(InputDevice d, int axis) {
        final InputDevice.MotionRange r = d.getMotionRange(axis);
        return r == null ? 0 : r.getFlat();
    }

    private static void mapPort1(Context c, InputDevice pad, StringBuilder report) {
        final String name = pad.getName();
        String device = null;
        for (String d : ControllerInterface.INSTANCE.getAllDeviceStrings()) {
            // "Android/<n>/<name>"
            final int a = d.indexOf('/');
            final int b = a < 0 ? -1 : d.indexOf('/', a + 1);
            if (d.startsWith("Android/") && b > 0 && d.substring(b + 1).equals(name)) {
                device = d;
                break;
            }
        }
        if (device == null) {
            Log.w(TAG, "controller: '" + name + "' is connected but Dolphin does not list it yet");
            padNotListed = true;
            report.append("Port 1: '").append(name).append("' is not in Dolphin's list yet\n");
            return;
        }
        final Layout layout = layoutOf(pad);
        if (layout.unsure) {
            note = name + ": its C-Stick and analog triggers couldn't be told apart, so they are not set. Set them "
                    + "in Configure (the C-Stick and Triggers rows).";
        } else if (layout.numbered && !layout.mayflash) {
            note = name + ": its buttons have numbers only, so their places were guessed. Check them in Configure.";
        }
        final String text = profileText(device, layout);
        final EmulatedController gc = EmulatedController.getGcPad(0);
        final File dir = new File(gc.getUserProfileDirectoryPath());
        final File profile = new File(dir, PROFILE_NAME + ".ini");
        if (device.equals(gc.getDefaultDevice())) {
            // Ours from before for this pad, and the layout has changed since: written again; anything else (the
            // same layout, or a mapping the player made) is kept.
            final String before = read(profile);
            if (before == null || before.equals(text) || !before.contains("Device = " + device + "\n")) {
                Log.i(TAG, "controller: port 1 is already " + device + ": its mapping is kept");
                report.append("Port 1: already ").append(device).append(", mapping kept (layout ").append(layout)
                        .append(")\n");
                return;
            }
        }
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        try (FileOutputStream out = new FileOutputStream(profile)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "controller profile", e);
            return;
        }
        gc.loadProfile(profile.getPath());
        MappingCommon.INSTANCE.save();
        Log.i(TAG, "controller: port 1 mapped to " + device + " (" + layout + ")");
        report.append("Port 1: mapped to ").append(device).append(" (layout ").append(layout).append(")\n");
    }

    /** Android's names for a pad's controls (Dolphin's Android input backend), laid out as a GameCube controller. */
    static String profileText(String device, Layout layout) {
        final StringBuilder p = new StringBuilder("[Profile]\nDevice = ").append(device).append('\n');
        if (layout.mayflash) {
            // Sys/Profiles/GCPad/Controller setup.ini (DInput, buttons from 0) in Android's names (buttons from 1;
            // HID's Z / Rz / Rx / Ry are Android's axes 11 / 14 / 12 / 13).
            return p.append("Buttons/A = `Button 2`\n")
                    .append("Buttons/B = `Button 3`\n")
                    .append("Buttons/X = `Button 1`\n")
                    .append("Buttons/Y = `Button 4`\n")
                    .append("Buttons/Z = `Button 8`\n")
                    .append("Buttons/Start = `Button 10`\n")
                    .append("Main Stick/Dead Zone = 5.0000000000000000\n")
                    .append(stick("Main Stick", MotionEvent.AXIS_Y, MotionEvent.AXIS_X))
                    .append("C-Stick/Dead Zone = 6.0000000000000000\n")
                    .append(stick("C-Stick", layout.cv, layout.ch))
                    .append("Triggers/Threshold = 85.000000000000000\n")
                    .append("Triggers/L = `Button 5`\n")
                    .append("Triggers/R = `Button 6`\n")
                    .append("Triggers/L-Analog = ").append(axes(layout.l)).append('\n')
                    .append("Triggers/R-Analog = ").append(axes(layout.r)).append('\n')
                    .append("D-Pad/Up = `Button 13`\n")
                    .append("D-Pad/Down = `Button 15`\n")
                    .append("D-Pad/Left = `Button 16`\n")
                    .append("D-Pad/Right = `Button 14`\n")
                    .toString();
        }
        final String lDigital;
        final String rDigital;
        if (layout.numbered) {
            // The common DirectInput order (PlayStation-style): 1 triangle, 2 circle, 3 cross, 4 square, 5 L1, 6 R1,
            // 7 L2, 8 R2, 10 Start.
            p.append("Buttons/A = `Button 3`\n")
                    .append("Buttons/B = `Button 4`\n")
                    .append("Buttons/X = `Button 2`\n")
                    .append("Buttons/Y = `Button 1`\n")
                    .append("Buttons/Z = `Button 6`\n")
                    .append("Buttons/Start = `Button 10` | `Start`\n");
            lDigital = "`Button 7` | `Button 5`";
            rDigital = "`Button 8`";
        } else {
            p.append("Buttons/A = `Button A`\n")
                    .append("Buttons/B = `Button X`\n")
                    .append("Buttons/X = `Button B`\n")
                    .append("Buttons/Y = `Button Y`\n")
                    .append("Buttons/Z = `Button R1`\n")
                    .append("Buttons/Start = `Start`\n");
            lDigital = "`Button L2` | `Button L1`";
            rDigital = "`Button R2`";
        }
        p.append(stick("Main Stick", MotionEvent.AXIS_Y, MotionEvent.AXIS_X));
        if (layout.cv >= 0) p.append(stick("C-Stick", layout.cv, layout.ch));
        p.append("Triggers/L = ").append(lDigital).append(layout.l.length > 0 ? " | " + axes(layout.l) : "")
                .append('\n');
        p.append("Triggers/R = ").append(rDigital).append(layout.r.length > 0 ? " | " + axes(layout.r) : "")
                .append('\n');
        if (layout.l.length > 0) p.append("Triggers/L-Analog = ").append(axes(layout.l)).append('\n');
        if (layout.r.length > 0) p.append("Triggers/R-Analog = ").append(axes(layout.r)).append('\n');
        return p.append(dpad()).toString();
    }

    /** Analog triggers: each axis's pressed half, any of them. */
    private static String axes(int[] list) {
        final StringBuilder s = new StringBuilder();
        for (int a : list) {
            if (s.length() > 0) s.append(" | ");
            s.append("`Axis ").append(a).append("+`");
        }
        return s.toString();
    }

    /** A stick: `vertical` and `horizontal` are Android axes (down and right are +). */
    private static String stick(String group, int vertical, int horizontal) {
        return group + "/Up = `Axis " + vertical + "-`\n"
                + group + "/Down = `Axis " + vertical + "+`\n"
                + group + "/Left = `Axis " + horizontal + "-`\n"
                + group + "/Right = `Axis " + horizontal + "+`\n";
    }

    /** The D-pad as keys or as the hat's axes (15 / 16), whichever the pad has. */
    private static String dpad() {
        return "D-Pad/Up = `Up` | `Axis 16-`\n"
                + "D-Pad/Down = `Down` | `Axis 16+`\n"
                + "D-Pad/Left = `Left` | `Axis 15-`\n"
                + "D-Pad/Right = `Right` | `Axis 15+`\n";
    }

    private static String read(File f) {
        try {
            return f.isFile() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Logs/controllers.txt in the User folder (the launcher's logs zip carries Logs/). */
    private static void writeReport(Context c, StringBuilder report) {
        final File logs = new File(BrawlOnlineApplication.userDir(c), "Logs");
        //noinspection ResultOfMethodCallIgnored
        logs.mkdirs();
        final String head = "Controllers, " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US)
                .format(new Date()) + ", Android " + Build.VERSION.RELEASE + ", " + Build.MANUFACTURER + " "
                + Build.MODEL + "\n";
        try (FileOutputStream out = new FileOutputStream(new File(logs, "controllers.txt"))) {
            out.write((head + report).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "controllers.txt", e);
        }
        Log.i(TAG, "controllers:\n" + report);
    }
}
