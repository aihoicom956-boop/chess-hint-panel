package com.chesshint.panel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Self-contained pure-Java RTMP/RTMPS (TLS) publisher implementing Adobe RTMP v3 handshake,
 * chunk framing, AMF0 commands, FLV metadata, H.264 (AVC), and AAC-LC streaming.
 *
 * Hardened for Android 15 (SDK 35):
 *  - Dedicated background reader thread (avoids Conscrypt SSLSocket.available() stalls/freezes).
 *  - Proper Ping/Pong and Window Acknowledgement responses so live servers never drop idle streams.
 *  - Strict URL/port/control-char validation and stream-key redaction in every error path.
 *  - Non-blocking close() safe to call from the main UI thread (never triggers NetworkOnMainThreadException
 *    or ANRs); graceful FCUnpublish/deleteStream runs only on the background streaming thread.
 *  - Distinguishes permanent errors (bad URL, invalid key, DNS failure, TLS error) from transient
 *    drops so CleanStreamEncoder can auto-reconnect cleanly.
 */
public class RtmpClient {

    public static final class RtmpException extends IOException {
        public final boolean permanent;

        public RtmpException(String message, boolean permanent) {
            super(message);
            this.permanent = permanent;
        }

        public RtmpException(String message, boolean permanent, Throwable cause) {
            super(message, cause);
            this.permanent = permanent;
        }
    }

    private static final int OUT_CHUNK_SIZE = 4096;
    private static final int MAX_IN_MSG_BYTES = 4 * 1024 * 1024;
    private static final int MAX_IN_CHUNK_STATES = 64;

    private static final int CSID_PROTOCOL = 2;
    private static final int CSID_COMMAND = 3;
    private static final int CSID_AUDIO = 4;
    private static final int CSID_DATA = 5;
    private static final int CSID_VIDEO = 6;

    private static final int MSG_SET_CHUNK_SIZE = 1;
    private static final int MSG_ABORT = 2;
    private static final int MSG_ACK = 3;
    private static final int MSG_USER_CONTROL = 4;
    private static final int MSG_WINDOW_ACK = 5;
    private static final int MSG_SET_PEER_BW = 6;
    private static final int MSG_AUDIO = 8;
    private static final int MSG_VIDEO = 9;
    private static final int MSG_DATA_AMF0 = 18;
    private static final int MSG_CMD_AMF0 = 20;

    private final Object sendLock = new Object();
    private final Map<Integer, ChunkState> inChunks = new HashMap<>();
    private final AtomicLong totalBytesRead = new AtomicLong(0);

    private volatile Socket socket;
    private volatile DataInputStream in;
    private volatile BufferedOutputStream out;
    private volatile Thread readerThread;

    private int inChunkSize = 128;
    private volatile int windowAckSize = 2_500_000;
    private long lastAckSent = 0;
    private int streamId = 1;
    private volatile boolean connected;
    private volatile boolean closed;
    private volatile RtmpException asyncFailure;

    private String host;
    private int port;
    private boolean tls;
    private String app;
    private String tcUrl;
    private String streamName;

    /** Joins server URL and stream key cleanly without duplicating slashes. */
    public static String buildFullUrl(String serverUrl, String streamKey) {
        String s = serverUrl == null ? "" : serverUrl.trim();
        String k = streamKey == null ? "" : streamKey.trim();
        if (s.isEmpty()) return "";
        if (k.isEmpty()) return s;
        if (s.endsWith("/")) return s + k;
        return s + "/" + k;
    }

