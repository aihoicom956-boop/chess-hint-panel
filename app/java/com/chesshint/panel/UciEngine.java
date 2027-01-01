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
    private final Object cacheLock = new Object();
    private final ArrayBlockingQueue<String> raw = new ArrayBlockingQueue<>(4096);
    private final ArrayBlockingQueue<String> best = new ArrayBlockingQueue<>(8);
    private final ArrayBlockingQueue<String> hand = new ArrayBlockingQueue<>(8);
    private final ArrayBlockingQueue<String> echo = new ArrayBlockingQueue<>(512);

    private Thread pump;
    private volatile boolean alive;
    private volatile boolean thinking;
    private volatile boolean pondering;
    private volatile boolean ponderStopping;
    private volatile String ponderFen;
    private volatile long ponderStartedNanos;
    private volatile int ponderHits;

    private String cachedFenKey;
    private String cachedBestLine;
    private int cachedDepth;
    private int cachedScoreCp;
    private int cachedMateIn;
    private String cachedPonderMove = "";

    public volatile int depth;
    public volatile int scoreCp;
    public volatile int mateIn;
    public volatile String lastName = "";
    public volatile String lastPonderMove = "";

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
    public boolean isPondering() { return pondering; }
    public int ponderHits() { return ponderHits; }

    public static final int MIN_MOVETIME_MS = 100;
    public static final int MAX_MOVETIME_MS = 1500;
    public static final int MAX_THREADS = 8;
    public static final int MAX_HASH_MB = 128;

    private int hashMb = 64;
    private int threadsWanted = 0;

    public static int clampMoveTime(int moveTimeMs) {
        return Math.max(MIN_MOVETIME_MS, Math.min(MAX_MOVETIME_MS, moveTimeMs));
    }

    /** Normalized FEN key (first 4 fields: board, side, castling, ep) for ponder cache matching. */
    public static String fenKey(String fen) {
        if (fen == null) return "";
        String[] p = fen.trim().split("\\s+");
        if (p.length < 2) return "";
        String castling = p.length >= 3 ? p[2] : "-";
        String ep = p.length >= 4 ? p[3] : "-";
        return p[0] + " " + p[1] + " " + castling + " " + ep;
    }

    /** Extracts the predicted opponent reply from "bestmove e2e4 ponder e7e5". */
    public static String ponderOf(String bestLine) {
        if (bestLine == null) return null;
        String[] t = bestLine.trim().split("\\s+");
        for (int i = 0; i < t.length - 1; i++) {
            if ("ponder".equals(t[i])) {
                String pm = t[i + 1];
                return "(none)".equals(pm) ? null : pm;
            }
        }
        return null;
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
            clearPonderCache();
            pondering = false;
            ponderStopping = false;
            ponderFen = null;
            ponderHits = 0;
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
                nativeWrite("setoption name Ponder value true");
                nativeWrite("isready");
                hand.poll(5000, TimeUnit.MILLISECONDS);
                return true;
            } catch (Throwable t) {
                alive = false;
                return false;
            }
        }
    }

    private void clearPonderCache() {
        synchronized (cacheLock) {
            cachedFenKey = null;
            cachedBestLine = null;
            cachedDepth = 0;
            cachedScoreCp = 0;
            cachedMateIn = 0;
            cachedPonderMove = "";
        }
    }

    private void pumpLoop() {
        try {
            while (alive) {
                String line = raw.poll(300, TimeUnit.MILLISECONDS);
                if (line == null) continue;
                if (!echo.offer(line)) { echo.poll(); echo.offer(line); }
                if (line.startsWith("bestmove")) {
                    String pm = ponderOf(line);
                    lastPonderMove = pm == null ? "" : pm;
                    String pFen = ponderFen;
                    boolean wasPonder = pondering && !ponderStopping;
                    if (wasPonder && pFen != null && moveOf(line) != null) {
                        synchronized (cacheLock) {
                            cachedFenKey = pFen;
                            cachedBestLine = line;
                            cachedDepth = depth;
                            cachedScoreCp = scoreCp;
                            cachedMateIn = mateIn;
                            cachedPonderMove = lastPonderMove;
                        }
                    }
                    pondering = false;
                    ponderStopping = false;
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
     * Starts a bounded background ponder pre-search for our predicted next turn while the
     * opponent is thinking. Returns immediately after issuing {@code go movetime <maxMs>}.
     */
    public void startPonder(String fen, int maxMs) {
        if (!alive || fen == null) return;
        String key = fenKey(fen);
        if (key.isEmpty()) return;
        int boundMs = Math.max(500, Math.min(20000, maxMs));
        synchronized (searchLock) {
            if (!alive) return;
            if (pondering && key.equals(ponderFen)) return;
            synchronized (cacheLock) {
                if (key.equals(cachedFenKey) && cachedBestLine != null) return;
            }
            try {
                clearPonderCache();
                if (thinking) {
                    ponderStopping = true;
                    pondering = false;
                    ponderFen = null;
                    send("stop");
                    best.poll(500, TimeUnit.MILLISECONDS);
                    thinking = false;
                    ponderStopping = false;
                }
                hand.clear();
                send("isready");
                hand.poll(1000, TimeUnit.MILLISECONDS);
                best.clear();
                send("setoption name UCI_LimitStrength value false");
                send("setoption name Skill Level value 20");
                send("setoption name Ponder value true");
                send("position fen " + fen.trim());
                depth = 0; scoreCp = 0; mateIn = 0; lastPonderMove = "";
                ponderFen = key;
                ponderStopping = false;
                ponderStartedNanos = System.nanoTime();
                pondering = true;
                thinking = true;
                send("go movetime " + boundMs);
            } catch (Throwable t) {
                pondering = false;
                ponderStopping = false;
                ponderFen = null;
                thinking = false;
            }
        }
    }

    /** Non-blocking cancellation of an active background ponder search (safe on main thread). */
    public void cancelPonder() {
        clearPonderCache();
        if (pondering) {
            ponderStopping = true;
            pondering = false;
            ponderFen = null;
            if (alive) {
                try { nativeWrite("stop"); } catch (Throwable ignored) { }
            }
        }
    }

    /**
     * Searches the position with Stockfish locked at uncapped MAX strength (3400+ ELO,
     * UCI_LimitStrength=false, Skill Level=20, Ponder=true). {@code elo} is ignored;
     * {@code moveTimeMs} is clamped to 100..1500ms. Reuses a completed or live ponder
     * search on matching positions for sub-50ms instant moves.
     */
    public String bestMove(String fen, int moveTimeMs, int elo) {
        if (!alive || fen == null || fen.trim().isEmpty()) return null;
        int clampedMs = clampMoveTime(moveTimeMs);
        String targetKey = fenKey(fen);
        synchronized (searchLock) {
            if (!alive) return null;
            try {
                // 1) Instant hit on a completed background ponder search
                synchronized (cacheLock) {
                    if (!targetKey.isEmpty() && targetKey.equals(cachedFenKey) && cachedBestLine != null) {
                        String hit = cachedBestLine;
                        depth = cachedDepth;
                        scoreCp = cachedScoreCp;
                        mateIn = cachedMateIn;
                        lastPonderMove = cachedPonderMove == null ? "" : cachedPonderMove;
                        cachedFenKey = null;
                        cachedBestLine = null;
                        ponderHits++;
                        return hit;
                    }
                }

                // 2) Fast hit on an in-progress background ponder search for this exact position
                if (thinking && pondering && !targetKey.isEmpty() && targetKey.equals(ponderFen)) {
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - ponderStartedNanos));
                    long remain = (depth >= 12 || elapsedMs >= clampedMs) ? 0L : Math.min(clampedMs, clampedMs - elapsedMs);
                    String line = null;
                    if (remain > 0L) {
                        line = best.poll(remain, TimeUnit.MILLISECONDS);
                    }
                    if (line == null) {
                        ponderStopping = true;
                        send("stop");
                        line = best.poll(500, TimeUnit.MILLISECONDS);
                    }
                    pondering = false;
                    ponderStopping = false;
                    ponderFen = null;
                    thinking = false;
                    clearPonderCache();
                    if (line != null && moveOf(line) != null) {
                        ponderHits++;
                        return line;
                    }
                }

                // 3) Ponder miss: stop any stale search cleanly, then run MAX-strength search
                clearPonderCache();
                if (thinking) {
                    ponderStopping = true;
                    pondering = false;
                    ponderFen = null;
                    send("stop");
                    best.poll(600, TimeUnit.MILLISECONDS);
                    thinking = false;
                    ponderStopping = false;
                }
                hand.clear();
                send("isready");
                hand.poll(1500, TimeUnit.MILLISECONDS);
                best.clear();
                send("setoption name UCI_LimitStrength value false");
                send("setoption name Skill Level value 20");
                send("position fen " + fen.trim());
                depth = 0; scoreCp = 0; mateIn = 0; lastPonderMove = "";
                ponderFen = null;
                pondering = false;
                ponderStopping = false;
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
                pondering = false;
                ponderStopping = false;
                ponderFen = null;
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
        ponderStopping = true;
        pondering = false;
        ponderFen = null;
        clearPonderCache();
        if (alive) {
            try { nativeWrite("stop"); } catch (Throwable ignored) { }
        }
    }
}
