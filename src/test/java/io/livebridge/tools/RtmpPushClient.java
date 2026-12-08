package io.livebridge.tools;

import io.livebridge.rtmp.amf.Amf0;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 极简 RTMP 推流客户端（仅测试用，位于 test 源码目录）。
 *
 * <p>用途：在没有 ffmpeg / OBS 的环境下验证整条链路——握手、chunk 拆包、AMF0 命令、
 * 媒体包转发、HTTP-FLV 封装与 HLS 切片是否正常。
 *
 * <p>注意：它推送的是"结构合法但内容随机"的 H.264/AAC 数据，可以验证协议与封装，
 * <b>但不能用于真实画面播放</b>；真实推流请用下面的 ffmpeg 命令：
 * <pre>
 * ffmpeg -re -f lavfi -i testsrc2=size=1280x720:rate=30 -f lavfi -i sine=frequency=440 \
 *   -c:v libx264 -preset veryfast -tune zerolatency -g 60 -keyint_min 60 -pix_fmt yuv420p \
 *   -c:a aac -b:a 128k -f flv rtmp://localhost:1935/live/{stream_key}
 * </pre>
 *
 * <p>运行方式：
 * <pre>
 * mvn -q test-compile
 * mvn -q exec:java -Dexec.classpathScope=test \
 *   -Dexec.mainClass=io.livebridge.tools.RtmpPushClient \
 *   -Dexec.args="--key=YOUR_STREAM_KEY --seconds=20"
 * </pre>
 */
public final class RtmpPushClient {

    private static final int HANDSHAKE_SIZE = 1536;
    private static final int VIDEO_CHUNK_STREAM = 6;
    private static final int AUDIO_CHUNK_STREAM = 4;
    private static final int COMMAND_CHUNK_STREAM = 3;

    private final String host;
    private final int port;
    private final String app;
    private final String streamKey;

    /** 客户端 -> 服务端使用的 chunk 大小（会先发 Set Chunk Size 通知服务端）。 */
    private int outChunkSize = 4096;

    private OutputStream out;
    private Socket socket;
    private long videoTs;
    private long audioTs;
    /** 每个 chunk stream 上一次的时间戳，用于生成 fmt=1 的差值。 */
    private final java.util.Map<Integer, Long> lastTimestamps = new java.util.HashMap<>();
    private final java.util.Set<Integer> initializedChunkStreams = new java.util.HashSet<>();

    private RtmpPushClient(String host, int port, String app, String streamKey) {
        this.host = host;
        this.port = port;
        this.app = app;
        this.streamKey = streamKey;
    }

    public static void main(String[] args) throws Exception {
        String host = "127.0.0.1";
        int port = 1935;
        String app = "live";
        String key = null;
        int seconds = 20;
        int fps = 30;
        for (String arg : args) {
            String[] kv = arg.split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            switch (kv[0]) {
                case "--host" -> host = kv[1];
                case "--port" -> port = Integer.parseInt(kv[1]);
                case "--app" -> app = kv[1];
                case "--key" -> key = kv[1];
                case "--seconds" -> seconds = Integer.parseInt(kv[1]);
                case "--fps" -> fps = Integer.parseInt(kv[1]);
                default -> {
                }
            }
        }
        if (key == null) {
            System.err.println("必须指定 --key=STREAM_KEY");
            System.exit(2);
        }
        RtmpPushClient client = new RtmpPushClient(host, port, app, key);
        client.run(seconds, fps);
    }

    private void run(int seconds, int fps) throws Exception {
        socket = new Socket(host, port);
        socket.setTcpNoDelay(true);
        out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);

        handshake();
        startDrainThread();

        sendSetChunkSize(outChunkSize);
        connect();
        createStream();
        publish();

        long frameIntervalMs = Math.max(1, 1000 / fps);
        long totalFrames = (long) seconds * 1000 / frameIntervalMs;
        System.out.printf("开始推流 key=%s 时长=%ds 帧率=%dfps%n", streamKey, seconds, fps);

        sendVideoSequenceHeader();
        sendAudioSequenceHeader();
        sendMetadata();

