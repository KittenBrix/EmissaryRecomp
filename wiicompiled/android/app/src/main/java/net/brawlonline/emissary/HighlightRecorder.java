package net.brawlonline.emissary;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Saving highlights as a video on a phone (test build). The desktop renders them with a render Dolphin, which a phone
 * hasn't got; here the game plays them (the launcher's playHighlights, in the order the player ticked them) and Android's
 * screen capture (MediaProjection) records the screen to one MP4 in Movies/Brawl Online. Android asks the player to
 * allow the capture each time (it cannot be skipped). The recording is paused while the playback loads or fast-forwards
 * to a clip (the comm file's status: only "playing" is kept) and ends when the queue has ended, the game has closed, or
 * after 20 minutes. Video only: recording the game's sound needs the microphone permission, which the app doesn't ask
 * for.
 *
 * The page (brawlonline.net launcher src/android/highlights.ts): `android:recordHighlights {name}` (asks, starts the
 * recorder, paused) before it starts the playback, then `android:recordComm {comm}` with the playback's comm file.
 */
final class HighlightRecorder {
    private static final String TAG = "BrawlOnlineRecord";
    private static final long MAX_MS = 20 * 60 * 1000L;

    private static volatile CountDownLatch consent;
    private static volatile int consentCode;
    private static volatile Intent consentData;
    private static volatile CountDownLatch started;
    private static volatile String startError;
    private static volatile String commPath;
    private static volatile boolean recording;

    private HighlightRecorder() {}

    static void register(LauncherBridge bridge) {
        final Context c = bridge.context();
        bridge.handle("android:recordHighlights", p -> {
            if (recording) throw new IllegalStateException("A highlight video is being saved already.");
            final String name = p.optString("name", "Brawl Online highlights");
            consent = new CountDownLatch(1);
            consentCode = Activity.RESULT_CANCELED;
            consentData = null;
            commPath = null;
            bridge.activity().runOnUiThread(() -> bridge.activity().startActivity(new Intent(c, Consent.class)));
            if (!consent.await(2, TimeUnit.MINUTES) || consentCode != Activity.RESULT_OK || consentData == null) {
                throw new IllegalStateException("Screen recording wasn't allowed, so no video was saved.");
            }
            started = new CountDownLatch(1);
            startError = null;
            final Intent service = new Intent(c, Service_.class)
                    .putExtra("code", consentCode).putExtra("data", consentData).putExtra("name", name);
            c.startForegroundService(service);
            if (!started.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("The recorder did not start.");
            if (startError != null) throw new IllegalStateException(startError);
            return LauncherEndpoints.success();
        });
        bridge.handle("android:recordComm", p -> {
            commPath = p.getString("comm");
            return LauncherEndpoints.success();
        });
        bridge.handle("android:recordCancel", p -> {
            c.stopService(new Intent(c, Service_.class));
            return LauncherEndpoints.success();
        });
    }

    /** No window of its own: Android's "Start recording?" question, answered back to the waiting endpoint. */
    public static final class Consent extends Activity {
        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            final MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            // The whole screen: the game runs in its own process and task (a single-app capture of the launcher
            // would record the launcher).
            final Intent ask = Build.VERSION.SDK_INT >= 34
                    ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : mpm.createScreenCaptureIntent();
            startActivityForResult(ask, 1);
        }

        @Override
        protected void onActivityResult(int requestCode, int resultCode, Intent data) {
            consentCode = resultCode;
            consentData = data;
            final CountDownLatch l = consent;
            if (l != null) l.countDown();
            finish();
        }
    }

    /** The recorder: a foreground service of type mediaProjection, as Android 14 requires for a capture. */
    public static final class Service_ extends Service {
        private MediaProjection projection;
        private VirtualDisplay display;
        private MediaRecorder recorder;
        private Uri video;
        private ParcelFileDescriptor fd;
        private Handler handler;
        private boolean paused;
        private boolean sawPlaying;
        private long startedAt;
        private int gameGoneChecks;
        private boolean done;

        @Override
        public IBinder onBind(Intent intent) { return null; }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            if (intent == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            LauncherNotifications.channels(this);
            final Notification n = new Notification.Builder(this, LauncherNotifications.CHANNEL_RECORDING)
                    .setSmallIcon(android.R.drawable.presence_video_online)
                    .setContentTitle("Saving a highlight video")
                    .setContentText("Recording while the highlights play")
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(7302, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(7302, n);
            }
            try {
                begin(intent);
                recording = true;
            } catch (Exception e) {
                Log.w(TAG, "the recorder did not start", e);
                startError = "The recorder did not start: " + e.getMessage();
                cleanUp(false);
                stopSelf();
            }
            final CountDownLatch l = started;
            if (l != null) l.countDown();
            return START_NOT_STICKY;
        }

        private void begin(Intent intent) throws Exception {
            final MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            projection = mpm.getMediaProjection(intent.getIntExtra("code", 0), intent.getParcelableExtra("data"));
            if (projection == null) throw new IllegalStateException("no screen capture");
            handler = new Handler(Looper.getMainLooper());
            projection.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() { handler.post(() -> finish("the capture was stopped")); }
            }, handler);

            // The screen's size, the long edge at most 1920 (even numbers, as the encoder needs), landscape as games are.
            final DisplayMetrics m = new DisplayMetrics();
            ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(m);
            int w = Math.max(m.widthPixels, m.heightPixels);
            int h = Math.min(m.widthPixels, m.heightPixels);
            if (w > 1920) {
                h = h * 1920 / w;
                w = 1920;
            }
            w &= ~1;
            h &= ~1;

            final ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, safeName(intent.getStringExtra("name")) + ".mp4");
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Brawl Online");
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            final ContentResolver cr = getContentResolver();
            video = cr.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (video == null) throw new IllegalStateException("no place in Movies for the video");
            fd = cr.openFileDescriptor(video, "w");

            recorder = new MediaRecorder(this);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(w, h);
            recorder.setVideoFrameRate(60);
            recorder.setVideoEncodingBitRate(w >= 1920 ? 16_000_000 : 10_000_000);
            recorder.setOutputFile(fd.getFileDescriptor());
            recorder.prepare();
            display = projection.createVirtualDisplay("BrawlOnlineHighlights", w, h, m.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, recorder.getSurface(), null, handler);
            recorder.start();
            recorder.pause();
            paused = true;
            startedAt = System.currentTimeMillis();
            Log.i(TAG, "recording " + w + "x" + h + " to " + video);
            handler.postDelayed(this::tick, 250);
        }

        /** Follows the playback's status: records only while a clip plays, ends with the queue. */
        private void tick() {
            if (done) return;
            String state = "";
            final String comm = commPath;
            if (comm != null) {
                try {
                    final File status = new File(comm + ".status.json");
                    if (status.isFile()) {
                        state = new JSONObject(new String(Files.readAllBytes(status.toPath()), StandardCharsets.UTF_8))
                                .optString("state", "");
                    }
                } catch (Exception ignored) {
                    // Read while the game writes it: the next tick reads it whole.
                }
            }
            final boolean playing = "playing".equals(state);
            try {
                if (playing && paused) {
                    recorder.resume();
                    paused = false;
                    sawPlaying = true;
                } else if (!playing && !paused) {
                    recorder.pause();
                    paused = true;
                }
            } catch (Exception e) {
                Log.w(TAG, "pause/resume", e);
            }
            if (sawPlaying && ("ended".equals(state) || "close".equals(state) || "error".equals(state))) {
                finish("the highlights ended");
                return;
            }
            // The game closed (back to the launcher) before or after it played them.
            if (comm != null && !LauncherGame.gameRunning(this)) {
                if (++gameGoneChecks >= 8) {
                    finish("the game closed");
                    return;
                }
            } else {
                gameGoneChecks = 0;
            }
            if (System.currentTimeMillis() - startedAt > MAX_MS) {
                finish("20 minutes");
                return;
            }
            handler.postDelayed(this::tick, 250);
        }

        private void finish(String why) {
            if (done) return;
            Log.i(TAG, "stopping: " + why + (sawPlaying ? "" : " (nothing played: no video)"));
            cleanUp(sawPlaying);
            stopSelf();
        }

        private void cleanUp(boolean keep) {
            done = true;
            recording = false;
            boolean ok = false;
            try {
                if (recorder != null) {
                    if (paused && keep) recorder.resume();
                    recorder.stop();
                    ok = true;
                }
            } catch (Exception e) {
                Log.w(TAG, "the recorder's stop", e);
            }
            if (recorder != null) recorder.release();
            if (display != null) display.release();
            if (projection != null) projection.stop();
            try {
                if (fd != null) fd.close();
            } catch (Exception ignored) {
            }
            if (video == null) return;
            final ContentResolver cr = getContentResolver();
            if (keep && ok) {
                final ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                cr.update(video, done, null, null);
                notifySaved(video);
            } else {
                cr.delete(video, null, null);
            }
        }

        private void notifySaved(Uri uri) {
            final Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            final Notification n = new Notification.Builder(this, LauncherNotifications.CHANNEL_RECORDING)
                    .setSmallIcon(android.R.drawable.presence_video_online)
                    .setContentTitle("Highlight video saved")
                    .setContentText("Movies/Brawl Online: tap to watch")
                    .setAutoCancel(true)
                    .setContentIntent(android.app.PendingIntent.getActivity(this, 2, view,
                            android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT))
                    .build();
            final NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify("highlight-video", 7303, n);
        }

        @Override
        public void onDestroy() {
            if (!done) cleanUp(sawPlaying);
            super.onDestroy();
        }

        private static String safeName(String name) {
            final String s = (name == null ? "" : name).replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
            return s.isEmpty() ? "Brawl Online highlights" : s.length() > 100 ? s.substring(0, 100) : s;
        }
    }
}
