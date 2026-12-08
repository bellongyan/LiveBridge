package io.livebridge.tools;

import io.livebridge.rtmp.amf.Amf0;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 测试用的 RTMP 发布器：完成握手 + connect/createStream/publish，然后把 FLV 格式的
 * 音视频 tag 按 RTMP chunk 发出去。
 *
 * <p>抽出来给多个测试工具复用（合成流、MP4 文件推流）。
 * 行为对齐 OBS / ffmpeg：某个 csid 第一条消息用 fmt=0（绝对时间戳），
 * 之后用 fmt=1（时间戳差值），装不下时用 fmt=3 续包。
 */
public final class RtmpTestPublisher implements AutoCloseable {

    private static final int HANDSHAKE_SIZE = 1536;
    public static final int CSID_COMMAND = 3;
    public static final int CSID_AUDIO = 4;
    public static final int CSID_VIDEO = 6;

    private final Socket socket;
    private final OutputStream out;
    private final int outChunkSize;

    private final Map<Integer, Long> lastTimestamps = new HashMap<>();
    private final Set<Integer> initializedStreams = new HashSet<>();
    private boolean closed;

    private RtmpTestPublisher(Socket socket, OutputStream out, int outChunkSize) {
        this.socket = socket;
        this.out = out;
        this.outChunkSize = outChunkSize;
    }

    /**
     * 建立连接并完成 publish。
     *
     * @param host       服务地址
     * @param port       RTMP 端口
     * @param app        应用名（live）
     * @param streamKey  推流密钥
     * @param chunkSize  客户端出站 chunk 大小，会先发 Set Chunk Size 告知服务端
     */
    public static RtmpTestPublisher connect(String host, int port, String app, String streamKey,
                                            int chunkSize) throws IOException {
        Socket socket = new Socket(host, port);
        socket.setTcpNoDelay(true);
        OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
        RtmpTestPublisher publisher = new RtmpTestPublisher(socket, out, chunkSize);

        publisher.handshake();
        publisher.startDrainThread();
        publisher.sendSetChunkSize(chunkSize);
        publisher.connect(host, port, app);
        // 模拟 OBS / ffmpeg：正式 publish 前会先发这两条命令
        publisher.releaseStream(streamKey);
        publisher.fcPublish(streamKey);
        publisher.createStream();
        publisher.publish(streamKey);
        return publisher;
    }

    private void releaseStream(String streamKey) throws IOException {
        sendCommand("releaseStream", 2.0, null, streamKey);
        sleep(120);
    }

    private void fcPublish(String streamKey) throws IOException {
        sendCommand("FCPublish", 3.0, null, streamKey);
        sleep(120);
    }

    public static RtmpTestPublisher connect(String host, int port, String app, String streamKey)
            throws IOException {
        return connect(host, port, app, streamKey, 4096);
    }

    /** 发送一个 FLV tag（body 不含 FLV tag header）。 */
    public void sendTag(int csid, int type, int streamId, long timestamp, byte[] payload) throws IOException {
        long previous = lastTimestamps.getOrDefault(csid, 0L);
        boolean firstMessage = !initializedStreams.contains(csid);
        int offset = 0;
        boolean firstChunk = true;
        do {
            if (firstChunk) {
                if (firstMessage) {
                    out.write(csid & 0x3F); // fmt=0
                    writeUInt24(out, (int) timestamp);
                    writeUInt24(out, payload.length);
                    out.write(type);
                    out.write(streamId & 0xFF);
                    out.write((streamId >>> 8) & 0xFF);
                    out.write((streamId >>> 16) & 0xFF);
                    out.write((streamId >>> 24) & 0xFF);
                } else {
                    out.write(0x40 | (csid & 0x3F)); // fmt=1，时间戳差值
                    writeUInt24(out, (int) Math.max(0, timestamp - previous));
                    writeUInt24(out, payload.length);
                    out.write(type);
                }
                firstChunk = false;
            } else {
                out.write(0xC0 | (csid & 0x3F)); // fmt=3
            }
            int length = Math.min(outChunkSize, payload.length - offset);
            out.write(payload, offset, length);
            offset += length;
        } while (offset < payload.length);

        initializedStreams.add(csid);
        lastTimestamps.put(csid, timestamp);
        out.flush();
    }

