package com.chesshint.panel;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Encodes a single-app MediaProjection VirtualDisplay Surface into H.264 (AVC) and pushes it
 * over {@link RtmpClient} along with a silent AAC-LC keepalive audio stream (no mic permission
 * required; ensures platforms like TikTok Live accept the broadcast cleanly).
 */
public class CleanStreamEncoder {

    public interface Callback {
        void onConnecting();
        void onLive();
        void onError(String message);
        void onStopped();
    }

    private final int width;
    private final int height;
    private final int fps;
    private final int videoBitrate;
    private final String serverUrl;
    private final String streamKey;
    private final Callback callback;

    private MediaCodec videoEncoder;
    private Surface inputSurface;
    private RtmpClient rtmp;
    private Thread videoThread;
    private Thread audioThread;

    private volatile boolean running;
    private volatile long startedAtMs;

    private byte[] sps;
    private byte[] pps;
    private boolean avcHeaderSent;

    private static final int AUDIO_SAMPLE_RATE = 44100;
    private static final int AUDIO_BITRATE = 64000;
    private static final byte[] AAC_SPECIFIC_CONFIG = new byte[]{0x12, 0x10}; // AAC-LC, 44.1kHz, stereo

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
        videoThread.start();
    }

    private void runStream() {
        boolean failed = false;
        try {
            rtmp = new RtmpClient();
            rtmp.connectAndPublish(serverUrl, streamKey, 12000);
            if (!running) {
                return;
            }
            rtmp.sendMetaData(width, height, videoBitrate / 1000, fps, AUDIO_BITRATE / 1000, AUDIO_SAMPLE_RATE);
            rtmp.sendAacSequenceHeader(AAC_SPECIFIC_CONFIG, 0);

            startedAtMs = System.currentTimeMillis();
            videoEncoder.start();
            startSilentAudioKeepalive();

            if (callback != null) callback.onLive();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long firstPtsUs = -1;
            int lastTsMs = 0;

            while (running) {
                rtmp.drainIncoming();
                int idx = videoEncoder.dequeueOutputBuffer(info, 25000);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                }
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    extractCsd(videoEncoder.getOutputFormat());
                    maybeSendAvcHeader(lastTsMs);
                    continue;
                }
                if (idx < 0) continue;

                try {
                    ByteBuffer buf = videoEncoder.getOutputBuffer(idx);
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        byte[] data = new byte[info.size];
                        buf.get(data);

                        if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs;
                        int tsMs = (int) Math.max(lastTsMs, (info.presentationTimeUs - firstPtsUs) / 1000L);
                        lastTsMs = tsMs;

                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

                        if (isConfig) {
                            parseAnnexBConfig(data);
                            maybeSendAvcHeader(tsMs);
                        } else {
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
                                maybeSendAvcHeader(tsMs);
                                if (avcHeaderSent) {
                                    boolean idr = (type == 5) || isKey;
                                    rtmp.sendAvcNalu(nalu, idr, tsMs);
                                }
                            }
                        }
                    }
                } finally {
                    videoEncoder.releaseOutputBuffer(idx, false);
                }
            }
        } catch (Throwable t) {
            if (running) {
                failed = true;
                String msg = t.getMessage();
                if (rtmp != null) msg = rtmp.redact(msg);
                if (msg == null || msg.isEmpty()) msg = t.getClass().getSimpleName();
                if (callback != null) callback.onError(msg);
            }
        } finally {
            running = false;
            cleanupResources();
            if (!failed && callback != null) callback.onStopped();
        }
    }

    /** Generates one valid silent AAC-LC frame with MediaCodec and sends it every ~23.2ms. */
    private void startSilentAudioKeepalive() {
        audioThread = new Thread(() -> {
            byte[] silentAac = encodeSingleSilentAacFrame();
            if (silentAac == null || silentAac.length == 0) return;
            long frameCount = 0;
            while (running && rtmp != null && rtmp.isConnected()) {
                try {
                    int tsMs = (int) Math.round(frameCount * 1024000.0 / AUDIO_SAMPLE_RATE);
                    rtmp.sendAacFrame(silentAac, tsMs);
                    frameCount++;
                    long nextAt = startedAtMs + Math.round(frameCount * 1024.0 * 1000.0 / AUDIO_SAMPLE_RATE);
                    long sleepMs = nextAt - System.currentTimeMillis();
                    if (sleepMs > 0) Thread.sleep(Math.min(sleepMs, 50L));
                } catch (Throwable ignored) {
                    break;
                }
            }
        }, "tiktok-live-aac");
        audioThread.setDaemon(true);
        audioThread.start();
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
            for (int attempt = 0; attempt < 12; attempt++) {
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

    private void maybeSendAvcHeader(int tsMs) throws Exception {
        if (!avcHeaderSent && sps != null && pps != null && rtmp != null) {
            rtmp.sendAvcSequenceHeader(sps, pps, tsMs);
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

    public void stop() {
        running = false;
        if (rtmp != null) {
            try { rtmp.close(); } catch (Throwable ignored) { }
        }
        if (videoThread != null) {
            try { videoThread.join(1200); } catch (InterruptedException ignored) { }
        }
        cleanupResources();
    }

    private synchronized void cleanupResources() {
        if (rtmp != null) {
            try { rtmp.close(); } catch (Throwable ignored) { }
            rtmp = null;
        }
        if (videoEncoder != null) {
            try { videoEncoder.stop(); } catch (Throwable ignored) { }
            try { videoEncoder.release(); } catch (Throwable ignored) { }
            videoEncoder = null;
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Throwable ignored) { }
            inputSurface = null;
        }
    }
}
