package com.chesshint.panel;

/**
 * Small, safe tuning that helps on low-end and older phones.
 * Everything is optional - a failure here must never matter.
 */
public class Tune {

    public static void apply() {
        // Use maximum safe Hash & Threads budget for MAX-strength Stockfish searches (<= 1.5s bursts).
        try {
            long maxHeap = Runtime.getRuntime().maxMemory() / (1024 * 1024);
            EngineBudget.heapMb = (int) maxHeap;
            EngineBudget.hashMb = maxHeap < 192 ? 32 : (maxHeap < 384 ? 64 : 128);
            EngineBudget.threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors()));
        } catch (Throwable ignored) { }
    }

    /** how much memory and threads the engine is allowed to use - set once at start-up */
    public static class EngineBudget {
        public static int heapMb = 256;
        public static int hashMb = 64;
        public static int threads = 4;
    }
}
