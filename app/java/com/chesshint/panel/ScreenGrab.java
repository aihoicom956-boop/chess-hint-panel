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
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Grabs frames of the phone screen via {@link ScreenCaptureService} (AccessibilityService.takeScreenshot(),
 * Android 11+ / API 30+).
 *
 * Unlike MediaProjection, takeScreenshot() does not conflict with screen recorders such as XRecorder
 * on Android 15. It handles:
 *  1) Safe HardwareBuffer -> software ARGB_8888 Bitmap conversion (always closing HardwareBuffer
 *     and recycling the temporary hardware-backed wrapper bitmap).
 *  2) Adaptive rate-limit pacing for ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT across Android 11–15
 *     (AOSP limits calls to ~1000 ms on API 30–32 and ~333 ms on API 33+; OEM skins may vary).
 *  3) Caching the last decoded Bitmap for diagnostics and read-only lookups.
 */
public class ScreenGrab {

    private static final int ERROR_SECURE_WINDOW = 6; // AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW (API 34+)

    private final Context ctx;
    private final ExecutorService captureExec;
    private final Object lock = new Object();
    private final Object captureLock = new Object();

    private Bitmap lastBitmap;
    private long frameSeq = 0;

    private volatile boolean dead = false;
    private volatile String lastError = "";
    private volatile int frames = 0;
    private volatile long lastFrameAt = 0;
    private volatile long lastBlackAt = 0;
    private volatile long lastAttemptAt = 0;
    private volatile long minIntervalMs;

    public ScreenGrab(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.minIntervalMs = Build.VERSION.SDK_INT >= 33 ? 400L : 1050L;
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
        CrashGuard.step(ctx, "ScreenGrab init OK (AccessibilityService.takeScreenshot, interval=" + minIntervalMs + "ms)");
        return true;
    }

    /** Current adaptive minimum interval between takeScreenshot() calls (ms). */
    public long minIntervalMs() {
        return minIntervalMs;
    }

    /** Recommended polling interval for Auto Mode so background reads avoid rate-limit errors. */
    public long recommendedPollMs() {
        return Math.max(450L, minIntervalMs + 60L);
    }

    /** ms since the last frame arrived, or -1 if none yet */
    public long msSinceLastFrame() {
        long t = lastFrameAt;
        return t == 0 ? -1 : System.currentTimeMillis() - t;
    }

    /** true when the most recent screenshot was flat/blank or rejected as FLAG_SECURE */
    public boolean lastFrameLookedBlank() {
        return lastBlackAt != 0 && lastBlackAt >= lastFrameAt;
    }

    public String lastError() { return lastError; }

    public int frameCount() { return frames; }

    /** No-op retained for compatibility with display orientation changes (takeScreenshot queries live display). */
    public void refresh() { }

