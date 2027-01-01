package com.chesshint.panel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Dedicated MediaProjection foreground service (type=mediaProjection) for:
 *  - MODE_RECORD: Clean 1080p 60fps MP4 recording saved to Movies/ChessHintPanel via MediaStore.
 *  - MODE_LIVE:   Clean H.264 + silent AAC RTMP/RTMPS broadcast for TikTok Live.
 *
 * Kept completely separate from OverlayService and ScreenCaptureService (AccessibilityService)
 * so Android 15 board reading via takeScreenshot() never conflicts with recording or streaming.
 * When the user selects "A single app" in the Android 14/15 picker, all overlays and floating
 * controls are automatically excluded from the output video/stream.
 */
public class CleanMediaService extends Service {

    public static final int MODE_NONE = 0;
    public static final int MODE_RECORD = 1;
    public static final int MODE_LIVE = 2;

    public static final String ACTION_START = "chesshint.media.start";
    public static final String ACTION_STOP = "chesshint.media.stop";
    private static final String EXTRA_MODE = "mode";
    private static final String EXTRA_CODE = "code";
    private static final String EXTRA_DATA = "data";

    private static final String CHANNEL_ID = "chesshint_media";
    private static final int NOTIF_ID = 43;

    public interface StateListener {
        void onMediaStateChanged();
    }

    private static volatile CleanMediaService INSTANCE;
    private static volatile int activeMode = MODE_NONE;
    private static volatile long startedAtMs = 0;
    private static volatile String statusText = "";
    private static volatile String lastError = "";
    private static volatile int lastErrorMode = MODE_NONE;
    private static volatile boolean connecting = false;
    private static volatile StateListener stateListener;

    private static volatile int pendingCode = 0;
    private static volatile Intent pendingData = null;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaProjection projection;
    private MediaProjection.Callback projCallback;
    private VirtualDisplay virtualDisplay;

    // Recording state
    private MediaRecorder recorder;
    private Uri outputUri;
    private ParcelFileDescriptor outputPfd;
    private String outputName;

    // Live streaming state
    private CleanStreamEncoder streamEncoder;
    private int currentRequestedMode = MODE_NONE;
    private boolean destroyed;

    public static void setStateListener(StateListener l) {
        stateListener = l;
    }

    public static boolean isRecording() {
        return activeMode == MODE_RECORD;
    }

    public static boolean isStreaming() {
        return activeMode == MODE_LIVE;
    }

    public static boolean isConnecting() {
        return activeMode == MODE_LIVE && connecting;
    }

    public static int activeMode() {
        return activeMode;
    }

    public static long elapsedMs() {
        return startedAtMs == 0 ? 0 : Math.max(0, System.currentTimeMillis() - startedAtMs);
    }

    public static String statusText() {
        return statusText == null ? "" : statusText;
    }

    public static String lastError() {
        return lastError == null ? "" : lastError;
    }

    public static int lastErrorMode() {
        return lastErrorMode;
    }

