package com.chesshint.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * Home screen. Compact top navigation bar (no app title clutter), permission status card,
 * primary START/STOP action, Clean Recording (1080p60 single-app MP4), TikTok Live (RTMP/RTMPS),
 * quick board tools, and live diagnostics.
 */
public class MainActivity extends Activity implements CleanMediaService.StateListener {

    private static final int REQ_NOTIF = 1002;

    private Prefs prefs;
    private TextView statusDot, statusText, statusSub, actionBtn, summary, diagText, problemText;
    private TextView recStatusText, recBtn, liveStatusText, liveBtn, keyToggleBtn;
    private EditText rtmpUrlInput, rtmpKeyInput;
    private boolean keyVisible;
    private LinearLayout problemCard;
    private boolean problemDismissed;
    private LinearLayout overlayRow, captureRow;
    private TextView captureSub;
    private boolean captureGranted;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable mediaTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            refreshMediaCards();
            if (CleanMediaService.isRecording() || CleanMediaService.isStreaming()) {
                uiHandler.postDelayed(this, 1000);
            }
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        super.onCreate(b);
        CrashGuard.install(this);
        prefs = new Prefs(this);
        try {
            setContentView(build());
        } catch (Throwable t) {
            CrashGuard.record(this, "home screen", t);
            TextView fallback = new TextView(this);
            fallback.setText("UI error — restart the app");
            setContentView(fallback);
        }
        askNotifications();
    }

    @Override
    protected void onResume() {
        super.onResume();
        starting = false;
        CleanMediaService.setStateListener(this);
        try { OverlayService.cleanStrays(this); } catch (Throwable ignored) { }
        captureGranted = ScreenCaptureService.isConnected();
        refresh();
        uiHandler.removeCallbacks(mediaTick);
        if (CleanMediaService.isRecording() || CleanMediaService.isStreaming()) {
            uiHandler.postDelayed(mediaTick, 1000);
        }
    }

    @Override
    protected void onPause() {
        CleanMediaService.setStateListener(null);
        uiHandler.removeCallbacks(mediaTick);
        saveRtmpInputsQuietly();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CleanMediaService.setStateListener(null);
        uiHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onMediaStateChanged() {
        if (isFinishing() || isDestroyed()) return;
        refreshMediaCards();
        uiHandler.removeCallbacks(mediaTick);
        if (CleanMediaService.isRecording() || CleanMediaService.isStreaming()) {
            uiHandler.postDelayed(mediaTick, 1000);
        }
    }

    // ------------------------------------------------------------------ UI

    private View build() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.BG);
        LinearLayout root = Ui.column(this);
        final int pad = Ui.dp(this, 14);
        final int baseTop = Ui.dp(this, 8);
        final int baseBot = Ui.dp(this, 24);
        root.setPadding(pad, baseTop, pad, baseBot);
        sv.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets sys = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            root.setPadding(pad + sys.left, baseTop + sys.top, pad + sys.right, baseBot + sys.bottom);
            return insets;
        });
        sv.addView(root);

        // ---- compact top navigation bar (no application name, zero wasted space)
        LinearLayout bar = Ui.row(this);
        TextView engineBadge = Ui.text(this, "\u265E  Stockfish 11  •  v2.2", 12f, Ui.TEXT_DIM, true);
        engineBadge.setBackground(Ui.round(Ui.CHIP, Ui.CARD_BORDER, this, 10));
        engineBadge.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        bar.addView(engineBadge);

        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView gear = Ui.text(this, "\u2699  Settings", 12.5f, Ui.TEXT, true);
        gear.setGravity(Gravity.CENTER);
        gear.setBackground(Ui.round(Ui.CHIP, Ui.CARD_BORDER, this, 10));
        gear.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        gear.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        bar.addView(gear);
        root.addView(bar, Ui.lpTop(this, 0, 2));

        // ---- status card
        LinearLayout card = Ui.card(this);
        LinearLayout head = Ui.row(this);
        statusDot = Ui.text(this, "\u25CF", 15f, Ui.DANGER, true);
        statusDot.setPadding(0, 0, Ui.dp(this, 8), 0);
        head.addView(statusDot);
        LinearLayout st = Ui.column(this);
        statusText = Ui.text(this, "Panel is stopped", 15f, Ui.TEXT, true);
        statusSub = Ui.text(this, "", 11.5f, Ui.TEXT_DIM, false);
        st.addView(statusText);
        st.addView(statusSub);
        head.addView(st, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(head);

        actionBtn = Ui.primaryButton(this, "START PANEL", Ui.ACCENT, 0xFF06210F, v -> onAction());
        card.addView(actionBtn, Ui.lpTop(this, 0, 14));

        card.addView(Ui.divider(this));
        overlayRow = permRow(card, "Display over other apps", "lets the panel float above your chess app", null);
        overlayRow.setOnClickListener(v -> openOverlaySettings());
        TextView[] capSubRef = new TextView[1];
        captureRow = permRow(card, "Accessibility screen reading",
                "offline screenshots — runs alongside screen recorders", capSubRef);
        captureSub = capSubRef[0];
        captureRow.setOnClickListener(v -> {
            if (!ScreenCaptureService.isConnected()) showAccessibilityDialog();
            else toast("Accessibility screen reading is active");
        });

        root.addView(card, Ui.lpTop(this, 0, 10));

        // ---- problem card (only visible when something went wrong)
        problemCard = Ui.card(this);
        problemCard.setBackground(Ui.round(0xFF2A1620, 0xFF6B2B33, this, 16));
        problemCard.addView(Ui.sectionTitle2(this, "PROBLEM", 0xFFFF8A99));
        problemText = Ui.text(this, "", 12.5f, 0xFFFFD5DA, false);
        problemText.setLineSpacing(Ui.dp(this, 3), 1f);
        problemCard.addView(problemText, Ui.lpTop(this, 0, 4));
        LinearLayout pr = Ui.row(this);
        pr.addView(Ui.primaryButton(this, "RETRY SCREEN READING", 0xFFFF5C6C, 0xFF2A0810, v -> retryScreenReading()),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        problemCard.addView(pr, Ui.lpTop(this, 0, 10));
        LinearLayout pr2 = Ui.row(this);
        pr2.addView(Ui.ghostButton(this, "Share log", v -> shareLog()), weightLeft());
        pr2.addView(Ui.ghostButton(this, "Dismiss", v -> {
            problemDismissed = true;
            refresh();
        }), weightRight());
        problemCard.addView(pr2, Ui.lpTop(this, 0, 8));
        problemCard.setVisibility(View.GONE);
        root.addView(problemCard, Ui.lpTop(this, 0, 12));

        // ---- clean screen recorder card (Android 14/15 single-app picker, 1080p60 MP4)
        LinearLayout recCard = Ui.card(this);
        recCard.addView(Ui.sectionTitle(this, "CLEAN RECORDING"));
        recStatusText = Ui.text(this,
                "Records ONLY the selected chess app (1080p • 60fps MP4) to Movies/ChessHintPanel — hides all overlay arrows & controls.",
                11.5f, Ui.TEXT_DIM, false);
        recStatusText.setLineSpacing(Ui.dp(this, 2), 1f);
        recCard.addView(recStatusText, Ui.lpTop(this, 0, 2));
        recBtn = Ui.primaryButton(this, "\u25CF  RECORD CLEAN VIDEO", Ui.ACCENT2, 0xFF06121F, v -> onRecordToggle());
        recCard.addView(recBtn, Ui.lpTop(this, 0, 10));
        root.addView(recCard, Ui.lpTop(this, 0, 12));

        // ---- TikTok Live (RTMP / RTMPS) card
        LinearLayout liveCard = Ui.card(this);
        liveCard.addView(Ui.sectionTitle(this, "TIKTOK LIVE (RTMP)"));
        liveCard.addView(Ui.text(this, "Streams the clean single-app chess feed (no overlays) to your RTMP/RTMPS server.",
                11.5f, Ui.TEXT_DIM, false), Ui.lpTop(this, 0, 2));

        liveCard.addView(Ui.text(this, "RTMP Server URL", 11.5f, Ui.TEXT_DIM, true), Ui.lpTop(this, 0, 10));
        rtmpUrlInput = makeInput("rtmps://push-rtmp-.../game/", false);
        rtmpUrlInput.setText(prefs.rtmpUrl());
        rtmpUrlInput.addTextChangedListener(new SimpleSaveWatcher(() -> prefs.setRtmpUrl(textOf(rtmpUrlInput))));
        liveCard.addView(rtmpUrlInput, Ui.lpTop(this, 0, 4));

        liveCard.addView(Ui.text(this, "Stream Key", 11.5f, Ui.TEXT_DIM, true), Ui.lpTop(this, 0, 8));
        LinearLayout keyRow = Ui.row(this);
        rtmpKeyInput = makeInput("stream-xxxx?...", true);
        rtmpKeyInput.setText(prefs.rtmpKey());
        rtmpKeyInput.addTextChangedListener(new SimpleSaveWatcher(() -> prefs.setRtmpKey(textOf(rtmpKeyInput))));
        keyRow.addView(rtmpKeyInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        keyToggleBtn = Ui.ghostButton(this, "Show", v -> toggleKeyVisibility());
        LinearLayout.LayoutParams ktp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ktp.leftMargin = Ui.dp(this, 6);
        keyRow.addView(keyToggleBtn, ktp);
        liveCard.addView(keyRow, Ui.lpTop(this, 0, 4));

        liveStatusText = Ui.text(this, "Offline — saved locally on device", 11.5f, Ui.TEXT_DIM, false);
        liveCard.addView(liveStatusText, Ui.lpTop(this, 0, 8));

        LinearLayout liveActions = Ui.row(this);
        liveBtn = Ui.primaryButton(this, "\u25CF  START TIKTOK LIVE", 0xFFFF2C55, 0xFFFFFFFF, v -> onLiveToggle());
        LinearLayout.LayoutParams lbp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lbp.rightMargin = Ui.dp(this, 6);
        liveActions.addView(liveBtn, lbp);
        liveActions.addView(Ui.ghostButton(this, "Save", v -> {
            saveRtmpInputsQuietly();
            String err = RtmpClient.validateConfig(prefs.rtmpUrl(), prefs.rtmpKey());
            toast(err.isEmpty() ? "TikTok Live settings saved" : err);
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        liveCard.addView(liveActions, Ui.lpTop(this, 0, 10));
        root.addView(liveCard, Ui.lpTop(this, 0, 12));

        // ---- shortcuts
        LinearLayout quick = Ui.card(this);
        quick.addView(Ui.sectionTitle(this, "SHORTCUTS"));
        LinearLayout r1 = Ui.row(this);
        r1.addView(Ui.ghostButton(this, "Fit board", v -> {
            OverlayService.requestCalibration();
            toast("Drag the yellow frame over the board");
        }), weightLeft());
        r1.addView(Ui.ghostButton(this, "Fix pieces", v -> {
            OverlayService.requestEditor();
            toast("Tap squares to correct the pieces");
        }), weightRight());
        root.addView(quick, Ui.lpTop(this, 0, 12));
        quick.addView(r1, Ui.lpTop(this, 0, 4));

        LinearLayout r2 = Ui.row(this);
        r2.addView(Ui.ghostButton(this, "New game", v -> {
            OverlayService.newGame();
            toast("Position reset to the standard start");
        }), weightLeft());
        r2.addView(Ui.ghostButton(this, "Show my move", v -> {
            OverlayService.requestHintNow();
            toast("Reading the board…");
        }), weightRight());
        quick.addView(r2, Ui.lpTop(this, 0, 8));

        // ---- current settings summary (tap = settings)
        LinearLayout sum = Ui.card(this);
        LinearLayout sumHead = Ui.row(this);
        sumHead.addView(Ui.sectionTitle(this, "CURRENT SETUP"));
        sum.addView(sumHead);
        summary = Ui.text(this, "", 12.5f, Ui.TEXT, false);
        summary.setLineSpacing(Ui.dp(this, 3), 1f);
        sum.addView(summary);
        sum.addView(Ui.text(this, "Tap to change →", 12f, Ui.ACCENT, true), Ui.lpTop(this, 0, 10));
        sum.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        root.addView(sum, Ui.lpTop(this, 0, 12));

        // ---- diagnostics
        LinearLayout diag = Ui.card(this);
        diag.addView(Ui.sectionTitle(this, "DIAGNOSTICS"));
        diagText = Ui.text(this, "", 11.5f, Ui.TEXT_DIM, false);
        diagText.setTypeface(android.graphics.Typeface.MONOSPACE);
        diagText.setTextIsSelectable(true);
        diag.addView(diagText, Ui.lpTop(this, 0, 4));
        LinearLayout dr = Ui.row(this);
        dr.addView(Ui.ghostButton(this, "Refresh", v -> refresh()), weightLeft());
        dr.addView(Ui.ghostButton(this, "Copy", v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null && diagText != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("chesshint", diagText.getText()));
                toast("Diagnostics copied");
            }
        }), weightRight());
        diag.addView(dr, Ui.lpTop(this, 0, 6));
        LinearLayout dr2 = Ui.row(this);
        dr2.addView(Ui.ghostButton(this, "Close floating icon", v -> {
            OverlayService.stopEverything(this);
            refresh();
            toast("Floating icons removed");
        }), weightLeft());
        dr2.addView(Ui.ghostButton(this, "Retry screen reading", v -> retryScreenReading()), weightRight());
        diag.addView(dr2, Ui.lpTop(this, 0, 8));
        LinearLayout dr3 = Ui.row(this);
        dr3.addView(Ui.ghostButton(this, "Clear log", v -> {
            CrashGuard.clear(this);
            refresh();
        }), weightLeft());
        dr3.addView(Ui.ghostButton(this, "Hide ♞ button", v -> {
            OverlayService.hideBubbleOnly();
            toast("Floating ♞ hidden");
        }), weightRight());
        diag.addView(dr3, Ui.lpTop(this, 0, 8));
        LinearLayout dr4 = Ui.row(this);
        dr4.addView(Ui.primaryButton(this, "TEST SCREEN READING", Ui.ACCENT2, 0xFF06121F, v -> {
            OverlayService.selfTest();
            toast("Testing one picture...");
            uiHandler.postDelayed(this::refresh, 1600);
        }), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        diag.addView(dr4, Ui.lpTop(this, 0, 8));
        root.addView(diag, Ui.lpTop(this, 0, 12));

        // ---- how to (short)
        LinearLayout how = Ui.card(this);
        how.addView(Ui.sectionTitle(this, "HOW TO USE"));
        how.addView(Ui.text(this, "1.  Allow \"Display over other apps\" and enable \"Chess Hint Panel Screen Reader\" in Accessibility settings.\n"
                + "2.  Press START PANEL — board reading runs via Accessibility so it never conflicts with recording or live streaming.\n"
                + "3.  For clean video or TikTok Live, tap RECORD CLEAN VIDEO or START TIKTOK LIVE, then choose \"A single app\" → your chess app.\n"
                + "4.  Tap the floating ♞ → SHOW MY MOVE (or keep AUTO: ON), or start/stop recording & live right from the ♞ menu.\n"
                + "5.  Tap the red ✕ on the ♞ bubble (or ✖ STOP & CLOSE inside the panel) to close it anytime.",
                12.5f, Ui.TEXT_DIM, false), Ui.lpTop(this, 0, 6));
        root.addView(how, Ui.lpTop(this, 0, 12));

        return sv;
    }

    private EditText makeInput(String hint, boolean password) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(0xFF5D7085);
        et.setTextColor(Ui.TEXT);
        et.setTextSize(12.5f);
        et.setSingleLine(true);
        et.setInputType(password
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI));
        et.setBackground(Ui.round(0xFF0E1721, Ui.CARD_BORDER, this, 10));
        et.setPadding(Ui.dp(this, 10), Ui.dp(this, 9), Ui.dp(this, 10), Ui.dp(this, 9));
        return et;
    }

    private void toggleKeyVisibility() {
        if (rtmpKeyInput == null || keyToggleBtn == null) return;
        keyVisible = !keyVisible;
        int sel = rtmpKeyInput.getSelectionEnd();
        rtmpKeyInput.setInputType(keyVisible
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        if (sel >= 0) rtmpKeyInput.setSelection(Math.min(sel, rtmpKeyInput.length()));
        keyToggleBtn.setText(keyVisible ? "Hide" : "Show");
    }

    private void saveRtmpInputsQuietly() {
        if (rtmpUrlInput != null) prefs.setRtmpUrl(textOf(rtmpUrlInput));
        if (rtmpKeyInput != null) prefs.setRtmpKey(textOf(rtmpKeyInput));
    }

    private static String textOf(EditText et) {
        return et == null || et.getText() == null ? "" : et.getText().toString().trim();
    }

    private LinearLayout.LayoutParams weightLeft() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.rightMargin = Ui.dp(this, 5);
        return p;
    }

    private LinearLayout.LayoutParams weightRight() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.leftMargin = Ui.dp(this, 5);
        return p;
    }

    private LinearLayout permRow(LinearLayout parent, String title, String sub, TextView[] subOut) {
        LinearLayout r = Ui.row(this);
        r.setPadding(Ui.dp(this, 2), Ui.dp(this, 9), Ui.dp(this, 2), Ui.dp(this, 9));
        TextView mark = Ui.text(this, "\u2716", 15f, Ui.DANGER, true);
        mark.setPadding(0, 0, Ui.dp(this, 10), 0);
        LinearLayout texts = Ui.column(this);
        texts.addView(Ui.text(this, title, 13.5f, Ui.TEXT, false));
        TextView subView = Ui.text(this, sub, 11f, Ui.TEXT_DIM, false);
        texts.addView(subView);
        if (subOut != null && subOut.length > 0) subOut[0] = subView;
        r.addView(mark);
        r.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView arrow = Ui.text(this, "\u203A", 20f, Ui.TEXT_DIM, false);
        r.addView(arrow);
        parent.addView(r);
        r.setTag(mark);
        return r;
    }

    // ------------------------------------------------------------------ logic

    private boolean starting;

    private void onAction() {
        if (starting || OverlayService.isStarting()) { toast("Already starting..."); return; }
        if (OverlayService.isRunning()) {
            OverlayService.stopEverything(this);
            refresh();
            toast("Panel stopped — floating ♞ removed");
            return;
        }
        startPanel();
    }

    private void onRecordToggle() {
        if (CleanMediaService.isRecording()) {
            CleanMediaService.stop(this);
            refreshMediaCards();
            return;
        }
        if (CleanMediaService.isStreaming()) {
            toast("Stop TikTok Live before starting a recording");
            return;
        }
        MediaConsentActivity.launch(this, CleanMediaService.MODE_RECORD);
    }

    private void onLiveToggle() {
        saveRtmpInputsQuietly();
        if (CleanMediaService.isStreaming()) {
            CleanMediaService.stop(this);
            refreshMediaCards();
            return;
        }
        if (CleanMediaService.isRecording()) {
            toast("Stop recording before starting TikTok Live");
            return;
        }
        String err = RtmpClient.validateConfig(prefs.rtmpUrl(), prefs.rtmpKey());
        if (!err.isEmpty()) {
            toast(err);
            return;
        }
        MediaConsentActivity.launch(this, CleanMediaService.MODE_LIVE);
    }

    private void retryScreenReading() {
        if (starting || OverlayService.isStarting()) { toast("Already starting..."); return; }
        problemDismissed = false;
        if (!Settings.canDrawOverlays(this)) {
            toast("First allow \"Display over other apps\"");
            openOverlaySettings();
            return;
        }
        if (!ScreenCaptureService.isConnected()) {
            showAccessibilityDialog();
            return;
        }
        if (OverlayService.isRunning()) {
            OverlayService.retryCapture();
            toast("Retrying screen reading…");
            uiHandler.postDelayed(this::refresh, 600);
            uiHandler.postDelayed(this::refresh, 1600);
        } else {
            startPanel();
        }
    }

    private void startPanel() {
        if (!Settings.canDrawOverlays(this)) {
            toast("First allow \"Display over other apps\"");
            openOverlaySettings();
            return;
        }
        if (!ScreenCaptureService.isConnected()) {
            showAccessibilityDialog();
            return;
        }
        problemDismissed = false;
        CrashGuard.clearLastProblem();
        CrashGuard.step(this, "startPanel via AccessibilityService");
        starting = true;
        OverlayService.markStarting();
        Intent i = new Intent(this, OverlayService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
            else startService(i);
            captureGranted = true;
            toast("Starting panel…");
        } catch (Throwable t) {
            try {
                startService(i);
                captureGranted = true;
                toast("Starting panel…");
            } catch (Throwable t2) {
                OverlayService.clearStarting();
                CrashGuard.record(this, "startForegroundService", t2);
                toast("Could not start the panel: " + t2.getMessage());
            }
        }
        starting = false;
        uiHandler.postDelayed(this::refresh, 500);
        uiHandler.postDelayed(this::refresh, 1600);
    }

    private void showAccessibilityDialog() {
        if (isFinishing() || isDestroyed()) return;
        String msg = "Enable \"Chess Hint Panel Screen Reader\" in Accessibility settings so the app can take "
                + "offline screenshots of the chess board.\n\n"
                + "Unlike MediaProjection, this works alongside screen recorders and TikTok Live on Android 15 "
                + "without stopping either app. No UI events or text are read, and nothing leaves your device."
                + (Build.VERSION.SDK_INT >= 33
                    ? "\n\nTip (Android 13+): if the switch is grayed out as a restricted setting, tap App info → ⋮ → Allow restricted settings first."
                    : "");
        try {
            new AlertDialog.Builder(this)
                    .setTitle("Enable Accessibility Screen Reading")
                    .setMessage(msg)
                    .setPositiveButton("Open Accessibility", (d, w) -> openAccessibilitySettings())
                    .setNeutralButton("App info", (d, w) -> openAppInfo())
                    .setNegativeButton("Cancel", null)
                    .show();
        } catch (Throwable ignored) { }
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Throwable t) {
            toast("Open Settings → Accessibility → Chess Hint Panel Screen Reader");
        }
    }

    private void openAppInfo() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            toast("Open Settings → Apps → Chess Hint Panel");
        }
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Throwable t2) {
                toast("Open Settings → Apps → Display over other apps");
            }
        }
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF); } catch (Throwable ignored) { }
        }
    }

    private void refreshMediaCards() {
        if (recBtn == null || liveBtn == null || recStatusText == null || liveStatusText == null) return;
        boolean rec = CleanMediaService.isRecording();
        boolean live = CleanMediaService.isStreaming();
        boolean conn = CleanMediaService.isConnecting();
        String err = CleanMediaService.lastError();
        int errMode = CleanMediaService.lastErrorMode();

        if (rec) {
            recBtn.setText("\u25A0  STOP RECORDING  (" + formatElapsed(CleanMediaService.elapsedMs()) + ")");
            recBtn.setBackground(Ui.round(0xFF2A1620, 0, this, 14));
            recBtn.setTextColor(0xFFFF7B8A);
            recStatusText.setText(CleanMediaService.statusText());
            recStatusText.setTextColor(Ui.ACCENT);
        } else {
            recBtn.setText("\u25CF  RECORD CLEAN VIDEO");
            recBtn.setBackground(Ui.round(Ui.ACCENT2, 0, this, 14));
            recBtn.setTextColor(0xFF06121F);
            if (!err.isEmpty() && errMode == CleanMediaService.MODE_RECORD) {
                recStatusText.setText(err);
                recStatusText.setTextColor(0xFFFF8A99);
            } else {
                recStatusText.setText(
                        "Records ONLY the selected chess app (1080p • 60fps MP4) to Movies/ChessHintPanel — hides all overlay arrows & controls.");
                recStatusText.setTextColor(Ui.TEXT_DIM);
            }
        }

        if (live) {
            liveBtn.setText(conn
                    ? "CANCEL CONNECTING…"
                    : "\u25A0  STOP TIKTOK LIVE  (" + formatElapsed(CleanMediaService.elapsedMs()) + ")");
            liveBtn.setBackground(Ui.round(0xFF2A1620, 0, this, 14));
            liveBtn.setTextColor(0xFFFF7B8A);
            liveStatusText.setText(CleanMediaService.statusText());
            liveStatusText.setTextColor(conn ? 0xFFFFD400 : Ui.ACCENT);
        } else {
            liveBtn.setText("\u25CF  START TIKTOK LIVE");
            liveBtn.setBackground(Ui.round(0xFFFF2C55, 0, this, 14));
            liveBtn.setTextColor(0xFFFFFFFF);
            if (!err.isEmpty() && errMode == CleanMediaService.MODE_LIVE) {
                liveStatusText.setText(err);
                liveStatusText.setTextColor(0xFFFF8A99);
            } else {
                liveStatusText.setText(prefs.rtmpUrl().isEmpty() || prefs.rtmpKey().isEmpty()
                        ? "Offline — enter Server URL & Stream Key above"
                        : "Ready — settings saved locally on device");
                liveStatusText.setTextColor(Ui.TEXT_DIM);
            }
        }
    }

    private static String formatElapsed(long ms) {
        long sec = ms / 1000L;
        long h = sec / 3600L;
        long m = (sec % 3600L) / 60L;
        long s = sec % 60L;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    private void refresh() {
        if (overlayRow == null || captureRow == null) return;
        boolean overlay = Settings.canDrawOverlays(this);
        boolean isStarting = OverlayService.isStarting();
        boolean running = OverlayService.isRunning();
        boolean a11yConnected = ScreenCaptureService.isConnected();
        boolean a11yEnabled = ScreenCaptureService.isEnabledInSettings(this);
        captureGranted = a11yConnected;

        TextView om = (TextView) overlayRow.getTag();
        if (om != null) {
            om.setText(overlay ? "\u2714" : "\u2716");
            om.setTextColor(overlay ? Ui.ACCENT : Ui.DANGER);
        }
        TextView cm = (TextView) captureRow.getTag();
        if (cm != null) {
            cm.setText(a11yConnected ? "\u2714" : "\u2716");
            cm.setTextColor(a11yConnected ? Ui.ACCENT : Ui.DANGER);
        }
        if (captureSub != null) {
            captureSub.setText(a11yConnected
                    ? "active — offline screenshots alongside screen recorders"
                    : (a11yEnabled
                        ? "enabled in settings — waiting for service to connect"
                        : "offline screenshots — runs alongside screen recorders"));
        }

        if (statusDot != null) statusDot.setTextColor((running || isStarting) ? Ui.ACCENT : Ui.DANGER);
        if (statusText != null) statusText.setText(running ? "Panel is running" : (isStarting ? "Starting panel…" : "Panel is stopped"));
        int frames = OverlayService.framesSeen();
        if (statusSub != null) {
            statusSub.setText(running
                    ? (OverlayService.hasCapture()
                        ? (frames > 0 ? ("screen reading OK (" + frames + " pictures) — tap the ♞ bubble")
                                      : "waiting for the first picture…")
                        : (a11yConnected ? "waiting for screen reading…" : "enable Accessibility screen reading"))
                    : (isStarting ? "starting screen reading…" : "allow both permissions, then press START PANEL"));
        }
        if (actionBtn != null) {
            actionBtn.setText((running || isStarting) ? "STOP PANEL" : "START PANEL");
            actionBtn.setBackground(Ui.round((running || isStarting) ? 0xFF2A1620 : Ui.ACCENT, 0, this, 14));
            actionBtn.setTextColor((running || isStarting) ? 0xFFFF7B8A : 0xFF06210F);
        }

        refreshMediaCards();

        if (diagText != null) {
            String info = "accessibility: "
                    + (a11yConnected ? "connected" : (a11yEnabled ? "enabled (binding…)" : "not enabled"))
                    + "\n" + OverlayService.diagnostics();
            diagText.setText(info);
        }

        String problem = OverlayService.lastProblem();
        if ((problem == null || problem.isEmpty()) && !running && !isStarting) {
            problem = CrashGuard.lastProblemSummary();
        }
        boolean show = problem != null && !problem.isEmpty() && !problemDismissed;
        if (problemCard != null) problemCard.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show && problemText != null) problemText.setText(problem);

        if (summary != null) {
            String styleName = new String[]{"Arrow + rings", "Arrow only", "Rings only", "Squares"}[Math.min(3, prefs.markerStyle())];
            String strength = prefs.elo() <= 0 ? "MAX (3400+)" : prefs.elo() + " elo";
            String fen = OverlayService.currentFen();
            summary.setText("Marks: " + styleName + "  •  " + Markers.PALETTE_NAME[prefs.palette()] + "\n"
                    + "Strength: " + strength + "  •  " + String.format(Locale.US, "%.1fs", prefs.movetime() / 1000f) + " per hint\n"
                    + "Me: " + (prefs.whiteBottom() ? "white at the bottom" : "black at the bottom")
                    + "  •  Auto: " + (prefs.auto() ? "on" : "off") + "\n"
                    + (fen == null ? "Position: not tracked yet" : "Position: " + fen));
        }
    }

    private void shareLog() {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("v2.2\n");
            sb.append("android ").append(android.os.Build.VERSION.RELEASE)
              .append(" (api ").append(android.os.Build.VERSION.SDK_INT).append(")\n");
            sb.append(android.os.Build.MANUFACTURER).append(' ').append(android.os.Build.MODEL).append("\n\n");
            String p = OverlayService.lastProblem();
            if (p != null && !p.isEmpty()) sb.append("problem: ").append(p).append("\n\n");
            sb.append("accessibility: ")
              .append(ScreenCaptureService.isConnected() ? "connected" : "not connected").append("\n");
            sb.append(OverlayService.diagnostics()).append("\n\n");
            String log = CrashGuard.lastCrash(this);
            if (log != null && !log.isEmpty()) sb.append("log:\n").append(log);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, "Diagnostic log");
            i.putExtra(Intent.EXTRA_TEXT, sb.toString());
            startActivity(Intent.createChooser(i, "Share log"));
        } catch (Throwable t) {
            toast("Could not open the share sheet");
        }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private static final class SimpleSaveWatcher implements TextWatcher {
        private final Runnable onSave;
        SimpleSaveWatcher(Runnable onSave) { this.onSave = onSave; }
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
        @Override public void afterTextChanged(Editable s) {
            try { onSave.run(); } catch (Throwable ignored) { }
        }
    }
}

