package com.chesshint.panel;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Stockfish, compiled into libstockfish.so and loaded with System.loadLibrary().
 * The native side runs the official UCI loop on its own thread and forwards every
 * output line to onEngineLine(); we push commands in with nativeWrite().
 *
 * This class has no Android dependencies on purpose, so the identical code can be
 * tested on a PC (see the host build used while developing).
 *
 * Threading & ANR safety:
 *  - bestMove() synchronizes on `searchLock`, NEVER on `this`, so stop() can be called
 *    safely from the main UI thread during shutdown without blocking for 5-13s.
 *  - If a previous search was still thinking, bestMove() stops it and drains its stale
 *    bestmove before submitting the new position so hints never belong to the prior turn.
 */
public class UciEngine {

    private static UciEngine INSTANCE;
    private static boolean libOk;
    private static String libError = "";

    public static synchronized UciEngine getInstance() {
        if (INSTANCE == null) INSTANCE = new UciEngine();
        return INSTANCE;
    }

    private native void nativeInit();
    private native void nativeWrite(String cmd);

    private final Object searchLock = new Object();
    private final Object startLock = new Object();
    private final ArrayBlockingQueue<String> raw = new ArrayBlockingQueue<>(4096);
    private final ArrayBlockingQueue<String> best = new ArrayBlockingQueue<>(8);
    private final ArrayBlockingQueue<String> hand = new ArrayBlockingQueue<>(8);
    private final ArrayBlockingQueue<String> echo = new ArrayBlockingQueue<>(512);

    private Thread pump;
    private volatile boolean alive;
    private volatile boolean thinking;

    public volatile int depth;
    public volatile int scoreCp;
    public volatile int mateIn;
    public volatile String lastName = "";

    public static synchronized boolean loadLibrary() {
        if (libOk) return true;
        try {
            System.loadLibrary("stockfish");
            libOk = true;
        } catch (Throwable t) {
            libOk = false;
            libError = String.valueOf(t.getMessage());
        }
        return libOk;
    }

    public static String libraryError() { return libError; }

    /** called from the engine thread inside libstockfish.so */
    public void onEngineLine(String line) {
        if (line == null) return;
        if (!raw.offer(line)) {          // never block the engine thread
            raw.poll();
            raw.offer(line);
        }
    }

    public boolean isAlive() { return alive; }

    /** test helpers: raw engine console access */
    public void clearRaw() { raw.clear(); echo.clear(); }
    public String pollRaw(long ms) throws InterruptedException { return echo.poll(ms, TimeUnit.MILLISECONDS); }
    public boolean isThinking() { return thinking; }

    public static final int MAX_MOVETIME_MS = 1500;
    public static final int MAX_THREADS = 8;
    public static final int MAX_HASH_MB = 128;

    private int hashMb = 64;
    private int threadsWanted = 0;

    public static int clampMoveTime(int moveTimeMs) {
        return Math.max(100, Math.min(MAX_MOVETIME_MS, moveTimeMs));
    }

    /** memory / thread budget, decided once at start-up by Tune */
    public void setBudget(int hashMb, int threads) {
        this.hashMb = Math.max(8, Math.min(MAX_HASH_MB, hashMb));
        this.threadsWanted = Math.max(0, Math.min(MAX_THREADS, threads));
    }

    public int hashMb() { return hashMb; }
    public int threadsWanted() { return threadsWanted; }

    public boolean start() {
        synchronized (startLock) {
            if (alive) return true;
            if (!loadLibrary()) return false;
            raw.clear();
            best.clear();
            hand.clear();
            echo.clear();
            try {
                nativeInit();
            } catch (Throwable t) {
                libError = String.valueOf(t.getMessage());
                return false;
            }
            alive = true;
            if (pump == null || !pump.isAlive()) {
                pump = new Thread(this::pumpLoop, "uci-pump");
                pump.setDaemon(true);
                pump.start();
            }
            try {
                hand.clear();
                nativeWrite("uci");
                String l = hand.poll(5000, TimeUnit.MILLISECONDS);
                if (l == null) { alive = false; return false; }
                int threads = threadsWanted > 0 ? Math.min(MAX_THREADS, threadsWanted)
                        : Math.max(1, Math.min(MAX_THREADS, Runtime.getRuntime().availableProcessors()));
                nativeWrite("setoption name Threads value " + threads);
                nativeWrite("setoption name Hash value " + hashMb);
                nativeWrite("setoption name UCI_LimitStrength value false");
                nativeWrite("setoption name Skill Level value 20");
                nativeWrite("setoption name Ponder value false");
                nativeWrite("isready");
                hand.poll(5000, TimeUnit.MILLISECONDS);
                return true;
            } catch (Throwable t) {
                alive = false;
                return false;
            }
        }
    }

