package com.chesshint.panel;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Encodes a single-app MediaProjection VirtualDisplay Surface into H.264 (AVC) and pushes it
 * over {@link RtmpClient} along with a silent AAC-LC keepalive audio stream (no mic permission
 * required; ensures platforms like TikTok Live accept the broadcast cleanly).
 *
 * Hardened for Android 15 (SDK 35):
 *  - Never blocks or performs network I/O on the main thread when stop() is called.
 *  - Single-owner resource cleanup inside runStream() finally (no concurrent MediaCodec release crash).
 *  - Initializes firstPtsUs ONLY on the first non-config frame (fixes 13-hour PTS jump on OEM encoders).
 *  - Automatic bounded reconnection (up to 3 retries with backoff) on transient network drops while
 *    failing fast on permanent config/auth errors.
 */
public class CleanStreamEncoder {

    public interface Callback {
        void onConnecting();
        void onReconnecting(int attempt, int maxAttempts);
        void onLive();
        void onError(String message);
        void onStopped();
    }

    private static final int MAX_RECONNECTS = 3;
    private static final int AUDIO_SAMPLE_RATE = 44100;
    private static final int AUDIO_BITRATE = 64000;
    private static final byte[] AAC_SPECIFIC_CONFIG = new byte[]{0x12, 0x10}; // AAC-LC, 44.1kHz, stereo

    private final int width;
    private final int height;
    private final int fps;
    private final int videoBitrate;
    private final String serverUrl;
    private final String streamKey;
    private final Callback callback;

    private final Object resourceLock = new Object();
    private MediaCodec videoEncoder;
    private Surface inputSurface;
    private volatile RtmpClient rtmp;
    private Thread videoThread;
    private volatile Thread audioThread;

    private volatile boolean running;
    private volatile boolean audioRunning;
    private volatile boolean encoderStarted;
    private volatile long startedAtNanos;

    private byte[] sps;
    private byte[] pps;
    private boolean avcHeaderSent;

