package com.chesshint.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;

/** All user settings and the board calibration. */
public class Prefs {
    private static final String NAME = "chesshint";
    private final SharedPreferences sp;

    public Prefs(Context c) {
        Context app = c.getApplicationContext();
        sp = (app != null ? app : c).getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public SharedPreferences raw() { return sp; }

    // ------------------------------------------------------------- calibration

    public Rect boardRect() {
        int x = sp.getInt("bx_v4", Integer.MIN_VALUE);
        if (x == Integer.MIN_VALUE) return null;
        int y = sp.getInt("by_v4", 0), s = sp.getInt("bs_v4", 0);
        if (s < 64) return null;
        return new Rect(x, y, x + s, y + s);
    }

    public void setBoardRect(Rect r) {
        if (r == null) { clearBoardRect(); return; }
        sp.edit().putInt("bx_v4", r.left).putInt("by_v4", r.top).putInt("bs_v4", r.width()).apply();
    }

    public boolean hasRect() { return boardRect() != null; }

    public void clearBoardRect() { sp.edit().remove("bx_v4").remove("by_v4").remove("bs_v4").apply(); }

    // ------------------------------------------------------------- game

    /** true -> the player's colour (and the "you" side) is at the bottom = white */
    public boolean whiteBottom() { return sp.getBoolean("wbottom", true); }
    public void setWhiteBottom(boolean b) { sp.edit().putBoolean("wbottom", b).apply(); }

    public boolean auto() { return sp.getBoolean("auto_v3", true); }
    public void setAuto(boolean b) { sp.edit().putBoolean("auto_v3", b).apply(); }

    public static final int ELO_MAX = -1;
    public static final int MIN_MOVETIME_MS = 100;
    public static final int MAX_MOVETIME_MS = 1500;
    public static final int DEFAULT_MOVETIME_MS = 250;

    public static int clampMovetime(int ms) {
        return Math.max(MIN_MOVETIME_MS, Math.min(MAX_MOVETIME_MS, ms));
    }

    public static String formatMovetime(int ms) {
        int clamped = clampMovetime(ms);
        if (clamped % 100 == 0) {
            return String.format(java.util.Locale.US, "%.1fs", clamped / 1000f);
        }
        return String.format(java.util.Locale.US, "%.2fs", clamped / 1000f);
    }

    /** Locked to uncapped MAX strength (3400+ ELO, UCI_LimitStrength=false, Skill Level=20). */
    public int elo() { return ELO_MAX; }
    public void setElo(int e) { sp.edit().putBoolean("elo_set", true).putInt("elo", ELO_MAX).apply(); }

    /** Thinking time per hint in ms, clamped to 100..1500ms (default 250ms). */
    public int movetime() { return clampMovetime(sp.getInt("mt_v3", DEFAULT_MOVETIME_MS)); }
    public void setMovetime(int ms) { sp.edit().putInt("mt_v3", clampMovetime(ms)).apply(); }

    // ------------------------------------------------------------- appearance

    /** 0 both, 1 arrow only, 2 rings only, 3 filled squares */
    public int markerStyle() { return sp.getInt("style_v2", Markers.STYLE_ARROW); }
    public void setMarkerStyle(int s) { sp.edit().putInt("style_v2", s).apply(); }

    public int palette() { return sp.getInt("pal_v2", 0); }
    public void setPalette(int p) { sp.edit().putInt("pal_v2", p).apply(); }

    /** 0 = small, 1 = normal, 2 = large */
    public int markerSize() { return sp.getInt("msize", 1); }
    public void setMarkerSize(int s) { sp.edit().putInt("msize", s).apply(); }
    public float markerScale() { return markerSize() == 0 ? 0.82f : (markerSize() == 2 ? 1.22f : 1f); }

    public boolean showLabel() { return sp.getBoolean("label_v2", false); }
    public void setShowLabel(boolean b) { sp.edit().putBoolean("label_v2", b).apply(); }

    public boolean showInfo() { return sp.getBoolean("info_v2", false); }
    public void setShowInfo(boolean b) { sp.edit().putBoolean("info_v2", b).apply(); }

    public boolean showSideLabels() { return sp.getBoolean("sides_v2", false); }
    public void setShowSideLabels(boolean b) { sp.edit().putBoolean("sides_v2", b).apply(); }

    public boolean showFrame() { return sp.getBoolean("frame", false); }
    public void setShowFrame(boolean b) { sp.edit().putBoolean("frame", b).apply(); }

    /** the small status chip near the bottom of the screen */
    public boolean showChip() { return sp.getBoolean("chip_v2", true); }
    public void setShowChip(boolean b) { sp.edit().putBoolean("chip_v2", b).apply(); }

    public boolean vibrations() { return sp.getBoolean("vib", false); }
    public void setVibrations(boolean b) { sp.edit().putBoolean("vib", b).apply(); }

    // ------------------------------------------------------------- layout

    public int bubbleX() { return sp.getInt("bubx", -1); }
    public int bubbleY() { return sp.getInt("buby", -1); }
    public void setBubble(int x, int y) { sp.edit().putInt("bubx", x).putInt("buby", y).apply(); }

    public int bubbleSize() { return sp.getInt("bsize", 1); }
    public void setBubbleSize(int s) { sp.edit().putInt("bsize", s).apply(); }
    public float bubbleScale() { return bubbleSize() == 0 ? 0.85f : (bubbleSize() == 2 ? 1.2f : 1f); }

    // ------------------------------------------------------------- TikTok Live (RTMP/RTMPS)

    public String rtmpUrl() { return sp.getString("rtmp_url", "").trim(); }
    public void setRtmpUrl(String url) { sp.edit().putString("rtmp_url", url == null ? "" : url.trim()).apply(); }

    public String rtmpKey() { return sp.getString("rtmp_key", "").trim(); }
    public void setRtmpKey(String key) { sp.edit().putString("rtmp_key", key == null ? "" : key.trim()).apply(); }
}
