package com.chesshint.panel;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Translucent helper activity that launches the Android 14/15 single-app MediaProjection picker
 * ("A single app") directly over the user's chess app—so tapping Record Clean Video or TikTok Live
 * from either MainActivity or the floating ♞ menu works without disrupting gameplay.
 */
public class MediaConsentActivity extends Activity {

    public static final String EXTRA_MODE = "mode";
    private static final int REQ_MEDIA_PROJECTION = 2001;

    private int mode = CleanMediaService.MODE_RECORD;

    public static void launch(Context ctx, int mode) {
        if (ctx == null) return;
        if (CleanMediaService.isActive()) {
            Toast.makeText(ctx.getApplicationContext(),
                    CleanMediaService.isStreaming()
                            ? "TikTok Live is already running"
                            : "Clean recording is already running",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent i = new Intent(ctx, MediaConsentActivity.class);
            i.putExtra(EXTRA_MODE, mode);
            if (!(ctx instanceof Activity)) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            ctx.startActivity(i);
        } catch (Throwable t) {
            CrashGuard.record(ctx, "MediaConsentActivity.launch", t);
            Toast.makeText(ctx.getApplicationContext(),
                    "Could not open app picker: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        CrashGuard.install(this);

        if (CleanMediaService.isActive()) {
            finish();
            return;
        }

        mode = getIntent() != null
                ? getIntent().getIntExtra(EXTRA_MODE, CleanMediaService.MODE_RECORD)
                : CleanMediaService.MODE_RECORD;

        // If TikTok Live is requested, validate RTMP config before prompting for capture permission.
        if (mode == CleanMediaService.MODE_LIVE) {
            Prefs prefs = new Prefs(this);
            String err = RtmpClient.validateConfig(prefs.rtmpUrl(), prefs.rtmpKey());
            if (!err.isEmpty()) {
                Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        }

        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "Screen capture is unavailable on this device", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        if (Build.VERSION.SDK_INT >= 34) {
            Toast.makeText(this, "Choose \"A single app\" and pick your chess app to hide overlays",
                    Toast.LENGTH_LONG).show();
        }

        try {
            Intent capIntent = (Build.VERSION.SDK_INT >= 34)
                    ? mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
                    : mpm.createScreenCaptureIntent();
            startActivityForResult(capIntent, REQ_MEDIA_PROJECTION);
        } catch (Throwable t) {
            CrashGuard.record(this, "MediaConsentActivity", t);
            Toast.makeText(this, "Could not open app picker: " + t.getMessage(), Toast.LENGTH_SHORT).show();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == RESULT_OK && data != null) {
            try {
                CleanMediaService.startWithProjection(this, mode, resultCode, data);
            } catch (Throwable t) {
                CrashGuard.record(this, "MediaConsentActivity startWithProjection", t);
                Toast.makeText(this, "Could not start clean capture: " + t.getMessage(), Toast.LENGTH_SHORT).show();
            }
        } else {
            Toast.makeText(this,
                    mode == CleanMediaService.MODE_LIVE ? "TikTok Live cancelled" : "Clean recording cancelled",
                    Toast.LENGTH_SHORT).show();
        }
        finish();
        overridePendingTransition(0, 0);
    }
}
