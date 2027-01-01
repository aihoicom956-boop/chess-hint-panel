package com.chesshint.panel;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Matrix;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Grabs frames of the phone screen via {@link ScreenCaptureService} (AccessibilityService.takeScreenshot(),
 * Android 11–15 / API 30–35).
 *
 * Safety guarantees:
 *  1) Strict monotonic cooldown (SystemClock.elapsedRealtime()) defaulting to 1010 ms across all
 *     Android versions (~1 call/sec AOSP/OEM limit), with gentle adaptive backoff up to 1400 ms and
 *     120 ms retry on ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (healing back to 1010 ms on clean streaks).
 *  2) Leak-free HardwareBuffer -> software ARGB_8888 Bitmap conversion: always recycles the
 *     temporary hardware wrapper bitmap and closes HardwareBuffer in finally.
 *  3) Cancellation-safe late callbacks: if a request times out or release() runs while the OS
 *     callback is still in flight, the late Bitmap is recycled immediately instead of leaking.
 *  4) Explicit boolean blank-frame detection (avoids timestamp tie/race bugs).
 */
public class ScreenGrab {

    private static final int ERROR_SECURE_WINDOW = 6; // AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34+)
    private static final long DEFAULT_MIN_INTERVAL_MS = 1010L;
    private static final long MAX_MIN_INTERVAL_MS = 1400L;

    private final Context ctx;
    private final ExecutorService captureExec;
    private final Object lock = new Object();
    private final Object captureLock = new Object();

    private Bitmap lastBitmap;
    private long frameSeq = 0;

    private volatile boolean dead = false;
    private volatile String lastError = "";
    private volatile int frames = 0;
    private volatile long lastFrameAtElapsed = 0;
    private volatile boolean lastFrameBlank = false;
    private volatile long lastAttemptAtElapsed = 0;
    private volatile long minIntervalMs = DEFAULT_MIN_INTERVAL_MS;
    private volatile int rateLimitHits = 0;
    private int cleanStreak = 0;