        long start = System.currentTimeMillis();
        for (long i = 0; i < totalFrames; i++) {
            boolean keyframe = i % (fps * 2) == 0; // 每 2 秒一个关键帧
            videoTs = i * frameIntervalMs;
            sendVideoFrame(keyframe, videoTs);
            if (i % 2 == 0) {
                audioTs = videoTs;
                sendAudioFrame(audioTs);
            }
            long target = start + (i + 1) * frameIntervalMs;
            long sleep = target - System.currentTimeMillis();
            if (sleep > 0) {
                Thread.sleep(sleep);
            }
        }
        // 优雅结束：发 deleteStream 再关闭
        sendCommand("deleteStream", 4.0, null, 1.0);
        out.flush();
        Thread.sleep(200);
        socket.close();
        System.out.println("推流结束");
    }

    // ------------------------------------------------------------------
    // 握手
    // ------------------------------------------------------------------

    private void handshake() throws IOException {
        byte[] c0c1 = new byte[1 + HANDSHAKE_SIZE];
        c0c1[0] = 0x03;
        ThreadLocalRandom.current().nextBytes(c0c1);
        c0c1[0] = 0x03;
        // time = 0, zero = 0
        for (int i = 1; i <= 8; i++) {
            c0c1[i] = 0;
        }
        out.write(c0c1);
        out.flush();

        InputStream in = socket.getInputStream();
        byte[] s0s1s2 = readFully(in, 1 + HANDSHAKE_SIZE * 2);
        if (s0s1s2[0] != 0x03) {
            throw new IOException("服务端握手版本非法: " + s0s1s2[0]);
        }
        // C2：回显 S1
        byte[] c2 = new byte[HANDSHAKE_SIZE];
        System.arraycopy(s0s1s2, 1, c2, 0, HANDSHAKE_SIZE);
        out.write(c2);
        out.flush();
        System.out.println("握手完成");
    }

    private void startDrainThread() {
        Thread drain = new Thread(() -> {
            byte[] buffer = new byte[8192];
            try {
                InputStream in = socket.getInputStream();
                while (!socket.isClosed()) {
                    int read = in.read(buffer);
                    if (read < 0) {
                        break;
                    }
                }
            } catch (IOException ignored) {
                // 连接关闭
            }
        }, "rtmp-push-drain");
        drain.setDaemon(true);
        drain.start();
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

    // ------------------------------------------------------------------
    // 命令
    // ------------------------------------------------------------------

    private void connect() throws IOException {
        Map<String, Object> commandObject = new LinkedHashMap<>();
        commandObject.put("app", app);
        commandObject.put("type", "nonprivate");
        commandObject.put("flashVer", "FMLE/3.0 (compatible; FMSc/1.0)");
        commandObject.put("tcUrl", "rtmp://" + host + ":" + port + "/" + app);
        sendCommand("connect", 1.0, commandObject);
        sleep(300);
    }

    private void createStream() throws IOException {
        sendCommand("createStream", 2.0, (Object) null);
        sleep(300);
    }

    private void publish() throws IOException {
        sendCommand("publish", 3.0, null, streamKey, "live");
        sleep(300);
    }

    private void sendCommand(String name, double transactionId, Object... rest) throws IOException {
        Object[] values = new Object[2 + (rest == null ? 0 : rest.length)];
        values[0] = name;
        values[1] = transactionId;
        if (rest != null) {
            System.arraycopy(rest, 0, values, 2, rest.length);
        }
        writeMessage(COMMAND_CHUNK_STREAM, 20, 0, Amf0.encode(values));
    }

    private void sendSetChunkSize(int size) throws IOException {
        writeMessage(COMMAND_CHUNK_STREAM, 1, 0, new byte[]{
                (byte) (size >>> 24), (byte) (size >>> 16), (byte) (size >>> 8), (byte) size
        });
        out.flush();
    }

    // ------------------------------------------------------------------
    // 媒体
    // ------------------------------------------------------------------

    private void sendVideoSequenceHeader() throws IOException {
        byte[] sps = {(byte) 0x67, 0x42, (byte) 0xC0, 0x1F, (byte) 0xDA, 0x01, (byte) 0xE0, 0x08,
                (byte) 0x9F, (byte) 0x97, 0x01, 0x01, 0x01, 0x02};
        byte[] pps = {(byte) 0x68, (byte) 0xCE, 0x3C, (byte) 0x80};

        ByteArrayOutputStream record = new ByteArrayOutputStream();
        record.write(0x01);           // configurationVersion
        record.write(0x42);           // AVCProfileIndication
        record.write(0xC0);           // profile_compatibility
        record.write(0x1F);           // AVCLevelIndication
        record.write(0xFF);           // lengthSizeMinusOne = 3
        record.write(0xE1);           // numOfSPS = 1
        record.write(sps.length >>> 8);
        record.write(sps.length & 0xFF);
        record.writeBytes(sps);
        record.write(0x01);           // numOfPPS = 1
        record.write(pps.length >>> 8);
        record.write(pps.length & 0xFF);
        record.writeBytes(pps);

        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(0x17);          // keyframe + AVC
        payload.write(0x00);          // AVCPacketType = sequence header
        payload.write(0x00);
        payload.write(0x00);
        payload.write(0x00);
        payload.writeBytes(record.toByteArray());
        writeMessage(VIDEO_CHUNK_STREAM, 9, 1, payload.toByteArray());
        out.flush();
    }

    private void sendAudioSequenceHeader() throws IOException {
        // AAC-LC, 44.1kHz, 立体声 -> 0x12 0x10
        writeMessage(AUDIO_CHUNK_STREAM, 8, 1, new byte[]{(byte) 0xAF, 0x00, 0x12, 0x10});
        out.flush();
    }

    private void sendMetadata() throws IOException {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("width", 1280.0);
        metadata.put("height", 720.0);
        metadata.put("framerate", 30.0);
        metadata.put("videocodecid", 7.0);
        metadata.put("audiocodecid", 10.0);
        metadata.put("audiosamplerate", 44100.0);
        metadata.put("stereo", true);
        metadata.put("encoder", "LiveBridge RtmpPushClient");
        writeMessage(COMMAND_CHUNK_STREAM, 18, 1, Amf0.encode("@setDataFrame", "onMetaData", metadata));
        out.flush();
    }

    private void sendVideoFrame(boolean keyframe, long timestampMs) throws IOException {
        int bodySize = keyframe ? 12000 : 3000;
        byte[] nalu = new byte[bodySize];
        ThreadLocalRandom.current().nextBytes(nalu);
        nalu[0] = (byte) (keyframe ? 0x65 : 0x41); // IDR / non-IDR slice

        ByteArrayOutputStream payload = new ByteArrayOutputStream(bodySize + 16);
        payload.write(keyframe ? 0x17 : 0x27);
        payload.write(0x01); // AVCPacketType = NALU
        payload.write(0x00); // composition time = 0
        payload.write(0x00);
        payload.write(0x00);
        payload.write(nalu.length >>> 24);
        payload.write((nalu.length >>> 16) & 0xFF);
        payload.write((nalu.length >>> 8) & 0xFF);
        payload.write(nalu.length & 0xFF);
        payload.writeBytes(nalu);
        writeMessage(VIDEO_CHUNK_STREAM, 9, 1, payload.toByteArray());
    }

    private void sendAudioFrame(long timestampMs) throws IOException {
        byte[] raw = new byte[320];
        ThreadLocalRandom.current().nextBytes(raw);
        ByteArrayOutputStream payload = new ByteArrayOutputStream(raw.length + 2);
        payload.write(0xAF);
        payload.write(0x01); // AACPacketType = raw
        payload.writeBytes(raw);
        writeMessage(AUDIO_CHUNK_STREAM, 8, 1, payload.toByteArray());
    }

    // ------------------------------------------------------------------
    // chunk 编码
    // ------------------------------------------------------------------

    /**
     * 按 RTMP 规范把一个消息切成 chunk 写出，模拟 OBS / ffmpeg 的真实行为：
     * <ul>
     *   <li>某个 csid 上的<b>第一条</b>消息用 fmt=0（绝对时间戳 + 长度 + 类型 + 消息流 ID）；</li>
     *   <li>之后的每条消息用 fmt=1（<b>时间戳差值</b> + 长度 + 类型），消息流 ID 复用；</li>
     *   <li>一条消息装不下时，后续 chunk 用 fmt=3 续传。</li>
     * </ul>
     * 这样能真实覆盖服务端 chunk 解码器"增量时间戳累加"这条最容易写错的路径。
     */
    private void writeMessage(int csid, int type, int streamId, byte[] payload) throws IOException {
        long timestamp = switch (type) {
            case 9 -> videoTs;
            case 8 -> audioTs;
            default -> 0;
        };
        boolean firstMessageOnStream = !initializedChunkStreams.contains(csid);
        long previousTimestamp = lastTimestamps.getOrDefault(csid, 0L);
        int offset = 0;
        boolean firstChunk = true;
        do {
            if (firstChunk) {
                if (firstMessageOnStream) {
                    out.write(csid & 0x3F); // fmt=0
                    writeUInt24(out, (int) timestamp);
                    writeUInt24(out, payload.length);
                    out.write(type);
                    out.write(streamId & 0xFF);
                    out.write((streamId >>> 8) & 0xFF);
                    out.write((streamId >>> 16) & 0xFF);
                    out.write((streamId >>> 24) & 0xFF);
                } else {
                    out.write(0x40 | (csid & 0x3F)); // fmt=1，时间戳以差值形式给出
                    writeUInt24(out, (int) Math.max(0, timestamp - previousTimestamp));
                    writeUInt24(out, payload.length);
                    out.write(type);
                }
                firstChunk = false;
            } else {
                out.write(0xC0 | (csid & 0x3F)); // fmt=3 续包
            }
            int length = Math.min(outChunkSize, payload.length - offset);
            out.write(payload, offset, length);
            offset += length;
        } while (offset < payload.length);

        initializedChunkStreams.add(csid);
        lastTimestamps.put(csid, timestamp);
        // 视频/音频消息逐帧 flush，模拟实时推流
        if (type == 8 || type == 9) {
            out.flush();
        }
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
