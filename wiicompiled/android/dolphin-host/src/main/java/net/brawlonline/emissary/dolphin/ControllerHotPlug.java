package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.InputDevice;

import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;

import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig;
import org.dolphinemu.dolphinemu.fragments.EmulationFragment;

/**
 * A controller connected or gone while a game is on screen (BrawlOnlineApplication: while Dolphin's emulation screen
 * is resumed): GameCube port 1 mapped to the new pad and the touch controls hidden, or the touch controls back when
 * the pad is gone (DolphinGamepad.setUpNow with padsOnly: the GameCube ports stay as the game started with them, so
 * a GameCube adapter plugged in mid-game plays from the next game on). Online, the match goes on reading port 1, so
 * the new pad plays at once.
 */
final class ControllerHotPlug implements InputManager.InputDeviceListener {
    private static final String TAG = "BrawlOnlineDolphin";
    /** After the last change (a pad connecting sends several), and after Dolphin has added the device too. */
    private static final long SETTLE_MS = 700;
    private static final int RETRIES = 3;

    private static ControllerHotPlug current;

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable apply = this::apply;
    private String pads;
    private int retries;

    private ControllerHotPlug(Activity activity) {
        this.activity = activity;
    }

    static void resumed(Activity activity) {
        if (current != null) current.stop();
        current = new ControllerHotPlug(activity);
        current.start();
    }

    static void paused(Activity activity) {
        if (current != null && current.activity == activity) {
            current.stop();
            current = null;
        }
    }

    private void start() {
        pads = pads();
        final InputManager im = activity.getSystemService(InputManager.class);
        if (im != null) im.registerInputDeviceListener(this, main);
        // Play found a pad Dolphin hadn't listed yet (DolphinPlayActivity's setUp): set it up once Dolphin has it.
        if (DolphinGamepad.padNotListed) {
            retries = 1;
            main.postDelayed(apply, SETTLE_MS);
        }
    }

    private void stop() {
        final InputManager im = activity.getSystemService(InputManager.class);
        if (im != null) im.unregisterInputDeviceListener(this);
        main.removeCallbacks(apply);
    }

    @Override public void onInputDeviceAdded(int deviceId) { changed(); }
    @Override public void onInputDeviceRemoved(int deviceId) { changed(); }
    @Override public void onInputDeviceChanged(int deviceId) { changed(); }

    private void changed() {
        main.removeCallbacks(apply);
        retries = 0;
        main.postDelayed(apply, SETTLE_MS);
    }

    private void apply() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        final String now = pads();
        if (now.equals(pads) && retries == 0) return;   // a battery level or the like: the same pads
        pads = now;
        Log.i(TAG, "controllers changed while playing: " + now);
        DolphinGamepad.setUpNow(activity, true);
        NativeConfig.save(NativeConfig.LAYER_BASE);
        if (DolphinGamepad.padNotListed && retries < RETRIES) {
            // Dolphin hasn't added the pad yet: again in a moment.
            retries++;
            main.postDelayed(apply, SETTLE_MS);
        }
        if (activity instanceof FragmentActivity) {
            for (Fragment f : ((FragmentActivity) activity).getSupportFragmentManager().getFragments()) {
                if (f instanceof EmulationFragment) ((EmulationFragment) f).refreshInputOverlay();
            }
        }
    }

    /** The connected external gamepads, by id and name. */
    private static String pads() {
        final StringBuilder s = new StringBuilder();
        for (int id : InputDevice.getDeviceIds()) {
            final InputDevice d = InputDevice.getDevice(id);
            if (d == null || d.isVirtual() || !d.isExternal()) continue;
            final int src = d.getSources();
            if ((src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) {
                s.append(id).append(':').append(d.getName()).append(';');
            }
        }
        return s.toString();
    }
}