    public ScreenGrab(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : null;
        this.ctx = app != null ? app : ctx;
        this.captureExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "chesshint-shots");
            t.setDaemon(true);
            return t;
        });
    }

    public boolean init() {
        if (dead) return false;
        if (Build.VERSION.SDK_INT < 30) {
            lastError = "Android 11 (API 30) or higher is required for Accessibility screenshots";
            return false;
        }
        if (!ScreenCaptureService.isConnected()) {
            lastError = "Accessibility screen reading service is not enabled";
            return false;
        }
        lastError = "";
        CrashGuard.step(ctx, "ScreenGrab init OK (takeScreenshot, cooldown=" + minIntervalMs + "ms)");
        return true;
    }

    /** Current adaptive minimum interval between takeScreenshot() calls (ms). */
    public long minIntervalMs() {
        return minIntervalMs;
    }

    /** Tight polling interval for Auto Mode matched right above the 1010ms Android 15 limit. */
    public long recommendedPollMs() {
        return Math.max(1020L, minIntervalMs + 10L);
    }

    /** Number of times Android returned ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT in this session. */
    public int rateLimitHits() {
        return rateLimitHits;
    }

    /** ms since the last frame arrived (monotonic clock), or -1 if none yet */
    public long msSinceLastFrame() {
        long t = lastFrameAtElapsed;
        return t == 0 ? -1 : Math.max(0L, SystemClock.elapsedRealtime() - t);
    }

    /** true when the most recent screenshot was flat/blank or rejected as FLAG_SECURE */
    public boolean lastFrameLookedBlank() {
        return lastFrameBlank;
    }

    public String lastError() { return lastError; }

    public int frameCount() { return frames; }

    /** No-op retained for compatibility with display orientation changes (takeScreenshot queries live display). */
    public void refresh() { }

    private static boolean isBlank(Bitmap b) {
        if (b == null || b.isRecycled() || b.getWidth() <= 0 || b.getHeight() <= 0) return true;
        try {
            int n = 12, sum = 0, sumSq = 0, count = 0, min = 255, max = 0;
            int w = b.getWidth(), h = b.getHeight();
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    int px = Math.min(w - 1, (x + 1) * w / (n + 1));
                    int py = Math.min(h - 1, (y + 1) * h / (n + 1));
                    int c = b.getPixel(px, py);
                    int lum = (((c >> 16) & 255) * 30 + ((c >> 8) & 255) * 59 + (c & 255) * 11) / 100;
                    sum += lum;
                    sumSq += lum * lum;
                    count++;
                    if (lum < min) min = lum;
                    if (lum > max) max = lum;
                }
            }
            if (count == 0) return true;
            double mean = sum / (double) count;
            double var = sumSq / (double) count - mean * mean;
            return (max - min < 10) && (var < 12);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private Point realSize() {
        Point p = new Point();
        if (ctx == null) return p;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= 30) {
                    Rect b = wm.getMaximumWindowMetrics().getBounds();
                    p.set(b.width(), b.height());
                } else {
                    Display d = wm.getDefaultDisplay();
                    DisplayMetrics dm = new DisplayMetrics();
                    d.getRealMetrics(dm);
                    p.set(dm.widthPixels, dm.heightPixels);
                }
            }
        } catch (Throwable ignored) { }
        if (p.x <= 0 || p.y <= 0) {
            try {
                DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
                p.set(dm.widthPixels, dm.heightPixels);
            } catch (Throwable ignored) { }
        }
        return p;
    }

    private static String describeError(int code) {
        switch (code) {
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR:
                return "internal screenshot error";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS:
                return "accessibility screenshot permission missing";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT:
                return "screenshot rate-limited by Android";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY:
                return "invalid display";
            case AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW:
                return "invalid window";
            case ERROR_SECURE_WINDOW:
                return "screen content is protected (FLAG_SECURE)";
            default:
                return "screenshot error code " + code;
        }
    }

    /** Returns a copy of the most recently captured frame, or null if none exists yet. */
    public Bitmap grab() {
        if (dead) return null;
        synchronized (lock) {
            if (lastBitmap != null && !lastBitmap.isRecycled()) {
                try {
                    return lastBitmap.copy(Bitmap.Config.ARGB_8888, false);
                } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    /** Takes a fresh screenshot, waiting up to ms (including any rate-limit cooldown and retries). */
    public Bitmap grabWait(long ms) {
        return grabFresh(ms, null);
    }

    public Bitmap grabWait(long ms, Runnable unusedNudge) {
        return grabFresh(ms, null);
    }

    /**
     * Takes a genuinely fresh screenshot using AccessibilityService.takeScreenshot().
     * Serializes requests, honors the adaptive OS rate-limit interval (~1050ms+), and retries
     * gracefully on ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT. Returns a software ARGB_8888 Bitmap
     * owned by the caller (caller must recycle), or null on failure/timeout.
     */
    public Bitmap grabFresh(long ms, Runnable unusedNudge) {
        if (dead) return null;
        long deadline = SystemClock.elapsedRealtime() + Math.max(400L, ms);

        synchronized (captureLock) {
            while (!dead) {
                ScreenCaptureService svc = ScreenCaptureService.instance();
                if (svc == null) {
                    lastError = "Accessibility screen reading service is not connected";
                    return null;
                }

                long now = SystemClock.elapsedRealtime();
                long lastAt = lastAttemptAtElapsed;
                if (lastAt > 0) {
                    long waitCooldown = (lastAt + minIntervalMs) - now;
                    if (waitCooldown > 0) {
                        if (now + waitCooldown >= deadline) {
                            lastError = "waiting for screenshot cooldown";
                            return null;
                        }
                        try {
                            Thread.sleep(Math.min(waitCooldown, 80L));
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            return null;
                        }
                        continue;
                    }
                }

                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) return null;

                final CaptureResult outcome = new CaptureResult();
                lastAttemptAtElapsed = SystemClock.elapsedRealtime();

                try {
                    svc.captureScreen(captureExec, new ScreenshotCallback(outcome, realSize()));
                } catch (Throwable t) {
                    lastError = t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : ": " + t.getMessage());
                    return null;
                }

                boolean signaled;
                try {
                    long awaitMs = Math.max(400L, Math.min(remaining, 3500L));
                    signaled = outcome.latch.await(awaitMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    outcome.cancelAndRecycle();
                    Thread.currentThread().interrupt();
                    return null;
                }

                if (!signaled) {
                    // Mark cancelled so a late onSuccess() immediately recycles its Bitmap instead of leaking.
                    outcome.cancelAndRecycle();
                    lastError = "screenshot timed out";
                    return null;
                }

                // Refresh completion timestamp so cooldown always respects when the OS finished too.
                lastAttemptAtElapsed = SystemClock.elapsedRealtime();

                if (dead) {
                    outcome.cancelAndRecycle();
                    return null;
                }

                Bitmap fresh = outcome.takeBitmap();
                if (fresh != null) {
                    boolean blank = isBlank(fresh);
                    Bitmap callerCopy = null;
                    synchronized (lock) {
                        if (dead) {
                            try { fresh.recycle(); } catch (Throwable ignored) { }
                            return null;
                        }
                        frames++;
                        cleanStreak++;
                        if (cleanStreak >= 6 && minIntervalMs > DEFAULT_MIN_INTERVAL_MS) {
                            minIntervalMs = Math.max(DEFAULT_MIN_INTERVAL_MS, minIntervalMs - 20L);
                            cleanStreak = 0;
                        }
                        lastFrameBlank = blank;
                        lastFrameAtElapsed = SystemClock.elapsedRealtime();
                        frameSeq++;
                        lastError = "";
                        if (lastBitmap != null && lastBitmap != fresh) {
                            try { lastBitmap.recycle(); } catch (Throwable ignored) { }
                        }
                        lastBitmap = fresh;
                        try {
                            callerCopy = lastBitmap.copy(Bitmap.Config.ARGB_8888, false);
                        } catch (Throwable t) {
                            lastError = t.getClass().getSimpleName()
                                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
                        }
                    }
                    return callerCopy;
                }

                lastError = outcome.error == null ? "screenshot failed" : outcome.error;
                if (outcome.errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    rateLimitHits++;
                    cleanStreak = 0;
                    minIntervalMs = Math.min(MAX_MIN_INTERVAL_MS, minIntervalMs + 40L);
                    long backoff = 120L;
                    if (SystemClock.elapsedRealtime() + backoff < deadline) {
                        try {
                            Thread.sleep(backoff);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                            return null;
                        }
                        continue;
                    }
                } else if (outcome.errorCode == ERROR_SECURE_WINDOW) {
                    lastFrameBlank = true;
                    lastFrameAtElapsed = SystemClock.elapsedRealtime();
                }
                return null;
            }
        }
        return null;
    }

    /**
     * Grabs a fresh frame. Since Android's takeScreenshot() is throttled to ~1 call/sec,
     * returns immediately after the single fresh capture rather than blocking an extra second.
     */
    public Bitmap grabStable() {
        return grabStable(null);
    }

    public Bitmap grabStable(Runnable unusedNudge) {
        long timeout = Math.max(2000L, minIntervalMs + 950L);
        return grabFresh(timeout, null);
    }

    public void release() {
        dead = true;
        synchronized (lock) {
            if (lastBitmap != null) {
                try { lastBitmap.recycle(); } catch (Throwable ignored) { }
                lastBitmap = null;
            }
            lock.notifyAll();
        }
        try { captureExec.shutdownNow(); } catch (Throwable ignored) { }
    }

    private static final class CaptureResult {
        final CountDownLatch latch = new CountDownLatch(1);
        private Bitmap bitmap;
        private boolean cancelled;
        volatile int errorCode;
        volatile String error;

        synchronized void setBitmap(Bitmap b) {
            if (cancelled) {
                if (b != null) {
                    try { b.recycle(); } catch (Throwable ignored) { }
                }
                return;
            }
            bitmap = b;
        }

        synchronized Bitmap takeBitmap() {
            Bitmap b = bitmap;
            bitmap = null;
            return b;
        }

        synchronized void cancelAndRecycle() {
            cancelled = true;
            if (bitmap != null) {
                try { bitmap.recycle(); } catch (Throwable ignored) { }
                bitmap = null;
            }
        }
    }

    private static final class ScreenshotCallback implements AccessibilityService.TakeScreenshotCallback {
        private final CaptureResult outcome;
        private final Point displaySize;

        ScreenshotCallback(CaptureResult outcome, Point displaySize) {
            this.outcome = outcome;
            this.displaySize = displaySize;
        }

        @Override
        public void onSuccess(AccessibilityService.ScreenshotResult result) {
            Bitmap decoded = null;
            try {
                if (result == null) {
                    outcome.error = "empty screenshot result";
                    return;
                }
                HardwareBuffer hb = result.getHardwareBuffer();
                ColorSpace cs = result.getColorSpace();
                if (hb == null || (Build.VERSION.SDK_INT >= 29 && hb.isClosed())) {
                    outcome.error = "empty screenshot buffer";
                    return;
                }
                Bitmap hw = null;
                try {
                    hw = Bitmap.wrapHardwareBuffer(hb, cs);
                    if (hw == null) {
                        outcome.error = "failed to wrap screenshot buffer";
                        return;
                    }
                    decoded = hw.copy(Bitmap.Config.ARGB_8888, false);
                } finally {
                    if (hw != null) {
                        try { hw.recycle(); } catch (Throwable ignored) { }
                    }
                    try { hb.close(); } catch (Throwable ignored) { }
                }
                if (decoded == null) {
                    outcome.error = "failed to copy screenshot pixels";
                    return;
                }
                if (displaySize != null
                        && decoded.getWidth() == displaySize.y
                        && decoded.getHeight() == displaySize.x
                        && displaySize.x != displaySize.y) {
                    Matrix m = new Matrix();
                    m.postRotate(90);
                    try {
                        Bitmap rotated = Bitmap.createBitmap(decoded, 0, 0,
                                decoded.getWidth(), decoded.getHeight(), m, true);
                        if (rotated != decoded) {
                            decoded.recycle();
                            decoded = rotated;
                        }
                    } catch (Throwable ignored) { }
                }
                outcome.setBitmap(decoded);
                decoded = null; // ownership transferred to outcome
            } catch (Throwable t) {
                if (decoded != null) {
                    try { decoded.recycle(); } catch (Throwable ignored) { }
                }
                outcome.error = t.getClass().getSimpleName()
                        + (t.getMessage() == null ? "" : ": " + t.getMessage());
            } finally {
                outcome.latch.countDown();
            }
        }

        @Override
        public void onFailure(int errorCode) {
            outcome.errorCode = errorCode;
            outcome.error = describeError(errorCode);
            outcome.latch.countDown();
        }
    }
}