    /** 发送 onMetaData。 */
    public void sendMetadata(Map<String, Object> metadata) throws IOException {
        sendTag(CSID_COMMAND, 18, 1, 0, Amf0.encode("@setDataFrame", "onMetaData", metadata));
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            // 主动断流，让服务端走正常收尾（HLS 追加 ENDLIST）
            byte[] payload = Amf0.encode("deleteStream", 6.0, null, 1.0);
            sendTag(CSID_COMMAND, 20, 0, 0, payload);
            out.flush();
        } catch (IOException ignored) {
            // 连接可能已断开
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // 忽略
        }
    }

    // ------------------------------------------------------------------

    private void handshake() throws IOException {
        byte[] c0c1 = new byte[1 + HANDSHAKE_SIZE];
        c0c1[0] = 0x03;
        ThreadLocalRandom.current().nextBytes(c0c1);
        c0c1[0] = 0x03;
        for (int i = 1; i <= 8; i++) {
            c0c1[i] = 0;
        }
        out.write(c0c1);
        out.flush();

        byte[] s0s1s2 = readFully(socket.getInputStream(), 1 + HANDSHAKE_SIZE * 2);
        if (s0s1s2[0] != 0x03) {
            throw new IOException("服务端握手版本非法: " + s0s1s2[0]);
        }
        byte[] c2 = new byte[HANDSHAKE_SIZE];
        System.arraycopy(s0s1s2, 1, c2, 0, HANDSHAKE_SIZE);
        out.write(c2);
        out.flush();
    }

    private void startDrainThread() {
        Thread drain = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try {
                InputStream in = socket.getInputStream();
                while (!socket.isClosed()) {
                    if (in.read(buffer) < 0) {
                        break;
                    }
                }
            } catch (IOException ignored) {
                // 连接关闭
            }
        }, "rtmp-publish-drain");
        drain.setDaemon(true);
        drain.start();
    }

    private void sendSetChunkSize(int size) throws IOException {
        sendTag(CSID_COMMAND, 1, 0, 0, new byte[]{
                (byte) (size >>> 24), (byte) (size >>> 16), (byte) (size >>> 8), (byte) size
        });
    }

    private void connect(String host, int port, String app) throws IOException {
        Map<String, Object> commandObject = new LinkedHashMap<>();
        commandObject.put("app", app);
        commandObject.put("type", "nonprivate");
        commandObject.put("flashVer", "FMLE/3.0 (compatible; FMSc/1.0)");
        commandObject.put("tcUrl", "rtmp://" + host + ":" + port + "/" + app);
        sendCommand("connect", 1.0, commandObject);
        sleep(300);
    }

    private void createStream() throws IOException {
        sendCommand("createStream", 4.0, (Object) null);
        sleep(300);
    }

    private void publish(String streamKey) throws IOException {
        sendCommand("publish", 5.0, null, streamKey, "live");
        sleep(300);
    }

    private void sendCommand(String name, double transactionId, Object... rest) throws IOException {
        Object[] values = new Object[2 + (rest == null ? 0 : rest.length)];
        values[0] = name;
        values[1] = transactionId;
        if (rest != null) {
            System.arraycopy(rest, 0, values, 2, rest.length);
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(256);
        for (Object value : values) {
            Amf0.writeValue(buffer, value);
        }
        sendTag(CSID_COMMAND, 20, 0, 0, buffer.toByteArray());
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) {
                throw new IOException("连接被关闭");
            }
            offset += read;
        }
        return data;
    }

    private static void writeUInt24(OutputStream out, int value) throws IOException {
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
