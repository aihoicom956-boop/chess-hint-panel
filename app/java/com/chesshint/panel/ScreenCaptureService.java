package com.chesshint.panel;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;

import java.util.concurrent.Executor;

/**
 * Minimal AccessibilityService used solely for AccessibilityService.takeScreenshot() (Android 11+).
 *
 * Unlike MediaProjection, takeScreenshot() does not acquire an exclusive screen-capture session
 * and therefore runs alongside screen recorders (such as XRecorder) and clean single-app recording
 * or TikTok Live streaming on Android 15 without conflict.
 * No UI events, window contents, or keystrokes are read or stored.
 */
public class ScreenCaptureService extends AccessibilityService {

    private static volatile ScreenCaptureService INSTANCE;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        CrashGuard.install(this);
        CrashGuard.step(this, "ScreenCaptureService.onServiceConnected");
        OverlayService.onAccessibilityConnected();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Intentionally unused: this service only performs on-demand screenshots.
    }

    @Override
    public void onInterrupt() {
        // Intentionally unused.
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (INSTANCE == this) {
            INSTANCE = null;
            CrashGuard.step(this, "ScreenCaptureService.onUnbind");
            OverlayService.onAccessibilityDisconnected();
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (INSTANCE == this) {
            INSTANCE = null;
            CrashGuard.step(this, "ScreenCaptureService.onDestroy");
            OverlayService.onAccessibilityDisconnected();
        }
        super.onDestroy();
    }

    public static ScreenCaptureService instance() {
        return INSTANCE;
    }

    public static boolean isConnected() {
        return INSTANCE != null;
    }

    /** Returns true if this service is toggled ON in Android Accessibility Settings (even if still binding). */
    public static boolean isEnabledInSettings(Context ctx) {
        if (ctx == null) return false;
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabled)) return false;
            ComponentName cn = new ComponentName(ctx.getPackageName(), ScreenCaptureService.class.getName());
            String flatFull = cn.flattenToString();
            String flatShort = cn.flattenToShortString();
            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(enabled);
            while (splitter.hasNext()) {
                String entry = splitter.next();
                if (entry.equalsIgnoreCase(flatFull) || entry.equalsIgnoreCase(flatShort)) {
                    return true;
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** Takes a screenshot of the default display on Android 11+ (API 30+) with full null/exception safety. */
    public void captureScreen(Executor executor, TakeScreenshotCallback callback) {
        if (callback == null) return;
        if (executor == null || Build.VERSION.SDK_INT < 30) {
            try { callback.onFailure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR); } catch (Throwable ignored) { }
            return;
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback);
        } catch (Throwable t) {
            CrashGuard.record(this, "takeScreenshot", t);
            try { callback.onFailure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR); } catch (Throwable ignored) { }
        }
    }
}