    public CleanStreamEncoder(int width, int height, int fps, int videoBitrate,
                              String serverUrl, String streamKey, Callback callback) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.videoBitrate = videoBitrate;
        this.serverUrl = serverUrl;
        this.streamKey = streamKey;
        this.callback = callback;
    }

    /** Configures MediaCodec and returns the input Surface to attach to VirtualDisplay. */
    public Surface prepareSurface() throws Exception {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100000); // 100ms repeat for static chess boards
        try {
            fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            videoEncoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (Throwable ignored) {
            if (videoEncoder != null) {
                try { videoEncoder.release(); } catch (Throwable ignored2) { }
                videoEncoder = null;
            }
            MediaFormat fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            fallback.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fallback.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate);
            fallback.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fallback.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            videoEncoder.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        inputSurface = videoEncoder.createInputSurface();
        return inputSurface;
    }

    public void start() {
        if (running) return;
        running = true;
        if (callback != null) callback.onConnecting();
        videoThread = new Thread(this::runStream, "tiktok-live-rtmp");
        videoThread.setDaemon(true);
        videoThread.start();
    }

    private void runStream() {
        boolean failed = false;
        int reconnects = 0;
        byte[] silentAac = encodeSingleSilentAacFrame();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long firstPtsUs = -1;
        int lastTsMs = 0;

        try {
            while (running) {
                RtmpClient client = null;
                boolean reachedLive = false;
                try {
                    client = new RtmpClient();
                    rtmp = client;
                    client.connectAndPublish(serverUrl, streamKey, 12000);
                    if (!running) return;

                    client.sendMetaData(width, height, videoBitrate / 1000, fps,
                            silentAac != null ? AUDIO_BITRATE / 1000 : 0, AUDIO_SAMPLE_RATE);
                    if (silentAac != null) {
                        client.sendAacSequenceHeader(AAC_SPECIFIC_CONFIG, 0);
                    }

                    avcHeaderSent = false;
                    firstPtsUs = -1;
                    lastTsMs = 0;
                    startedAtNanos = System.nanoTime();

                    if (!encoderStarted && videoEncoder != null) {
                        videoEncoder.start();
                        encoderStarted = true;
                    } else if (videoEncoder != null) {
                        // Request an immediate keyframe so reconnected viewers get a clean picture instantly.
                        try {
                            Bundle req = new Bundle();
                            req.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                            videoEncoder.setParameters(req);
                        } catch (Throwable ignored) { }
                    }

                    reachedLive = true;
                    reconnects = 0;
                    if (silentAac != null) startSilentAudioKeepalive(client, silentAac);
                    if (callback != null) callback.onLive();

                    while (running) {
                        client.checkAlive();
                        MediaCodec enc = videoEncoder;
                        if (enc == null) break;
                        int idx = enc.dequeueOutputBuffer(info, 25000);
                        if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            continue;
                        }
                        if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            extractCsd(enc.getOutputFormat());
                            maybeSendAvcHeader(client, lastTsMs);
                            continue;
                        }
                        if (idx < 0) continue;

                        try {
                            ByteBuffer buf = enc.getOutputBuffer(idx);
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset);
                                buf.limit(info.offset + info.size);
                                byte[] data = new byte[info.size];
                                buf.get(data);

                                boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                                boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

                                if (isConfig) {
                                    parseAnnexBConfig(data);
                                    maybeSendAvcHeader(client, lastTsMs);
                                } else {
                                    if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs;
                                    int tsMs = (int) Math.max(lastTsMs, (info.presentationTimeUs - firstPtsUs) / 1000L);
                                    lastTsMs = tsMs;

                                    List<byte[]> nalus = splitAnnexBNalus(data);
                                    for (byte[] nalu : nalus) {
                                        if (nalu.length == 0) continue;
                                        int type = nalu[0] & 0x1F;
                                        if (type == 7) { // SPS
                                            if (sps == null || !Arrays.equals(sps, nalu)) {
                                                sps = nalu;
                                                avcHeaderSent = false;
                                            }
                                            continue;
                                        }
                                        if (type == 8) { // PPS
                                            if (pps == null || !Arrays.equals(pps, nalu)) {
                                                pps = nalu;
                                                avcHeaderSent = false;
                                            }
                                            continue;
                                        }
                                        if (type == 9) { // AUD
                                            continue;
                                        }
                                        maybeSendAvcHeader(client, tsMs);
                                        if (avcHeaderSent) {
                                            boolean idr = (type == 5) || isKey;
                                            client.sendAvcNalu(nalu, idr, tsMs);
                                        }
                                    }
                                }
                            }
                        } finally {
                            try { enc.releaseOutputBuffer(idx, false); } catch (Throwable ignored) { }
                        }
                    }

                    // Normal user stop
                    stopAudioThread();
                    try { client.close(); } catch (Throwable ignored) { }
                    rtmp = null;
                    break;
                } catch (Throwable t) {
                    stopAudioThread();
                    String msg = t.getMessage();
                    if (client != null) msg = client.redact(msg);
                    if (msg == null || msg.isEmpty()) msg = t.getClass().getSimpleName();
                    boolean permanent = (t instanceof RtmpClient.RtmpException)
                            && ((RtmpClient.RtmpException) t).permanent;
                    if (client != null) {
                        try { client.closeImmediate(); } catch (Throwable ignored) { }
                    }
                    rtmp = null;

                    if (!running) break;

                    // Retry only on transient disconnects (not bad URL / bad stream key / DNS / TLS errors)
                    if (!permanent && reachedLive && reconnects < MAX_RECONNECTS) {
                        reconnects++;
                        if (callback != null) callback.onReconnecting(reconnects, MAX_RECONNECTS);
                        long waitMs = reconnects * 2000L;
                        try {
                            Thread.sleep(waitMs);
                        } catch (InterruptedException ignored) {
                            break;
                        }
                        continue;
                    }

                    failed = true;
                    if (callback != null) callback.onError(msg);
                    break;
                }
            }
        } finally {
            running = false;
            stopAudioThread();
            cleanupResources();
            if (!failed && callback != null) callback.onStopped();
        }
    }

    private void startSilentAudioKeepalive(final RtmpClient client, final byte[] silentAac) {
        stopAudioThread();
        audioRunning = true;
        final long baseNanos = startedAtNanos;
        Thread at = new Thread(() -> {
            long frameCount = 0;
            while (running && audioRunning && client.isConnected()) {
                try {
                    int tsMs = (int) Math.round(frameCount * 1024000.0 / AUDIO_SAMPLE_RATE);
                    client.sendAacFrame(silentAac, tsMs);
                    frameCount++;
                    long nextAtNanos = baseNanos + Math.round(frameCount * 1024.0 * 1_000_000_000.0 / AUDIO_SAMPLE_RATE);
                    long sleepMs = (nextAtNanos - System.nanoTime()) / 1_000_000L;
                    if (sleepMs > 0) Thread.sleep(Math.min(sleepMs, 50L));
                } catch (Throwable ignored) {
                    break;
                }
            }
        }, "tiktok-live-aac");
        at.setDaemon(true);
        audioThread = at;
        at.start();
    }

    private void stopAudioThread() {
        audioRunning = false;
        Thread at = audioThread;
        audioThread = null;
        if (at != null) {
            at.interrupt();
        }
    }

    private static byte[] encodeSingleSilentAacFrame() {
        MediaCodec aac = null;
        try {
            MediaFormat af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, 2);
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            af.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE);
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192);
            aac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            aac.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            aac.start();

            byte[] pcmSilence = new byte[1024 * 2 * 2]; // 1024 stereo 16-bit samples of silence
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            for (int attempt = 0; attempt < 16; attempt++) {
                int inIdx = aac.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    ByteBuffer ib = aac.getInputBuffer(inIdx);
                    if (ib != null) {
                        ib.clear();
                        ib.put(pcmSilence);
                        aac.queueInputBuffer(inIdx, 0, pcmSilence.length, attempt * 23220L, 0);
                    }
                }
                int outIdx = aac.dequeueOutputBuffer(bi, 20000);
                if (outIdx >= 0) {
                    ByteBuffer ob = aac.getOutputBuffer(outIdx);
                    if (ob != null && bi.size > 0 && (bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ob.position(bi.offset);
                        ob.limit(bi.offset + bi.size);
                        byte[] out = new byte[bi.size];
                        ob.get(out);
                        aac.releaseOutputBuffer(outIdx, false);
                        return out;
                    }
                    aac.releaseOutputBuffer(outIdx, false);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (aac != null) {
                try { aac.stop(); } catch (Throwable ignored) { }
                try { aac.release(); } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    private void extractCsd(MediaFormat format) {
        if (format == null) return;
        ByteBuffer csd0 = format.getByteBuffer("csd-0");
        ByteBuffer csd1 = format.getByteBuffer("csd-1");
        if (csd0 != null) {
            byte[] b0 = new byte[csd0.remaining()];
            csd0.duplicate().get(b0);
            parseAnnexBConfig(b0);
        }
        if (csd1 != null) {
            byte[] b1 = new byte[csd1.remaining()];
            csd1.duplicate().get(b1);
            parseAnnexBConfig(b1);
        }
    }

    private void parseAnnexBConfig(byte[] data) {
        List<byte[]> nalus = splitAnnexBNalus(data);
        for (byte[] n : nalus) {
            if (n.length == 0) continue;
            int type = n[0] & 0x1F;
            if (type == 7) {
                sps = n;
                avcHeaderSent = false;
            } else if (type == 8) {
                pps = n;
                avcHeaderSent = false;
            }
        }
    }

    private void maybeSendAvcHeader(RtmpClient client, int tsMs) throws Exception {
        if (!avcHeaderSent && sps != null && pps != null && client != null) {
            client.sendAvcSequenceHeader(sps, pps, tsMs);
            avcHeaderSent = true;
        }
    }

    private static List<byte[]> splitAnnexBNalus(byte[] data) {
        List<byte[]> out = new ArrayList<>();
        int len = data.length;
        int i = 0;
        int start = -1;
        while (i < len) {
            int scLen = 0;
            if (i + 3 < len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                scLen = 4;
            } else if (i + 2 < len && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                scLen = 3;
            }
            if (scLen > 0) {
                if (start >= 0 && i > start) {
                    out.add(Arrays.copyOfRange(data, start, i));
                }
                i += scLen;
                start = i;
            } else {
                i++;
            }
        }
        if (start >= 0 && start < len) {
            out.add(Arrays.copyOfRange(data, start, len));
        } else if (start < 0 && len > 0) {
            out.add(data);
        }
        return out;
    }

    /**
     * Non-blocking stop safe to call on the main UI thread.
     * Signals shutdown, interrupts worker threads, and closes the socket immediately so I/O unblocks.
     * MediaCodec & Surface are released deterministically by runStream()'s finally block once started.
     */
    public void stop() {
        running = false;
        stopAudioThread();
        final RtmpClient client = rtmp;
        if (client != null) {
            Thread closer = new Thread(() -> {
                try { client.closeImmediate(); } catch (Throwable ignored) { }
            }, "rtmp-close");
            closer.setDaemon(true);
            closer.start();
        }
        Thread vt = videoThread;
        if (vt != null) {
            vt.interrupt();
        } else {
            // start() was never called (e.g. prepareSurface() succeeded then createVirtualDisplay() failed)
            cleanupResources();
        }
    }

    private void cleanupResources() {
        synchronized (resourceLock) {
            RtmpClient client = rtmp;
            rtmp = null;
            if (client != null) {
                try { client.closeImmediate(); } catch (Throwable ignored) { }
            }
            if (videoEncoder != null) {
                if (encoderStarted) {
                    try { videoEncoder.stop(); } catch (Throwable ignored) { }
                    encoderStarted = false;
                }
                try { videoEncoder.release(); } catch (Throwable ignored) { }
                videoEncoder = null;
            }
            if (inputSurface != null) {
                try { inputSurface.release(); } catch (Throwable ignored) { }
                inputSurface = null;
            }
        }
    }
}