    private void checkBlank(Bitmap b) {
        try {
            int n = 12, sum = 0, sumSq = 0, count = 0, min = 255, max = 0;
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    int px = Math.min(b.getWidth() - 1, (x + 1) * b.getWidth() / (n + 1));
                    int py = Math.min(b.getHeight() - 1, (y + 1) * b.getHeight() / (n + 1));
                    int c = b.getPixel(px, py);
                    int lum = (((c >> 16) & 255) * 30 + ((c >> 8) & 255) * 59 + (c & 255) * 11) / 100;
                    sum += lum;
                    sumSq += lum * lum;
                    count++;
                    if (lum < min) min = lum;
                    if (lum > max) max = lum;
                }
            }
            double mean = sum / (double) count;
            double var = sumSq / (double) count - mean * mean;
            if (max - min < 10 && var < 12) lastBlackAt = System.currentTimeMillis();
        } catch (Throwable ignored) { }
    }

    @SuppressWarnings("deprecation")
    private Point realSize() {
        Point p = new Point();
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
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
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            p.set(dm.widthPixels, dm.heightPixels);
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
     * Serializes requests, honors the adaptive OS rate-limit interval, and retries briefly on
     * ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT. Returns a software ARGB_8888 Bitmap owned by
     * the caller, or null on failure/timeout.
     */
    public Bitmap grabFresh(long ms, Runnable unusedNudge) {
        if (dead) return null;
        long deadline = System.currentTimeMillis() + Math.max(400L, ms);

        synchronized (captureLock) {
            while (!dead) {
                ScreenCaptureService svc = ScreenCaptureService.instance();
                if (svc == null) {
                    lastError = "Accessibility screen reading service is not connected";
                    return null;
                }

                long now = System.currentTimeMillis();
                long waitCooldown = (lastAttemptAt + minIntervalMs) - now;
                if (waitCooldown > 0) {
                    if (now + waitCooldown >= deadline) {
                        lastError = "screenshot cooldown exceeded timeout";
                        return null;
                    }
                    try {
                        Thread.sleep(Math.min(waitCooldown, 500L));
                    } catch (InterruptedException ignored) {
                        return null;
                    }
                    continue;
                }

                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) return null;

                final CaptureResult outcome = new CaptureResult();
                lastAttemptAt = System.currentTimeMillis();

                try {
                    svc.captureScreen(captureExec, new ScreenshotCallback(outcome, realSize()));
                } catch (Throwable t) {
                    lastError = t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : ": " + t.getMessage());
                    return null;
                }

                try {
                    long awaitMs = Math.max(400L, Math.min(remaining, 3000L));
                    if (!outcome.latch.await(awaitMs, TimeUnit.MILLISECONDS)) {
                        lastError = "screenshot timed out";
                        return null;
                    }
                } catch (InterruptedException ignored) {
                    return null;
                }

                if (dead) {
                    if (outcome.bitmap != null) {
                        try { outcome.bitmap.recycle(); } catch (Throwable ignored) { }
                    }
                    return null;
                }

                if (outcome.bitmap != null) {
                    Bitmap fresh = outcome.bitmap;
                    frames++;
                    checkBlank(fresh);
                    Bitmap callerCopy = null;
                    synchronized (lock) {
                        if (dead) {
                            try { fresh.recycle(); } catch (Throwable ignored) { }
                            return null;
                        }
                        if (lastBitmap != null && lastBitmap != fresh) {
                            try { lastBitmap.recycle(); } catch (Throwable ignored) { }
                        }
                        lastBitmap = fresh;
                        lastFrameAt = System.currentTimeMillis();
                        frameSeq++;
                        lastError = "";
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
                    // Adaptively raise minimum interval so subsequent polls stop hitting OEM rate limits.
                    minIntervalMs = Math.min(1500L, minIntervalMs + 150L);
                    if (System.currentTimeMillis() + 260L < deadline) {
                        try { Thread.sleep(260L); } catch (InterruptedException ignored) { return null; }
                        continue;
                    }
                } else if (outcome.errorCode == ERROR_SECURE_WINDOW) {
                    lastBlackAt = System.currentTimeMillis();
                }
                return null;
            }
        }
        return null;
    }

    /** Grab a stable fresh frame (confirms settling on API 33+ where fast repeat captures are allowed). */
    public Bitmap grabStable() {
        return grabStable(null);
    }

    public Bitmap grabStable(Runnable unusedNudge) {
        long timeout = Math.max(2200L, minIntervalMs + 900L);
        Bitmap prev = grabFresh(timeout, null);
        if (prev == null) return null;
        // On Android 11–12 (~1050ms OS rate limit), avoid adding a full extra second of latency per manual tap.
        if (minIntervalMs > 700L) return prev;

        int[] prevSmall = thumb(prev, 24);
        for (int i = 0; i < 2; i++) {
            Bitmap next = grabFresh(minIntervalMs + 700L, null);
            if (next == null) return prev;
            int[] small = thumb(next, 24);
            if (sameThumb(prevSmall, small)) {
                prev.recycle();
                return next;
            }
            prev.recycle();
            prev = next;
            prevSmall = small;
        }
        return prev;
    }

    private static int[] thumb(Bitmap b, int n) {
        int[] out = new int[n * n];
        float sx = b.getWidth() / (float) n, sy = b.getHeight() / (float) n;
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                int px = Math.min(b.getWidth() - 1, (int) ((x + 0.5f) * sx));
                int py = Math.min(b.getHeight() - 1, (int) ((y + 0.5f) * sy));
                out[y * n + x] = b.getPixel(px, py);
            }
        }
        return out;
    }

    private static boolean sameThumb(int[] a, int[] b) {
        int diff = 0;
        for (int i = 0; i < a.length; i++) {
            int ca = a[i], cb = b[i];
            int d = Math.abs(((ca >> 16) & 255) - ((cb >> 16) & 255))
                    + Math.abs(((ca >> 8) & 255) - ((cb >> 8) & 255))
                    + Math.abs((ca & 255) - (cb & 255));
            if (d > 26) diff++;
        }
        return diff <= 1;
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
        Bitmap bitmap;
        int errorCode;
        String error;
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
                HardwareBuffer hb = result.getHardwareBuffer();
                ColorSpace cs = result.getColorSpace();
                if (hb == null) {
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
                outcome.bitmap = decoded;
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
