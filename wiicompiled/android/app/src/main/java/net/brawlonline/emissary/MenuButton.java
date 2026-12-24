package net.brawlonline.emissary;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * The Menu button at the top right of a replay or a spectated game, where there are no touch controls: it opens the
 * game's menu, to leave it by. Over EmissaryRecomp (GameActivity) and Dolphin (dolphin-host's PlaybackMenu, by AppCalls).
 */
final class MenuButton {
    private MenuButton() {}

    private static final int MARGIN_DP = 12;

    static View add(Activity activity, Runnable open) {
        final float dp = activity.getResources().getDisplayMetrics().density;
        final int margin = Math.round(MARGIN_DP * dp);
        final GradientDrawable shape = new GradientDrawable();
        shape.setColor(0x66000000);
        shape.setStroke(Math.round(dp), 0x66FFFFFF);
        shape.setCornerRadius(18 * dp);

        final TextView button = new TextView(activity);
        button.setText("Menu");
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        button.setGravity(Gravity.CENTER);
        button.setPadding(Math.round(18 * dp), 0, Math.round(18 * dp), 0);
        button.setBackground(shape);
        button.setAlpha(0.7f);
        // (A controller's D-pad stays the game's.)
        button.setFocusable(false);
        button.setOnClickListener(v -> open.run());

        final FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                Math.round(40 * dp), Gravity.TOP | Gravity.END);
        at.setMargins(margin, margin, margin, margin);
        // Clear of the camera's cutout, whichever way the phone is held.
        button.setOnApplyWindowInsetsListener((v, insets) -> {
            final android.graphics.Insets cutout = insets.getInsets(WindowInsets.Type.displayCutout());
            at.setMargins(margin, margin + cutout.top, margin + cutout.right, margin);
            v.setLayoutParams(at);
            return insets;
        });
        activity.addContentView(button, at);
        return button;
    }
}
