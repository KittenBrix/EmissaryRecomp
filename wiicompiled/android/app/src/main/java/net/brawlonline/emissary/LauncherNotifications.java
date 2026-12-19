package net.brawlonline.emissary;

import android.Manifest;
import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

/**
 * Phone notifications for what the launcher plays a sound for (brawlonline.net launcher
 * src/renderer/lib/social/android_alerts.ts): DMs, invites and friend requests, and a search that found a match. The
 * desktop has none (its window plays a sound); a phone's player is often in another app. Posted only while none of the
 * app's screens is in front (the launcher, the game, Dolphin), so a player looking at the app is not interrupted. They
 * reach the phone while Android keeps the app's process; a closed app gets none (that needs push from the server).
 */
final class LauncherNotifications {
    static final String CHANNEL_CHAT = "chat";
    static final String CHANNEL_INVITES = "invites";
    static final String CHANNEL_MATCH = "match";
    static final String CHANNEL_RECORDING = "recording";
    static final String CHANNEL_ONLINE = "online";
    private static final String PREFS = "notifications";

    private LauncherNotifications() {}

    static void register(LauncherBridge bridge) {
        final Context c = bridge.context();
        channels(c);
        bridge.handle("android:notify", p -> {
            post(c, p);
            return LauncherEndpoints.success();
        });
        bridge.handle("android:notifyPermission", p -> {
            askOnce(bridge);
            return LauncherEndpoints.success();
        });
        // The bell menu's switch (launcher src/renderer/components/social/notifications_menu.tsx): on, the app stays
        // online in the background (KeepOnline) and posts notifications; off, neither.
        bridge.handle("android:keepOnline", p -> {
            final boolean on = p.optBoolean("on", true);
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", on).apply();
            final Intent service = new Intent(c, KeepOnline.class);
            if (on) {
                bridge.activity().runOnUiThread(() -> {
                    try {
                        c.startForegroundService(service);
                    } catch (Exception e) {
                        Log.w(LauncherActivity.TAG, "keep online: not started", e);
                    }
                });
            } else {
                c.stopService(service);
            }
            return LauncherEndpoints.success();
        });
    }

    static void channels(Context c) {
        final NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_CHAT, "Messages", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_INVITES, "Invites and friend requests",
                NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_MATCH, "Match found", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_RECORDING, "Highlight videos",
                NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ONLINE, "Staying online",
                NotificationManager.IMPORTANCE_MIN));
    }

    /** Android 13 and newer: the notification permission, asked the first time the player signs in (never again). */
    private static void askOnce(LauncherBridge bridge) {
        if (Build.VERSION.SDK_INT < 33) return;
        final LauncherActivity a = bridge.activity();
        if (a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        final SharedPreferences prefs = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs.getBoolean("asked", false)) return;
        prefs.edit().putBoolean("asked", true).apply();
        a.runOnUiThread(() -> a.requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 7301));
    }

    static boolean on(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", true);
    }

    private static void post(Context c, JSONObject p) {
        if (!on(c) || appInFront(c)) return;
        if (Build.VERSION.SDK_INT >= 33
                && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        final String channel = p.optString("channel", CHANNEL_CHAT);
        final String tag = p.optString("tag", channel);
        final Notification n = new Notification.Builder(c, channel)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(p.optString("title", "Brawl Online"))
                .setContentText(p.optString("body", ""))
                .setStyle(new Notification.BigTextStyle().bigText(p.optString("body", "")))
                .setCategory(CHANNEL_CHAT.equals(channel) ? Notification.CATEGORY_MESSAGE : Notification.CATEGORY_SOCIAL)
                .setAutoCancel(true)
                .setContentIntent(openApp(c))
                .build();
        final NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(tag, 1, n);
            Log.i(LauncherActivity.TAG, "notification (" + channel + "): " + tag);
        }
    }

    static PendingIntent openApp(Context c) {
        Intent open = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (open == null) open = new Intent(c, LauncherActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** One of the app's processes (launcher, ":game", ":dolphin") has a screen in front. */
    private static boolean appInFront(Context c) {
        final ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null || am.getRunningAppProcesses() == null) return false;
        for (ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
            if (info.processName.startsWith(c.getPackageName())
                    && info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                return true;
            }
        }
        return false;
    }

    /**
     * Keeps the launcher's process running while the app is in the background, so its social stream stays connected
     * (the player stays online) and the notifications above can be posted. Without it Android freezes a background app
     * within seconds: the stream drops, the player shows as offline, and DMs and invites never arrive. A foreground
     * service (remote messaging) with a quiet notification of its own; the bell menu's switch turns it off. Closing the
     * app from the recent apps ends it (the launcher's page, which holds the stream, is gone then).
     */
    public static final class KeepOnline extends Service {
        @Override
        public IBinder onBind(Intent intent) { return null; }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            channels(this);
            final Notification n = new Notification.Builder(this, CHANNEL_ONLINE)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle("Brawl Online: online")
                    .setContentText("Messages, invites and friend requests reach you. Turn off in the bell menu.")
                    .setOngoing(true)
                    .setContentIntent(openApp(this))
                    .build();
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(7304, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING);
                } else {
                    startForeground(7304, n);
                }
            } catch (Exception e) {
                Log.w(LauncherActivity.TAG, "keep online: no foreground", e);
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        @Override
        public void onTaskRemoved(Intent rootIntent) {
            stopSelf();
        }
    }
}