    private void pumpLoop() {
        try {
            while (alive) {
                String line = raw.poll(300, TimeUnit.MILLISECONDS);
                if (line == null) continue;
                if (!echo.offer(line)) { echo.poll(); echo.offer(line); }
                if (line.startsWith("bestmove")) {
                    thinking = false;
                    if (!best.offer(line)) {
                        best.poll();
                        best.offer(line);
                    }
                } else if (line.equals("uciok") || line.equals("readyok")) {
                    if (!hand.offer(line)) {
                        hand.poll();
                        hand.offer(line);
                    }
                } else if (line.startsWith("info") && line.contains(" depth ")) {
                    parseInfo(line);
                }
            }
        } catch (Throwable ignored) { }
    }

    private void parseInfo(String line) {
        try {
            String[] t = line.split("\\s+");
            for (int i = 0; i < t.length - 1; i++) {
                if (t[i].equals("depth")) depth = parseInt(t[i + 1], depth);
                else if (t[i].equals("cp")) { scoreCp = parseInt(t[i + 1], scoreCp); mateIn = 0; }
                else if (t[i].equals("mate")) mateIn = parseInt(t[i + 1], 0);
                else if (t[i].equals("pv") && i + 1 < t.length) lastName = t[i + 1];
            }
        } catch (Throwable ignored) { }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    public void send(String cmd) {
        if (!alive || cmd == null) return;
        try { nativeWrite(cmd); } catch (Throwable ignored) { }
    }

    /**
     * Searches the position with Stockfish locked at uncapped MAX strength (3400+ ELO,
     * UCI_LimitStrength=false, Skill Level=20). {@code elo} is ignored; {@code moveTimeMs}
     * is clamped to 100..1500ms.
     */
    public String bestMove(String fen, int moveTimeMs, int elo) {
        if (!alive || fen == null || fen.trim().isEmpty()) return null;
        int clampedMs = clampMoveTime(moveTimeMs);
        synchronized (searchLock) {
            if (!alive) return null;
            try {
                if (thinking) {
                    send("stop");
                    // Wait for the interrupted search's bestmove so it cannot poison the next search.
                    best.poll(1500, TimeUnit.MILLISECONDS);
                    thinking = false;
                }
                hand.clear();
                send("isready");
                hand.poll(2500, TimeUnit.MILLISECONDS);
                best.clear();
                send("setoption name UCI_LimitStrength value false");
                send("setoption name Skill Level value 20");
                send("position fen " + fen.trim());
                depth = 0; scoreCp = 0; mateIn = 0;
                thinking = true;
                send("go movetime " + clampedMs);
                String line = best.poll(clampedMs + 8000L, TimeUnit.MILLISECONDS);
                if (line == null) {
                    send("stop");
                }
                thinking = false;
                return line;
            } catch (Throwable t) {
                send("stop");
                thinking = false;
                return null;
            }
        }
    }

    public static String moveOf(String bestLine) {
        if (bestLine == null) return null;
        String[] t = bestLine.trim().split("\\s+");
        if (t.length >= 2 && t[0].equals("bestmove")) {
            if (t[1].equals("(none)")) return null;
            return t[1];
        }
        return null;
    }

    /** Non-blocking stop safe to invoke on the main UI thread while a search is running. */
    public void stop() {
        if (alive) {
            try { nativeWrite("stop"); } catch (Throwable ignored) { }
        }
    }
}
