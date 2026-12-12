package net.brawlonline.emissary.dolphin;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.util.Log;
import android.view.InputDevice;

import org.dolphinemu.dolphinemu.features.input.model.ControllerInterface;
import org.dolphinemu.dolphinemu.features.input.model.MappingCommon;
import org.dolphinemu.dolphinemu.features.input.model.controlleremu.EmulatedController;
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * A controller for the game, set up before each Dolphin start (DolphinPlayActivity), from lanehdh1-lab's Brawl Online
 * Android app (BrawlGamepad.kt):
 * - a GameCube controller adapter (Nintendo's, or one in its mode) plays GameCube port 1 directly;
 * - a Bluetooth or USB gamepad (Xbox, PlayStation, Switch Pro, most Android pads) gets port 1 mapped to it, laid out as
 *   a GameCube controller: A south, B west, X east, Y north, Z on the right bumper, L/R on the triggers (analog, a full
 *   press shields) and the left bumper as a second L, the right stick as the C-Stick.
 * The touch controls are hidden while a controller plays and come back when it is gone. A mapping changed by hand in
 * Dolphin's controller settings for the same controller is kept: the layout is written only when port 1 is not
 * already that controller's. What this set (the adapter in port 1, the hidden touch controls) is put back when the
 * controller is gone, so a later start without it still has a controller.
 */
final class DolphinGamepad {
    private static final String TAG = "BrawlOnlineDolphin";
    private static final String DOLPHIN = "Dolphin";
    private static final int BASE = NativeConfig.LAYER_BASE;
    private static final int GC_CONTROLLER = 6;   // SIDEVICE_GC_CONTROLLER
    private static final int WIIU_ADAPTER = 12;   // SIDEVICE_WIIU_ADAPTER
    private static final int NINTENDO_VID = 0x057E;
    private static final int GC_ADAPTER_PID = 0x0337;
    private static final String PROFILE_NAME = "Brawl Online Controller";
    private static final String PREFS = "brawl_gamepad";
    private static final String KEY_OVERLAY_HIDDEN = "overlay_hidden_for_pad";
    private static final String KEY_ADAPTER_SET = "port1_adapter_set";

    private DolphinGamepad() {}

    /** What setUp found: the adapter, a gamepad, or nothing (the touch controls). */
    enum Found { ADAPTER, PAD, NONE }

    /** Before NativeConfig.save of the base layer (DolphinPlayActivity.applySettings). */
    static void setUp(Context c) {
        setUpNow(c);
    }

    /** setUp, saying what it found (DolphinControllersActivity opens the settings for it). */
    static Found setUpNow(Context c) {
        final SharedPreferences prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        final boolean adapter = hasGcAdapter(c);
        final String pad = adapter ? null : gamepadName();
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

        if (adapter) {
            if (NativeConfig.getInt(BASE, DOLPHIN, "Core", "SIDevice0", GC_CONTROLLER) != WIIU_ADAPTER) {
                NativeConfig.setInt(BASE, DOLPHIN, "Core", "SIDevice0", WIIU_ADAPTER);
                prefs.edit().putBoolean(KEY_ADAPTER_SET, true).apply();
            }
            Log.i(TAG, "controller: GameCube adapter plays port 1");
        } else if (prefs.getBoolean(KEY_ADAPTER_SET, false)) {
            if (NativeConfig.getInt(BASE, DOLPHIN, "Core", "SIDevice0", GC_CONTROLLER) == WIIU_ADAPTER) {
                NativeConfig.setInt(BASE, DOLPHIN, "Core", "SIDevice0", GC_CONTROLLER);
            }
            prefs.edit().putBoolean(KEY_ADAPTER_SET, false).apply();
        }

        if (pad != null) mapPort1(pad);
        return adapter ? Found.ADAPTER : pad != null ? Found.PAD : Found.NONE;
    }

    private static boolean hasGcAdapter(Context c) {
        final UsbManager usb = c.getSystemService(UsbManager.class);
        if (usb == null) return false;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (d.getVendorId() == NINTENDO_VID && d.getProductId() == GC_ADAPTER_PID) return true;
        }
        return false;
    }

    /** The name of a connected gamepad (not the phone's own keys), or null. */
    private static String gamepadName() {
        for (int id : InputDevice.getDeviceIds()) {
            final InputDevice d = InputDevice.getDevice(id);
            if (d == null || d.isVirtual() || !d.isExternal()) continue;
            final int s = d.getSources();
            if ((s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                return d.getName();
            }
        }
        return null;
    }

    private static void mapPort1(String name) {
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
            return;
        }
        final EmulatedController gc = EmulatedController.getGcPad(0);
        if (device.equals(gc.getDefaultDevice())) {
            Log.i(TAG, "controller: port 1 is already " + device + ": its mapping is kept");
            return;
        }
        final File dir = new File(gc.getUserProfileDirectoryPath());
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        final File profile = new File(dir, PROFILE_NAME + ".ini");
        try (FileOutputStream out = new FileOutputStream(profile)) {
            out.write(profileText(device).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "controller profile", e);
            return;
        }
        gc.loadProfile(profile.getPath());
        MappingCommon.INSTANCE.save();
        Log.i(TAG, "controller: port 1 mapped to " + device);
    }

    /** Android's names for a gamepad's controls (Dolphin's Android input backend). */
    private static String profileText(String device) {
        return "[Profile]\n"
                + "Device = " + device + "\n"
                + "Buttons/A = `Button A`\n"
                + "Buttons/B = `Button X`\n"
                + "Buttons/X = `Button B`\n"
                + "Buttons/Y = `Button Y`\n"
                + "Buttons/Z = `Button R1`\n"
                + "Buttons/Start = `Start`\n"
                + "Main Stick/Up = `Axis 1-`\n"
                + "Main Stick/Down = `Axis 1+`\n"
                + "Main Stick/Left = `Axis 0-`\n"
                + "Main Stick/Right = `Axis 0+`\n"
                + "C-Stick/Up = `Axis 14-`\n"
                + "C-Stick/Down = `Axis 14+`\n"
                + "C-Stick/Left = `Axis 11-`\n"
                + "C-Stick/Right = `Axis 11+`\n"
                + "Triggers/L = `Button L2` | `Button L1` | `Axis 17+` | `Axis 23+`\n"
                + "Triggers/R = `Button R2` | `Axis 18+` | `Axis 22+`\n"
                + "Triggers/L-Analog = `Axis 17+` | `Axis 23+`\n"
                + "Triggers/R-Analog = `Axis 18+` | `Axis 22+`\n"
                + "D-Pad/Up = `Up` | `Axis 16-`\n"
                + "D-Pad/Down = `Down` | `Axis 16+`\n"
                + "D-Pad/Left = `Left` | `Axis 15-`\n"
                + "D-Pad/Right = `Right` | `Axis 15+`\n";
    }
}
