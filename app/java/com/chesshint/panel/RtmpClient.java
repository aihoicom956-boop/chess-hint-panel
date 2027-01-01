package com.chesshint.panel;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Self-contained pure-Java RTMP/RTMPS (TLS) publisher implementing the Adobe RTMP v3 handshake,
 * chunk framing, AMF0 commands, FLV metadata, H.264 (AVC) and AAC-LC streaming.
 *
 * Compatible with TikTok Live (rtmps:// and rtmp://), YouTube Live, Twitch, and nginx-rtmp / MediaMTX
 * without requiring external libraries or Gradle dependencies.
 */
public class RtmpClient {

    private static final int OUT_CHUNK_SIZE = 4096;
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

    private Socket socket;
    private DataInputStream in;
    private BufferedOutputStream out;
    private int inChunkSize = 128;
    private int streamId = 1;
    private volatile boolean connected;
    private volatile boolean closed;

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

    /** Basic validation for RTMP/RTMPS URL + stream key input. */
    public static String validateConfig(String serverUrl, String streamKey) {
        String s = serverUrl == null ? "" : serverUrl.trim();
        String k = streamKey == null ? "" : streamKey.trim();
        if (s.isEmpty()) return "Enter your RTMP Server URL";
        if (!s.startsWith("rtmp://") && !s.startsWith("rtmps://")) {
            return "RTMP URL must start with rtmp:// or rtmps://";
        }
        if (k.isEmpty()) return "Enter your TikTok Live Stream Key";
        try {
            parseTarget(s, k);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        return "";
    }

    private static Target parseTarget(String serverUrl, String streamKey) {
        String s = serverUrl.trim();
        String k = streamKey.trim();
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
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0 && colon < hostPort.length() - 1) {
            h = hostPort.substring(0, colon);
            try {
                p = Integer.parseInt(hostPort.substring(colon + 1));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid port in RTMP URL");
            }
        } else {
            h = hostPort;
        }
        if (h.isEmpty()) throw new IllegalArgumentException("Missing host in RTMP URL");
        String tc = (isTls ? "rtmps://" : "rtmp://") + hostPort + "/" + appPath;
        return new Target(h, p, isTls, appPath, tc, k);
    }

    public boolean isConnected() {
        return connected && !closed;
    }

    /** Connects, completes RTMP handshake, creates stream, and starts live publishing. */
    public void connectAndPublish(String serverUrl, String streamKey, int timeoutMs) throws IOException {
        Target t = parseTarget(serverUrl, streamKey);
        this.host = t.host;
        this.port = t.port;
        this.tls = t.tls;
        this.app = t.app;
        this.tcUrl = t.tcUrl;
        this.streamName = t.streamName;
        this.closed = false;

        openSocket(timeoutMs);
        doHandshake();
        sendSetChunkSize(OUT_CHUNK_SIZE);

        sendConnect();
        waitForCommandResult(1, "connect");

        // Some servers (e.g. TikTok/Twitch/YouTube) expect releaseStream & FCPublish before createStream
        sendReleaseStream();
        sendFcPublish();

        sendCreateStream();
        double sid = waitForCommandResult(4, "createStream");
        this.streamId = sid > 0 ? (int) Math.round(sid) : 1;

        sendPublish();
        waitForPublishStart();

        connected = true;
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

    private void doHandshake() throws IOException {
        byte[] c1 = new byte[1536];
        new Random().nextBytes(c1);
        // timestamp = 0, zero = 0
        for (int i = 0; i < 8; i++) c1[i] = 0;
        synchronized (sendLock) {
            out.write(0x03); // C0: RTMP v3
            out.write(c1);   // C1
            out.flush();
        }
        int s0 = in.readUnsignedByte();
        if (s0 != 0x03) {
            throw new IOException("Unsupported RTMP version from server: " + s0);
        }
        byte[] s1 = new byte[1536];
        byte[] s2 = new byte[1536];
        in.readFully(s1);
        in.readFully(s2);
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
        byte[] packet = new byte[2 + audioSpecificConfig.length];
        packet[0] = (byte) 0xAF; // AAC, 44kHz, 16-bit, stereo
        packet[1] = 0x00;        // AAC sequence header
        System.arraycopy(audioSpecificConfig, 0, packet, 2, audioSpecificConfig.length);
        sendMessage(CSID_AUDIO, timestampMs, MSG_AUDIO, streamId, packet);
    }

    public void sendAacFrame(byte[] rawAac, int timestampMs) throws IOException {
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
        if (closed) throw new IOException("RTMP connection closed");
        int ts = Math.max(0, timestampMs);
        boolean extTs = ts >= 0xFFFFFF;
        int headerTs = extTs ? 0xFFFFFF : ts;
        int len = payload.length;

        synchronized (sendLock) {
            if (closed || out == null) throw new IOException("RTMP connection closed");
            // FMT 0 full 11-byte message header
            out.write(csid & 0x3F);
            out.write((headerTs >> 16) & 0xFF);
            out.write((headerTs >> 8) & 0xFF);
            out.write(headerTs & 0xFF);
            out.write((len >> 16) & 0xFF);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
            out.write(typeId & 0xFF);
            // Message stream ID is little-endian
            out.write(msgStreamId & 0xFF);
            out.write((msgStreamId >> 8) & 0xFF);
            out.write((msgStreamId >> 16) & 0xFF);
            out.write((msgStreamId >> 24) & 0xFF);
            if (extTs) {
                out.write((ts >> 24) & 0xFF);
                out.write((ts >> 16) & 0xFF);
                out.write((ts >> 8) & 0xFF);
                out.write(ts & 0xFF);
            }

            int offset = 0;
            while (offset < len) {
                int chunk = Math.min(OUT_CHUNK_SIZE, len - offset);
                out.write(payload, offset, chunk);
                offset += chunk;
                if (offset < len) {
                    out.write(0xC0 | (csid & 0x3F)); // FMT 3 continuation
                    if (extTs) {
                        out.write((ts >> 24) & 0xFF);
                        out.write((ts >> 16) & 0xFF);
                        out.write((ts >> 8) & 0xFF);
                        out.write(ts & 0xFF);
                    }
                }
            }
            out.flush();
        }
    }

    /** Drains any pending server messages (ping requests, chunk size changes) without blocking. */
    public void drainIncoming() {
        if (closed || in == null) return;
        try {
            while (in.available() > 0 && !closed) {
                RtmpMessage msg = readMessage();
                if (msg == null) break;
                handleProtocolControl(msg);
            }
        } catch (Throwable ignored) { }
    }

    private double waitForCommandResult(int expectedTx, String label) throws IOException {
        long deadline = System.currentTimeMillis() + 12000L;
        while (System.currentTimeMillis() < deadline && !closed) {
            RtmpMessage msg = readMessage();
            if (handleProtocolControl(msg)) continue;
            if (msg.typeId == MSG_CMD_AMF0) {
                AmfCommand cmd = parseAmfCommand(msg.payload);
                if ("_result".equals(cmd.name) && Math.round(cmd.txId) == expectedTx) {
                    return cmd.resultNumber;
                }
                if ("_error".equals(cmd.name) && Math.round(cmd.txId) == expectedTx) {
                    throw new IOException("RTMP " + label + " rejected"
                            + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)));
                }
            }
        }
        throw new IOException("RTMP timed out waiting for " + label);
    }

    private void waitForPublishStart() throws IOException {
        long deadline = System.currentTimeMillis() + 12000L;
        while (System.currentTimeMillis() < deadline && !closed) {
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
                        throw new IOException("Stream rejected (" + cmd.code + ")"
                                + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)));
                    }
                } else if ("_error".equals(cmd.name)) {
                    throw new IOException("RTMP publish rejected"
                            + (cmd.description.isEmpty() ? "" : ": " + redact(cmd.description)));
                }
            }
        }
        throw new IOException("Timed out waiting for RTMP publish confirmation");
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
        if (msg.typeId == MSG_USER_CONTROL && msg.payload.length >= 6) {
            int eventType = ((msg.payload[0] & 0xFF) << 8) | (msg.payload[1] & 0xFF);
            if (eventType == 6) { // Ping request
                byte[] pingData = new byte[msg.payload.length - 2];
                System.arraycopy(msg.payload, 2, pingData, 0, pingData.length);
                sendPingResponse(pingData);
            }
            return true;
        }
        return msg.typeId == MSG_ABORT || msg.typeId == MSG_ACK
                || msg.typeId == MSG_WINDOW_ACK || msg.typeId == MSG_SET_PEER_BW;
    }

    private RtmpMessage readMessage() throws IOException {
        while (!closed) {
            int b0 = in.read();
            if (b0 < 0) throw new EOFException("RTMP server closed connection");
            int fmt = (b0 >> 6) & 0x03;
            int csid = b0 & 0x3F;
            if (csid == 0) {
                csid = 64 + in.readUnsignedByte();
            } else if (csid == 1) {
                csid = 64 + in.readUnsignedByte() + (in.readUnsignedByte() << 8);
            }
            ChunkState st = inChunks.get(csid);
            if (st == null) {
                st = new ChunkState();
                inChunks.put(csid, st);
            }
            if (fmt == 0) {
                st.timestamp = readU24();
                st.msgLength = readU24();
                st.typeId = in.readUnsignedByte();
                st.streamId = readI32LE();
                if (st.timestamp == 0xFFFFFF) st.timestamp = in.readInt();
                st.data = new ByteArrayOutputStream(st.msgLength);
            } else if (fmt == 1) {
                int delta = readU24();
                st.msgLength = readU24();
                st.typeId = in.readUnsignedByte();
                if (delta == 0xFFFFFF) delta = in.readInt();
                st.timestamp += delta;
                st.data = new ByteArrayOutputStream(st.msgLength);
            } else if (fmt == 2) {
                int delta = readU24();
                if (delta == 0xFFFFFF) delta = in.readInt();
                st.timestamp += delta;
                if (st.data == null) st.data = new ByteArrayOutputStream(st.msgLength);
            } else {
                if (st.data == null) st.data = new ByteArrayOutputStream(st.msgLength);
            }

            int remaining = st.msgLength - st.data.size();
            int toRead = Math.min(inChunkSize, Math.max(0, remaining));
            if (toRead > 0) {
                byte[] chunk = new byte[toRead];
                in.readFully(chunk);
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
        return (in.readUnsignedByte() << 16) | (in.readUnsignedByte() << 8) | in.readUnsignedByte();
    }

    private int readI32LE() throws IOException {
        return in.readUnsignedByte()
                | (in.readUnsignedByte() << 8)
                | (in.readUnsignedByte() << 16)
                | (in.readUnsignedByte() << 24);
    }

    public String redact(String s) {
        if (s == null || streamName == null || streamName.isEmpty()) return s == null ? "" : s;
        return s.replace(streamName, "***");
    }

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
        closed = true;
        connected = false;
        try { if (socket != null) socket.close(); } catch (Throwable ignored) { }
        socket = null;
        in = null;
        out = null;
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
            readAmfValue(bb, cmd); // command object (often null or props)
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