    public static void startWithProjection(Context ctx, int mode, int code, Intent data) {
        pendingCode = code;
        pendingData = new Intent(data);
        Intent i = new Intent(ctx, CleanMediaService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_MODE, mode);
        i.putExtra(EXTRA_CODE, code);
        i.putExtra(EXTRA_DATA, data);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    public static void stop(Context ctx) {
        CleanMediaService s = INSTANCE;
        if (s != null) {
            s.main.post(s::stopAndFinish);
        }
        try {
            ctx.stopService(new Intent(ctx, CleanMediaService.class));
        } catch (Throwable ignored) { }
    }

    private static void notifyState() {
        StateListener l = stateListener;
        if (l != null) {
            new Handler(Looper.getMainLooper()).post(l::onMediaStateChanged);
        }
        OverlayService.mediaStateChanged();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        INSTANCE = this;
        destroyed = false;
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAndFinish();
            return START_NOT_STICKY;
        }

        int mode = intent != null ? intent.getIntExtra(EXTRA_MODE, MODE_RECORD) : MODE_RECORD;
        goForeground(mode == MODE_LIVE ? "Preparing TikTok Live…" : "Preparing clean recording…");

        int code = pendingCode;
        Intent data = pendingData;
        if (intent != null && intent.hasExtra(EXTRA_DATA)) {
            code = intent.getIntExtra(EXTRA_CODE, code);
            try {
                Intent d = intent.getParcelableExtra(EXTRA_DATA);
                if (d != null) data = d;
            } catch (Throwable ignored) { }
        }
        pendingCode = 0;
        pendingData = null;

        if (data == null) {
            failAndStop("Missing screen capture permission data");
            return START_NOT_STICKY;
        }

        releaseAll();
        lastError = "";

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            failAndStop("MediaProjection service unavailable");
            return START_NOT_STICKY;
        }
        try {
            projection = mpm.getMediaProjection(code, data);
        } catch (Throwable t) {
            CrashGuard.record(this, "CleanMediaService getMediaProjection", t);
            failAndStop("Could not start projection: " + t.getMessage());
            return START_NOT_STICKY;
        }
        if (projection == null) {
            failAndStop("Screen capture permission was not granted");
            return START_NOT_STICKY;
        }

