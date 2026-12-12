package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/**
 * A GameCube controller adapter plugged in (the manifest's USB_DEVICE_ATTACHED filter, res/xml/brawl_gc_adapter_usb):
 * Android offers to open BrawlOnline for it, and the player's "Always" lets the app use the adapter from then on
 * without Android's question at each Play. Nothing of its own on screen: it opens the launcher when no game runs, and
 * otherwise just closes, so the game (which takes the adapter up itself) stays in front.
 */
public class UsbAttachActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!BrawlOnlineApplication.runningMarker(this).exists()) {
            final Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch != null) startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
        finish();
    }
}
