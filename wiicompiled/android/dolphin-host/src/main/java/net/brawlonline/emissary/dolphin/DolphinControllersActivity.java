package net.brawlonline.emissary.dolphin;

import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import androidx.fragment.app.FragmentActivity;

import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig;
import org.dolphinemu.dolphinemu.features.settings.ui.MenuTag;
import org.dolphinemu.dolphinemu.features.settings.ui.SettingsActivity;
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner;

/**
 * The launcher's Games page, controller menu > Configure (mods_configureControllers; the desktop opens Dolphin's
 * Controllers window): the controller found now set up as a Dolphin start would (DolphinGamepad: a pad's buttons
 * guessed onto GameCube port 1, unless port 1 already is that pad, whose mapping is kept), then Dolphin's own
 * settings for it, where any button can be changed: port 1's mapping for a pad, the GameCube ports for the adapter
 * (it needs no mapping), and the ports too when nothing is connected (with a note). Nothing of its own on screen.
 */
public class DolphinControllersActivity extends FragmentActivity {
    private static final String TAG = "BrawlOnlineDolphin";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            // Back from Dolphin's settings after the process was recreated: nothing left to do.
            finish();
            return;
        }
        new AfterDirectoryInitializationRunner().runWithLifecycle(this, () -> {
            final DolphinGamepad.Found found = DolphinGamepad.setUpNow(this);
            NativeConfig.save(NativeConfig.LAYER_BASE);
            final MenuTag screen;
            if (found == DolphinGamepad.Found.PAD) {
                screen = MenuTag.GCPAD_1;
            } else {
                screen = MenuTag.GCPAD_TYPE;
                if (found == DolphinGamepad.Found.NONE) {
                    Toast.makeText(this, "No controller found. Connect one (Bluetooth or USB), then tap Configure "
                            + "again to set it up.", Toast.LENGTH_LONG).show();
                }
            }
            Log.i(TAG, "controllers: " + found + ", opening " + screen);
            SettingsActivity.launch(this, screen);
            finish();
        });
    }
}