        // Android 14+ requires registering MediaProjection.Callback BEFORE createVirtualDisplay()
        final MediaProjection proj = projection;
        projCallback = new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (destroyed || projection != proj) return;
                main.post(() -> {
                    if (destroyed || projection != proj) return;
                    CrashGuard.step(CleanMediaService.this, "CleanMediaService MediaProjection onStop");
                    stopAndFinish();
                });
            }

            @Override
            public void onCapturedContentResize(int width, int height) {
                // Handled gracefully; VirtualDisplay scales content to the encoder/recorder surface.
            }

            @Override
            public void onCapturedContentVisibilityChanged(boolean isVisible) {
                // No-op.
            }
        };
        try {
            projection.registerCallback(projCallback, main);
        } catch (Throwable t) {
            CrashGuard.record(this, "CleanMediaService registerCallback", t);
        }

        if (mode == MODE_LIVE) {
            startLiveStream();
        } else {
            startCleanRecording();
        }
        return START_NOT_STICKY;
    }

    // ==================================================================== Clean 1080p60 MP4 Recording

    private void startCleanRecording() {
        int[][] attempts = buildRecordProfiles();
        String lastErr = "";

        for (int[] cfg : attempts) {
            int w = cfg[0], h = cfg[1], fps = cfg[2], bitrate = cfg[3];
            try {
                cleanupRecorder();
                createMediaStoreOutput();
                if (outputPfd == null) {
                    lastErr = "Could not create MP4 file in Movies/ChessHintPanel";
                    break;
                }

                MediaRecorder mr = new MediaRecorder();
                mr.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                mr.setOutputFile(outputPfd.getFileDescriptor());
                mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                mr.setVideoSize(w, h);
                mr.setVideoFrameRate(fps);
                mr.setVideoEncodingBitRate(bitrate);
                mr.prepare();

                Surface surf = mr.getSurface();
                int dpi = getResources().getDisplayMetrics().densityDpi;
                virtualDisplay = projection.createVirtualDisplay(
                        "chesshint-clean-rec",
                        w, h, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        surf, null, main);
                mr.start();

                recorder = mr;
                activeMode = MODE_RECORD;
                connecting = false;
                startedAtMs = System.currentTimeMillis();
                statusText = "Recording " + h + "p " + fps + "fps → Movies/ChessHintPanel";
                goForeground("Clean Recording (" + w + "x" + h + " @ " + fps + "fps)");
                toast("Clean recording started (" + w + "×" + h + " " + fps + "fps)");
                CrashGuard.step(this, "Clean recording started " + w + "x" + h + "@" + fps);
                notifyState();
                return;
            } catch (Throwable t) {
                lastErr = t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
                CrashGuard.step(this, "Clean recording attempt " + w + "x" + h + "@" + fps + " failed: " + lastErr);
                if (virtualDisplay != null) {
                    try { virtualDisplay.release(); } catch (Throwable ignored) { }
                    virtualDisplay = null;
                }
                cleanupRecorder();
                deletePendingOutput();
            }
        }
        failAndStop("Could not start recording" + (lastErr.isEmpty() ? "" : ": " + lastErr));
    }

    private void createMediaStoreOutput() throws Exception {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        outputName = "ChessHint_" + ts + ".mp4";
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.DISPLAY_NAME, outputName);
        cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/ChessHintPanel");
        cv.put(MediaStore.Video.Media.IS_PENDING, 1);

        ContentResolver resolver = getContentResolver();
        outputUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
        if (outputUri != null) {
            outputPfd = resolver.openFileDescriptor(outputUri, "rw");
        }
    }

    private void finalizeOutputFile() {
        if (outputUri != null) {
            try {
                ContentValues done = new ContentValues();
                done.put(MediaStore.Video.Media.IS_PENDING, 0);
                getContentResolver().update(outputUri, done, null, null);
                toast("Saved Movies/ChessHintPanel/" + (outputName == null ? "video.mp4" : outputName));
            } catch (Throwable ignored) { }
            outputUri = null;
        }
        closeOutputPfd();
    }

    private void deletePendingOutput() {
        if (outputUri != null) {
            try { getContentResolver().delete(outputUri, null, null); } catch (Throwable ignored) { }
            outputUri = null;
        }
        closeOutputPfd();
    }

    private void closeOutputPfd() {
        if (outputPfd != null) {
            try { outputPfd.close(); } catch (Throwable ignored) { }
            outputPfd = null;
        }
    }

    private void cleanupRecorder() {
        if (recorder != null) {
            try { recorder.reset(); } catch (Throwable ignored) { }
            try { recorder.release(); } catch (Throwable ignored) { }
            recorder = null;
        }
    }

    private int[][] buildRecordProfiles() {
        Point p = screenSize();
        boolean landscape = p.x > p.y;
        int fhdW = landscape ? 1920 : 1080;
        int fhdH = landscape ? 1080 : 1920;
        int hdW = landscape ? 1280 : 720;
        int hdH = landscape ? 720 : 1280;
        return new int[][]{
                {fhdW, fhdH, 60, 12_000_000},
                {fhdW, fhdH, 30, 8_000_000},
                {hdW, hdH, 60, 8_000_000},
                {hdW, hdH, 30, 5_000_000}
        };
    }

    // ==================================================================== Clean TikTok Live (RTMP/RTMPS)

    private void startLiveStream() {
        Prefs prefs = new Prefs(this);
        String url = prefs.rtmpUrl();
        String key = prefs.rtmpKey();
        String err = RtmpClient.validateConfig(url, key);
        if (!err.isEmpty()) {
            failAndStop(err);
            return;
        }

        Point p = screenSize();
        boolean landscape = p.x > p.y;
        int w = landscape ? 1920 : 1080;
        int h = landscape ? 1080 : 1920;
        int fps = 30;
        int bitrate = 4_500_000;

        activeMode = MODE_LIVE;
        connecting = true;
        startedAtMs = 0;
        statusText = "Connecting to TikTok Live…";
        goForeground("Connecting to TikTok Live…");
        notifyState();

        CleanStreamEncoder enc = new CleanStreamEncoder(w, h, fps, bitrate, url, key,
                new CleanStreamEncoder.Callback() {
                    @Override
                    public void onConnecting() {
                        main.post(() -> {
                            if (destroyed || streamEncoder == null) return;
                            connecting = true;
                            statusText = "Connecting to TikTok Live…";
                            goForeground("Connecting to TikTok Live…");
                            notifyState();
                        });
                    }

                    @Override
                    public void onLive() {
                        main.post(() -> {
                            if (destroyed || streamEncoder == null) return;
                            connecting = false;
                            startedAtMs = System.currentTimeMillis();
                            statusText = "LIVE • " + w + "×" + h + " @ " + fps + "fps";
                            goForeground("TikTok LIVE (" + w + "x" + h + " @ " + fps + "fps)");
                            toast("TikTok Live started!");
                            CrashGuard.step(CleanMediaService.this, "TikTok Live started " + w + "x" + h + "@" + fps);
                            notifyState();
                        });
                    }

                    @Override
                    public void onError(String message) {
                        main.post(() -> {
                            if (destroyed) return;
                            CrashGuard.note(CleanMediaService.this, "TikTok Live", message);
                            failAndStop("Live error: " + message);
                        });
                    }

                    @Override
                    public void onStopped() {
                        main.post(() -> {
                            if (!destroyed && activeMode == MODE_LIVE) {
                                stopAndFinish();
                            }
                        });
                    }
                });

        try {
            Surface surf = enc.prepareSurface();
            int dpi = getResources().getDisplayMetrics().densityDpi;
            virtualDisplay = projection.createVirtualDisplay(
                    "chesshint-clean-live",
                    w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surf, null, main);
            streamEncoder = enc;
            enc.start();
        } catch (Throwable t) {
            CrashGuard.record(this, "CleanMediaService startLiveStream", t);
            enc.stop();
            failAndStop("Could not start live encoder: " + t.getMessage());
        }
    }

    // ==================================================================== lifecycle & cleanup

    private void failAndStop(String msg) {
        lastError = msg == null ? "Unknown error" : msg;
        lastErrorMode = currentRequestedMode;
        statusText = lastError;
        toast(lastError);
        stopAndFinish();
    }

    private void stopAndFinish() {
        boolean wasRecording = (activeMode == MODE_RECORD && recorder != null);
        releaseAll();
        if (wasRecording) {
            toast("Clean recording stopped");
        }
        activeMode = MODE_NONE;
        connecting = false;
        startedAtMs = 0;
        if (lastError == null || lastError.isEmpty()) {
            statusText = "";
        }
        notifyState();
        try { stopForeground(true); } catch (Throwable ignored) { }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignored) { }
        stopSelf();
    }

    private void releaseAll() {
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Throwable ignored) { }
            virtualDisplay = null;
        }
        if (streamEncoder != null) {
            CleanStreamEncoder e = streamEncoder;
            streamEncoder = null;
            try { e.stop(); } catch (Throwable ignored) { }
        }
        if (recorder != null) {
            boolean ok = false;
            try {
                recorder.stop();
                ok = true;
            } catch (Throwable ignored) { }
            cleanupRecorder();
            if (ok) finalizeOutputFile();
            else deletePendingOutput();
        } else {
            deletePendingOutput();
        }
        if (projection != null) {
            if (projCallback != null) {
                try { projection.unregisterCallback(projCallback); } catch (Throwable ignored) { }
                projCallback = null;
            }
            try { projection.stop(); } catch (Throwable ignored) { }
            projection = null;
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        releaseAll();
        activeMode = MODE_NONE;
        connecting = false;
        startedAtMs = 0;
        if (INSTANCE == this) INSTANCE = null;
        notifyState();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Clean Record & Live",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) { }
    }

    private void goForeground(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 10,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 11,
                new Intent(this, CleanMediaService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Chess Hint Panel — Clean Capture")
                .setContentText(text)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(R.drawable.ic_stat, "STOP", stop).build())
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            CrashGuard.record(this, "CleanMediaService startForeground", t);
            try { startForeground(NOTIF_ID, n); } catch (Throwable ignored) { }
        }
    }

    @SuppressWarnings("deprecation")
    private Point screenSize() {
        Point p = new Point();
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (Build.VERSION.SDK_INT >= 30) {
                Rect b = wm.getMaximumWindowMetrics().getBounds();
                p.set(b.width(), b.height());
            } else {
                Display d = wm.getDefaultDisplay();
                DisplayMetrics dm = new DisplayMetrics();
                d.getRealMetrics(dm);
                p.set(dm.widthPixels, dm.heightPixels);
            }
        } catch (Throwable ignored) { }
        if (p.x <= 0 || p.y <= 0) {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            p.set(dm.widthPixels, dm.heightPixels);
        }
        return p;
    }

    private void toast(String s) {
        main.post(() -> {
            try { Toast.makeText(CleanMediaService.this, s, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) { }
        });
    }
}
