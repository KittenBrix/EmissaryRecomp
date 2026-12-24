package net.brawlonline.emissary.dolphin;

import android.app.Activity;
import android.text.TextUtils;
import android.view.View;

import androidx.fragment.app.FragmentActivity;
import androidx.fragment.app.FragmentManager;

import org.dolphinemu.dolphinemu.activities.EmulationActivity;

/** The app's Menu button (its MenuButton) over a replay or a spectated game in Dolphin: Dolphin's own menu, as Back opens. */
final class PlaybackMenu {
    private PlaybackMenu() {}

    static void add(EmulationActivity game) {
        // (DolphinPlayActivity sets it for a playback, and for no other game.)
        if (TextUtils.isEmpty(System.getenv("BRAWL_ONLINE_REPLAY_COMM"))) return;
        final Runnable open = game::onBackPressed;
        final Object made = AppCalls.call("MenuButton", "add", new Class<?>[] {Activity.class, Runnable.class}, game, open);
        if (!(made instanceof View)) return;
        final View button = (View) made;
        final FragmentManager menus = ((FragmentActivity) game).getSupportFragmentManager();
        // Gone while the menu is open. Posted: a tap beside the menu closes it, and that same tap must not open it again.
        menus.addOnBackStackChangedListener(() -> button.post(
                () -> button.setVisibility(menus.getBackStackEntryCount() > 0 ? View.GONE : View.VISIBLE)));
    }
}