    /** Strict validation for RTMP/RTMPS URL + stream key input. Returns empty string if valid. */
    public static String validateConfig(String serverUrl, String streamKey) {
        String s = serverUrl == null ? "" : serverUrl.trim();
        String k = streamKey == null ? "" : streamKey.trim();
        if (s.isEmpty()) return "Enter your RTMP Server URL";
        if (!s.startsWith("rtmp://") && !s.startsWith("rtmps://")) {
            return "RTMP URL must start with rtmp:// or rtmps://";
        }
        if (k.isEmpty()) return "Enter your TikTok Live Stream Key";
        if (hasInvalidChars(s)) return "RTMP URL contains spaces or invalid characters";
        if (hasInvalidChars(k)) return "Stream Key contains spaces or invalid characters";
        try {
            parseTarget(s, k);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        return "";
    }

    private static boolean hasInvalidChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7F) return true;
        }
        return false;
    }

    private static Target parseTarget(String serverUrl, String streamKey) {
        String s = serverUrl == null ? "" : serverUrl.trim();
        String k = streamKey == null ? "" : streamKey.trim();
        if (hasInvalidChars(s)) throw new IllegalArgumentException("RTMP URL contains invalid characters");
        if (hasInvalidChars(k)) throw new IllegalArgumentException("Stream key contains invalid characters");

        boolean isTls;
        String rest;
        if (s.startsWith("rtmps://")) {
            isTls = true;
            rest = s.substring(8);
        } else if (s.startsWith("rtmp://")) {
            isTls = false;
            rest = s.substring(7);
        } else {
            throw new IllegalArgumentException("URL must start with rtmp:// or rtmps://");
        }
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            throw new IllegalArgumentException("RTMP URL must include an app path (e.g. /game/)");
        }
        String hostPort = rest.substring(0, slash);
        String appPath = rest.substring(slash + 1);
        while (appPath.startsWith("/")) appPath = appPath.substring(1);
        while (appPath.endsWith("/")) appPath = appPath.substring(0, appPath.length() - 1);
        if (appPath.isEmpty()) {
            throw new IllegalArgumentException("RTMP URL must include an app path (e.g. /game/)");
        }
        while (k.startsWith("/")) k = k.substring(1);
        if (k.isEmpty()) {
            throw new IllegalArgumentException("Stream key is empty");
        }

        String h;
        int p = isTls ? 443 : 1935;
        if (hostPort.startsWith("[")) {
            int close = hostPort.indexOf(']');
            if (close <= 1) throw new IllegalArgumentException("Invalid IPv6 host in RTMP URL");
            h = hostPort.substring(1, close);
            if (close + 1 < hostPort.length()) {
                if (hostPort.charAt(close + 1) != ':' || close + 2 >= hostPort.length()) {
                    throw new IllegalArgumentException("Invalid port in RTMP URL");
                }
                p = parsePort(hostPort.substring(close + 2));
            }
        } else {
            int colon = hostPort.lastIndexOf(':');
            if (colon > 0 && colon < hostPort.length() - 1) {
                h = hostPort.substring(0, colon);
                p = parsePort(hostPort.substring(colon + 1));
            } else if (colon == hostPort.length() - 1) {
                throw new IllegalArgumentException("Invalid port in RTMP URL");
            } else {
                h = hostPort;
            }
        }
        if (h.isEmpty()) throw new IllegalArgumentException("Missing host in RTMP URL");
        String tc = (isTls ? "rtmps://" : "rtmp://") + hostPort + "/" + appPath;
        return new Target(h, p, isTls, appPath, tc, k);
    }

    private static int parsePort(String raw) {
        try {
            int p = Integer.parseInt(raw);
            if (p < 1 || p > 65535) throw new IllegalArgumentException("Port must be between 1 and 65535");
            return p;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port in RTMP URL");
        }
    }

    public boolean isConnected() {
        return connected && !closed && asyncFailure == null;
    }

    public RtmpException asyncFailure() {
        return asyncFailure;
    }

    /** Connects, completes RTMP handshake, creates stream, starts live publishing, and starts control reader. */
    public void connectAndPublish(String serverUrl, String streamKey, int timeoutMs) throws IOException {
        Target t;
        try {
            t = parseTarget(serverUrl, streamKey);
        } catch (IllegalArgumentException e) {
            throw new RtmpException(e.getMessage(), true, e);
        }
        this.host = t.host;
        this.port = t.port;
        this.tls = t.tls;
        this.app = t.app;
        this.tcUrl = t.tcUrl;
        this.streamName = t.streamName;
        this.closed = false;
        this.connected = false;
        this.asyncFailure = null;
        this.inChunkSize = 128;
        this.lastAckSent = 0;
        this.totalBytesRead.set(0);
        this.inChunks.clear();

        try {
            openSocket(timeoutMs);
            doHandshake();
            sendSetChunkSize(OUT_CHUNK_SIZE);

            sendConnect();
            waitForCommandResult(1, "connect");

            // Some servers (TikTok/Twitch/YouTube) expect releaseStream & FCPublish before createStream
            sendReleaseStream();
            sendFcPublish();

            sendCreateStream();
            double sid = waitForCommandResult(4, "createStream");
            this.streamId = sid > 0 ? (int) Math.round(sid) : 1;

            sendPublish();
            waitForPublishStart();

            // Clear read timeout for the long-running background reader thread
            Socket s = socket;
            if (s != null) {
                try { s.setSoTimeout(0); } catch (Throwable ignored) { }
            }
            connected = true;
            startReaderThread();
        } catch (RtmpException re) {
            closeImmediate();
            throw re;
        } catch (UnknownHostException uhe) {
            closeImmediate();
            throw new RtmpException("Cannot resolve server host: " + host, true, uhe);
        } catch (SSLException ssle) {
            closeImmediate();
            throw new RtmpException("TLS/SSL error connecting to RTMPS server", true, ssle);
        } catch (IOException ioe) {
            closeImmediate();
            throw new RtmpException(redact(ioe.getMessage() == null ? ioe.getClass().getSimpleName() : ioe.getMessage()), false, ioe);
        }
    }

    private void openSocket(int timeoutMs) throws IOException {
        Socket raw = new Socket();
        raw.setTcpNoDelay(true);
        raw.setSendBufferSize(256 * 1024);
        raw.setSoTimeout(timeoutMs);
        raw.connect(new InetSocketAddress(host, port), timeoutMs);
        if (tls) {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(raw, host, port, true);
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            socket = ssl;
        } else {
            socket = raw;
        }
        in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 16 * 1024));
        out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);
    }

    private void startReaderThread() {
        Thread rt = new Thread(() -> {
            try {
                while (!closed && connected) {
                    RtmpMessage msg = readMessage();
                    if (msg == null) break;
                    if (handleProtocolControl(msg)) continue;
                    if (msg.typeId == MSG_CMD_AMF0) {
                        AmfCommand cmd = parseAmfCommand(msg.payload);
                        if ("onStatus".equals(cmd.name)) {
                            if ("error".equalsIgnoreCase(cmd.level)
                                    || cmd.code.contains("Unpublish")
                                    || cmd.code.contains("Failed")
                                    || cmd.code.contains("BadName")
                                    || cmd.code.contains("Denied")) {
                                boolean perm = cmd.code.contains("BadName") || cmd.code.contains("Denied");
                                asyncFailure = new RtmpException(
                                        "Stream stopped by server (" + cmd.code + ")"
                                                + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)),
                                        perm);
                                break;
                            }
                        } else if ("_error".equals(cmd.name)) {
                            asyncFailure = new RtmpException(
                                    "RTMP server error"
                                            + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)),
                                    false);
                            break;
                        }
                    }
                }
            } catch (Throwable t) {
                if (!closed) {
                    String m = redact(t.getMessage());
                    asyncFailure = new RtmpException(m.isEmpty() ? "Connection lost" : m, false, t);
                }
            }
        }, "rtmp-reader");
        rt.setDaemon(true);
        readerThread = rt;
        rt.start();
    }

    /** Throws immediately if the background reader detected a server error or disconnect. */
    public void checkAlive() throws RtmpException {
        RtmpException f = asyncFailure;
        if (f != null) throw f;
        if (closed || !connected) throw new RtmpException("RTMP connection closed", false);
    }

    private void doHandshake() throws IOException {
        byte[] c1 = new byte[1536];
        new Random().nextBytes(c1);
        for (int i = 0; i < 8; i++) c1[i] = 0;
        synchronized (sendLock) {
            out.write(0x03); // C0: RTMP v3
            out.write(c1);   // C1
            out.flush();
        }
        int s0 = readByte();
        if (s0 != 0x03) {
            throw new RtmpException("Unsupported RTMP version from server: " + s0, true);
        }
        byte[] s1 = new byte[1536];
        byte[] s2 = new byte[1536];
        readFully(s1);
        readFully(s2);
        synchronized (sendLock) {
            out.write(s1); // C2 = echo S1
            out.flush();
        }
    }

    private void sendSetChunkSize(int size) throws IOException {
        byte[] payload = new byte[]{
                (byte) ((size >> 24) & 0x7F),
                (byte) ((size >> 16) & 0xFF),
                (byte) ((size >> 8) & 0xFF),
                (byte) (size & 0xFF)
        };
        sendMessage(CSID_PROTOCOL, 0, MSG_SET_CHUNK_SIZE, 0, payload);
    }

    private void sendAck(int sequenceBytes) throws IOException {
        byte[] payload = new byte[]{
                (byte) ((sequenceBytes >> 24) & 0xFF),
                (byte) ((sequenceBytes >> 16) & 0xFF),
                (byte) ((sequenceBytes >> 8) & 0xFF),
                (byte) (sequenceBytes & 0xFF)
        };
        sendMessage(CSID_PROTOCOL, 0, MSG_ACK, 0, payload);
    }

    private void sendConnect() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        writeAmfString(buf, "connect");
        writeAmfNumber(buf, 1);
        buf.write(0x03); // AMF0 Object
        writeAmfProperty(buf, "app", app);
        writeAmfProperty(buf, "type", "nonprivate");
        writeAmfProperty(buf, "flashVer", "FMLE/3.0 (compatible; ChessHintPanel)");
        writeAmfProperty(buf, "tcUrl", tcUrl);
        writeAmfPropertyNum(buf, "fpad", 0);
        writeAmfPropertyNum(buf, "capabilities", 15);
        writeAmfPropertyNum(buf, "audioCodecs", 0x0400); // AAC
        writeAmfPropertyNum(buf, "videoCodecs", 0x0080); // H.264
        writeAmfPropertyNum(buf, "videoFunction", 1);
        writeAmfObjectEnd(buf);
        sendMessage(CSID_COMMAND, 0, MSG_CMD_AMF0, 0, buf.toByteArray());
    }

    private void sendReleaseStream() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        writeAmfString(buf, "releaseStream");
        writeAmfNumber(buf, 2);
        buf.write(0x05); // null
        writeAmfString(buf, streamName);
        sendMessage(CSID_COMMAND, 0, MSG_CMD_AMF0, 0, buf.toByteArray());
    }

    private void sendFcPublish() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        writeAmfString(buf, "FCPublish");
        writeAmfNumber(buf, 3);
        buf.write(0x05); // null
        writeAmfString(buf, streamName);
        sendMessage(CSID_COMMAND, 0, MSG_CMD_AMF0, 0, buf.toByteArray());
    }

    private void sendCreateStream() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        writeAmfString(buf, "createStream");
        writeAmfNumber(buf, 4);
        buf.write(0x05); // null
        sendMessage(CSID_COMMAND, 0, MSG_CMD_AMF0, 0, buf.toByteArray());
    }

    private void sendPublish() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        writeAmfString(buf, "publish");
        writeAmfNumber(buf, 0);
        buf.write(0x05); // null
        writeAmfString(buf, streamName);
        writeAmfString(buf, "live");
        sendMessage(CSID_COMMAND, 0, MSG_CMD_AMF0, streamId, buf.toByteArray());
    }

    public void sendMetaData(int width, int height, int videoKbps, int fps, int audioKbps, int audioSampleRate)
            throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        writeAmfString(buf, "@setDataFrame");
        writeAmfString(buf, "onMetaData");
        buf.write(0x08); // ECMA array
        writeInt32BE(buf, audioKbps > 0 ? 11 : 6);
        writeAmfPropertyNum(buf, "width", width);
        writeAmfPropertyNum(buf, "height", height);
        writeAmfPropertyNum(buf, "videodatarate", videoKbps);
        writeAmfPropertyNum(buf, "framerate", fps);
        writeAmfPropertyNum(buf, "videocodecid", 7); // H.264 / AVC
        writeAmfProperty(buf, "encoder", "ChessHintPanel");
        if (audioKbps > 0) {
            writeAmfPropertyNum(buf, "audiocodecid", 10); // AAC
            writeAmfPropertyNum(buf, "audiodatarate", audioKbps);
            writeAmfPropertyNum(buf, "audiosamplerate", audioSampleRate);
            writeAmfPropertyNum(buf, "audiosamplesize", 16);
            writeAmfPropertyBool(buf, "stereo", true);
        }
        writeAmfObjectEnd(buf);
        sendMessage(CSID_DATA, 0, MSG_DATA_AMF0, streamId, buf.toByteArray());
    }

    /** Sends AVC Decoder Configuration Record (SPS + PPS) required before video frames. */
    public void sendAvcSequenceHeader(byte[] sps, byte[] pps, int timestampMs) throws IOException {
        if (sps == null || pps == null || sps.length == 0 || pps.length == 0) return;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.write(0x17); // keyframe (1) + AVC (7)
        buf.write(0x00); // AVC sequence header
        buf.write(0x00); buf.write(0x00); buf.write(0x00); // composition time = 0

        buf.write(0x01); // configurationVersion
        buf.write(sps.length > 1 ? sps[1] : 0x42); // AVCProfileIndication
        buf.write(sps.length > 2 ? sps[2] : 0x00); // profile_compatibility
        buf.write(sps.length > 3 ? sps[3] : 0x1F); // AVCLevelIndication
        buf.write(0xFF); // 4-byte NALU length prefix

        buf.write(0xE1); // 1 SPS
        buf.write((sps.length >> 8) & 0xFF);
        buf.write(sps.length & 0xFF);
        buf.write(sps);

        buf.write(0x01); // 1 PPS
        buf.write((pps.length >> 8) & 0xFF);
        buf.write(pps.length & 0xFF);
        buf.write(pps);

        sendMessage(CSID_VIDEO, timestampMs, MSG_VIDEO, streamId, buf.toByteArray());
    }

    /** Sends length-prefixed AVCC H.264 NALU data as an FLV video tag. */
    public void sendAvcNalu(byte[] nalu, boolean keyFrame, int timestampMs) throws IOException {
        if (nalu == null || nalu.length == 0) return;
        byte[] packet = new byte[5 + 4 + nalu.length];
        packet[0] = (byte) (keyFrame ? 0x17 : 0x27);
        packet[1] = 0x01; // AVC NALU
        packet[2] = 0x00;
        packet[3] = 0x00;
        packet[4] = 0x00;
        packet[5] = (byte) ((nalu.length >> 24) & 0xFF);
        packet[6] = (byte) ((nalu.length >> 16) & 0xFF);
        packet[7] = (byte) ((nalu.length >> 8) & 0xFF);
        packet[8] = (byte) (nalu.length & 0xFF);
        System.arraycopy(nalu, 0, packet, 9, nalu.length);
        sendMessage(CSID_VIDEO, timestampMs, MSG_VIDEO, streamId, packet);
    }

    /** Sends AAC AudioSpecificConfig (2 bytes) before raw AAC audio frames. */
    public void sendAacSequenceHeader(byte[] audioSpecificConfig, int timestampMs) throws IOException {
        if (audioSpecificConfig == null || audioSpecificConfig.length == 0) return;
        byte[] packet = new byte[2 + audioSpecificConfig.length];
        packet[0] = (byte) 0xAF; // AAC, 44kHz, 16-bit, stereo
        packet[1] = 0x00;        // AAC sequence header
        System.arraycopy(audioSpecificConfig, 0, packet, 2, audioSpecificConfig.length);
        sendMessage(CSID_AUDIO, timestampMs, MSG_AUDIO, streamId, packet);
    }

    public void sendAacFrame(byte[] rawAac, int timestampMs) throws IOException {
        if (rawAac == null || rawAac.length == 0) return;
        byte[] packet = new byte[2 + rawAac.length];
        packet[0] = (byte) 0xAF; // AAC, 44kHz, 16-bit, stereo
        packet[1] = 0x01;        // raw AAC frame
        System.arraycopy(rawAac, 0, packet, 2, rawAac.length);
        sendMessage(CSID_AUDIO, timestampMs, MSG_AUDIO, streamId, packet);
    }

    private void sendPingResponse(byte[] pingPayload) throws IOException {
        byte[] resp = new byte[2 + pingPayload.length];
        resp[0] = 0x00;
        resp[1] = 0x07; // Ping Response event
        System.arraycopy(pingPayload, 0, resp, 2, pingPayload.length);
        sendMessage(CSID_PROTOCOL, 0, MSG_USER_CONTROL, 0, resp);
    }

    private void sendMessage(int csid, int timestampMs, int typeId, int msgStreamId, byte[] payload)
            throws IOException {
        if (closed) throw new RtmpException("RTMP connection closed", false);
        int ts = Math.max(0, timestampMs);
        boolean extTs = ts >= 0xFFFFFF;
        int headerTs = extTs ? 0xFFFFFF : ts;
        int len = payload.length;

        synchronized (sendLock) {
            BufferedOutputStream o = out;
            if (closed || o == null) throw new RtmpException("RTMP connection closed", false);
            o.write(csid & 0x3F);
            o.write((headerTs >> 16) & 0xFF);
            o.write((headerTs >> 8) & 0xFF);
            o.write(headerTs & 0xFF);
            o.write((len >> 16) & 0xFF);
            o.write((len >> 8) & 0xFF);
            o.write(len & 0xFF);
            o.write(typeId & 0xFF);
            o.write(msgStreamId & 0xFF);
            o.write((msgStreamId >> 8) & 0xFF);
            o.write((msgStreamId >> 16) & 0xFF);
            o.write((msgStreamId >> 24) & 0xFF);
            if (extTs) {
                o.write((ts >> 24) & 0xFF);
                o.write((ts >> 16) & 0xFF);
                o.write((ts >> 8) & 0xFF);
                o.write(ts & 0xFF);
            }

            int offset = 0;
            while (offset < len) {
                int chunk = Math.min(OUT_CHUNK_SIZE, len - offset);
                o.write(payload, offset, chunk);
                offset += chunk;
                if (offset < len) {
                    o.write(0xC0 | (csid & 0x3F)); // FMT 3 continuation
                    if (extTs) {
                        o.write((ts >> 24) & 0xFF);
                        o.write((ts >> 16) & 0xFF);
                        o.write((ts >> 8) & 0xFF);
                        o.write(ts & 0xFF);
                    }
                }
            }
            o.flush();
        }
    }

    /** No-op retained for compatibility; incoming control frames are handled by the background reader thread. */
    public void drainIncoming() {
        // Handled continuously on rtmp-reader thread.
    }

    private double waitForCommandResult(int expectedTx, String label) throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < deadlineNanos && !closed) {
            RtmpMessage msg = readMessage();
            if (handleProtocolControl(msg)) continue;
            if (msg.typeId == MSG_CMD_AMF0) {
                AmfCommand cmd = parseAmfCommand(msg.payload);
                if ("_result".equals(cmd.name) && Math.round(cmd.txId) == expectedTx) {
                    return cmd.resultNumber;
                }
                if ("_error".equals(cmd.name) && Math.round(cmd.txId) == expectedTx) {
                    throw new RtmpException("RTMP " + label + " rejected"
                            + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)), true);
                }
            }
        }
        throw new RtmpException("RTMP timed out waiting for " + label, false);
    }

    private void waitForPublishStart() throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (System.nanoTime() < deadlineNanos && !closed) {
            RtmpMessage msg = readMessage();
            if (handleProtocolControl(msg)) continue;
            if (msg.typeId == MSG_CMD_AMF0) {
                AmfCommand cmd = parseAmfCommand(msg.payload);
                if ("onStatus".equals(cmd.name)) {
                    if ("NetStream.Publish.Start".equals(cmd.code)) {
                        return;
                    }
                    if ("error".equalsIgnoreCase(cmd.level) || cmd.code.contains("Failed")
                            || cmd.code.contains("BadName") || cmd.code.contains("Denied")) {
                        throw new RtmpException("Stream rejected (" + cmd.code + ")"
                                + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)), true);
                    }
                } else if ("_error".equals(cmd.name)) {
                    throw new RtmpException("RTMP publish rejected"
                            + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)), true);
                }
            }
        }
        throw new RtmpException("Timed out waiting for RTMP publish confirmation", false);
    }

    private boolean handleProtocolControl(RtmpMessage msg) throws IOException {
        if (msg.typeId == MSG_SET_CHUNK_SIZE && msg.payload.length >= 4) {
            int sz = ((msg.payload[0] & 0x7F) << 24)
                    | ((msg.payload[1] & 0xFF) << 16)
                    | ((msg.payload[2] & 0xFF) << 8)
                    | (msg.payload[3] & 0xFF);
            if (sz > 0 && sz <= 65536) inChunkSize = sz;
            return true;
        }
        if (msg.typeId == MSG_WINDOW_ACK && msg.payload.length >= 4) {
            int win = ((msg.payload[0] & 0xFF) << 24)
                    | ((msg.payload[1] & 0xFF) << 16)
                    | ((msg.payload[2] & 0xFF) << 8)
                    | (msg.payload[3] & 0xFF);
            if (win > 0) windowAckSize = win;
            return true;
        }
        if (msg.typeId == MSG_USER_CONTROL && msg.payload.length >= 6) {
            int eventType = ((msg.payload[0] & 0xFF) << 8) | (msg.payload[1] & 0xFF);
            if (eventType == 6) { // Ping request
                byte[] pingData = new byte[msg.payload.length - 2];
                System.arraycopy(msg.payload, 2, pingData, 0, pingData.length);
                sendPingResponse(pingData);
            }
            return true;
        }
        return msg.typeId == MSG_ABORT || msg.typeId == MSG_ACK || msg.typeId == MSG_SET_PEER_BW;
    }

    private int readByte() throws IOException {
        DataInputStream s = in;
        if (s == null) throw new EOFException("RTMP closed");
        int b = s.read();
        if (b < 0) throw new EOFException("RTMP server closed connection");
        long total = totalBytesRead.incrementAndGet();
        maybeSendAck(total);
        return b;
    }

    private void readFully(byte[] dst) throws IOException {
        DataInputStream s = in;
        if (s == null) throw new EOFException("RTMP closed");
        s.readFully(dst);
        long total = totalBytesRead.addAndGet(dst.length);
        maybeSendAck(total);
    }

    private void maybeSendAck(long total) {
        int win = windowAckSize;
        if (win > 0 && connected && !closed && (total - lastAckSent) >= win) {
            lastAckSent = total;
            try { sendAck((int) total); } catch (Throwable ignored) { }
        }
    }

    private RtmpMessage readMessage() throws IOException {
        while (!closed) {
            int b0 = readByte();
            int fmt = (b0 >> 6) & 0x03;
            int csid = b0 & 0x3F;
            if (csid == 0) {
                csid = 64 + readByte();
            } else if (csid == 1) {
                csid = 64 + readByte() + (readByte() << 8);
            }
            ChunkState st = inChunks.get(csid);
            if (st == null) {
                if (inChunks.size() >= MAX_IN_CHUNK_STATES) inChunks.clear();
                st = new ChunkState();
                inChunks.put(csid, st);
            }
            if (fmt == 0) {
                st.timestamp = readU24();
                st.msgLength = readU24();
                st.typeId = readByte();
                st.streamId = readI32LE();
                if (st.timestamp == 0xFFFFFF) st.timestamp = readI32BE();
                if (st.msgLength < 0 || st.msgLength > MAX_IN_MSG_BYTES) {
                    throw new RtmpException("Invalid RTMP message length: " + st.msgLength, false);
                }
                st.data = new ByteArrayOutputStream(Math.min(st.msgLength, 65536));
            } else if (fmt == 1) {
                int delta = readU24();
                st.msgLength = readU24();
                st.typeId = readByte();
                if (delta == 0xFFFFFF) delta = readI32BE();
                st.timestamp += delta;
                if (st.msgLength < 0 || st.msgLength > MAX_IN_MSG_BYTES) {
                    throw new RtmpException("Invalid RTMP message length: " + st.msgLength, false);
                }
                st.data = new ByteArrayOutputStream(Math.min(st.msgLength, 65536));
            } else if (fmt == 2) {
                int delta = readU24();
                if (delta == 0xFFFFFF) delta = readI32BE();
                st.timestamp += delta;
                if (st.data == null) st.data = new ByteArrayOutputStream(Math.min(st.msgLength, 65536));
            } else {
                if (st.data == null) st.data = new ByteArrayOutputStream(Math.min(st.msgLength, 65536));
            }

            int remaining = st.msgLength - st.data.size();
            int toRead = Math.min(inChunkSize, Math.max(0, remaining));
            if (toRead > 0) {
                byte[] chunk = new byte[toRead];
                readFully(chunk);
                st.data.write(chunk);
            }
            if (st.data.size() >= st.msgLength) {
                RtmpMessage msg = new RtmpMessage(st.typeId, st.timestamp, st.streamId, st.data.toByteArray());
                st.data = null;
                return msg;
            }
        }
        throw new EOFException("RTMP closed");
    }

    private int readU24() throws IOException {
        return (readByte() << 16) | (readByte() << 8) | readByte();
    }

    private int readI32BE() throws IOException {
        return (readByte() << 24) | (readByte() << 16) | (readByte() << 8) | readByte();
    }

    private int readI32LE() throws IOException {
        return readByte() | (readByte() << 8) | (readByte() << 16) | (readByte() << 24);
    }

    public String redact(String s) {
        if (s == null) return "";
        if (streamName == null || streamName.isEmpty()) return s;
        return s.replace(streamName, "***");
    }

    /** Sends FCUnpublish/deleteStream and closes the socket (call from a background thread only). */
    public void close() {
        if (closed) return;
        if (connected) {
            try {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                writeAmfString(buf, "FCUnpublish");
                writeAmfNumber(buf, 0);
                buf.write(0x05);
                writeAmfString(buf, streamName);
                sendMessage(CSID_COMMAND, 0, MSG_CMD_AMF0, streamId, buf.toByteArray());
            } catch (Throwable ignored) { }
            try {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                writeAmfString(buf, "deleteStream");
                writeAmfNumber(buf, 0);
                buf.write(0x05);
                writeAmfNumber(buf, streamId);
                sendMessage(CSID_COMMAND, 0, MSG_CMD_AMF0, streamId, buf.toByteArray());
            } catch (Throwable ignored) { }
        }
        closeImmediate();
    }

    /** Immediately marks closed and tears down the socket with zero network writes (safe from any thread). */
    public void closeImmediate() {
        closed = true;
        connected = false;
        final Socket s = socket;
        socket = null;
        in = null;
        out = null;
        Thread rt = readerThread;
        readerThread = null;
        if (rt != null) rt.interrupt();
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) { }
        }
    }

    // ------------------------------------------------------------------ AMF0 helpers

    private static void writeAmfString(ByteArrayOutputStream buf, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        buf.write(0x02);
        buf.write((b.length >> 8) & 0xFF);
        buf.write(b.length & 0xFF);
        buf.write(b, 0, b.length);
    }

    private static void writeAmfKey(ByteArrayOutputStream buf, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        buf.write((b.length >> 8) & 0xFF);
        buf.write(b.length & 0xFF);
        buf.write(b, 0, b.length);
    }

    private static void writeAmfNumber(ByteArrayOutputStream buf, double v) {
        buf.write(0x00);
        byte[] b = ByteBuffer.allocate(8).putDouble(v).array();
        buf.write(b, 0, 8);
    }

    private static void writeAmfProperty(ByteArrayOutputStream buf, String key, String val) {
        writeAmfKey(buf, key);
        writeAmfString(buf, val);
    }

    private static void writeAmfPropertyNum(ByteArrayOutputStream buf, String key, double val) {
        writeAmfKey(buf, key);
        writeAmfNumber(buf, val);
    }

    private static void writeAmfPropertyBool(ByteArrayOutputStream buf, String key, boolean val) {
        writeAmfKey(buf, key);
        buf.write(0x01);
        buf.write(val ? 1 : 0);
    }

    private static void writeAmfObjectEnd(ByteArrayOutputStream buf) {
        buf.write(0x00);
        buf.write(0x00);
        buf.write(0x09);
    }

    private static void writeInt32BE(ByteArrayOutputStream buf, int v) {
        buf.write((v >> 24) & 0xFF);
        buf.write((v >> 16) & 0xFF);
        buf.write((v >> 8) & 0xFF);
        buf.write(v & 0xFF);
    }

    private static AmfCommand parseAmfCommand(byte[] data) {
        AmfCommand cmd = new AmfCommand();
        ByteBuffer bb = ByteBuffer.wrap(data);
        try {
            Object name = readAmfValue(bb, cmd);
            if (name instanceof String) cmd.name = (String) name;
            Object tx = readAmfValue(bb, cmd);
            if (tx instanceof Number) cmd.txId = ((Number) tx).doubleValue();
            readAmfValue(bb, cmd);
            Object extra = readAmfValue(bb, cmd);
            if (extra instanceof Number) cmd.resultNumber = ((Number) extra).doubleValue();
        } catch (Throwable ignored) { }
        return cmd;
    }

    private static Object readAmfValue(ByteBuffer bb, AmfCommand cmd) {
        if (!bb.hasRemaining()) return null;
        int type = bb.get() & 0xFF;
        switch (type) {
            case 0x00: // number
                if (bb.remaining() < 8) return 0d;
                return bb.getDouble();
            case 0x01: // boolean
                return bb.hasRemaining() && bb.get() != 0;
            case 0x02: { // string
                if (bb.remaining() < 2) return "";
                int len = bb.getShort() & 0xFFFF;
                if (bb.remaining() < len) return "";
                byte[] s = new byte[len];
                bb.get(s);
                return new String(s, StandardCharsets.UTF_8);
            }
            case 0x03: // object
                readAmfObject(bb, cmd);
                return null;
            case 0x05: // null
            case 0x06: // undefined
                return null;
            case 0x08: // ecma array
                if (bb.remaining() >= 4) bb.getInt();
                readAmfObject(bb, cmd);
                return null;
            case 0x0C: { // long string
                if (bb.remaining() < 4) return "";
                int len = bb.getInt();
                if (len < 0 || bb.remaining() < len) return "";
                byte[] s = new byte[len];
                bb.get(s);
                return new String(s, StandardCharsets.UTF_8);
            }
            default:
                return null;
        }
    }

    private static void readAmfObject(ByteBuffer bb, AmfCommand cmd) {
        while (bb.remaining() >= 3) {
            int keyLen = bb.getShort() & 0xFFFF;
            if (keyLen == 0) {
                int end = bb.get() & 0xFF;
                if (end == 0x09) return;
                continue;
            }
            if (bb.remaining() < keyLen) return;
            byte[] kb = new byte[keyLen];
            bb.get(kb);
            String key = new String(kb, StandardCharsets.UTF_8);
            Object val = readAmfValue(bb, cmd);
            if (val instanceof String) {
                String sv = (String) val;
                if ("code".equals(key)) cmd.code = sv;
                else if ("level".equals(key)) cmd.level = sv;
                else if ("description".equals(key)) cmd.description = sv;
            }
        }
    }

    private static final class Target {
        final String host;
        final int port;
        final boolean tls;
        final String app;
        final String tcUrl;
        final String streamName;

        Target(String host, int port, boolean tls, String app, String tcUrl, String streamName) {
            this.host = host;
            this.port = port;
            this.tls = tls;
            this.app = app;
            this.tcUrl = tcUrl;
            this.streamName = streamName;
        }
    }

    private static final class ChunkState {
        int timestamp;
        int msgLength;
        int typeId;
        int streamId;
        ByteArrayOutputStream data;
    }

    private static final class RtmpMessage {
        final int typeId;
        final int timestamp;
        final int streamId;
        final byte[] payload;

        RtmpMessage(int typeId, int timestamp, int streamId, byte[] payload) {
            this.typeId = typeId;
            this.timestamp = timestamp;
            this.streamId = streamId;
            this.payload = payload;
        }
    }

    private static final class AmfCommand {
        String name = "";
        double txId;
        double resultNumber;
        String code = "";
        String level = "";
        String description = "";
    }
}
