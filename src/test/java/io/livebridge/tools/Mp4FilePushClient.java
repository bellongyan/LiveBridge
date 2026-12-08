package io.livebridge.tools;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把本地 MP4 文件当作直播源推到 LiveBridge（仅测试用，位于 test 源码目录）。
 *
 * <p>用途：机器上没有 ffmpeg / OBS 时，用一段真实视频验证播放链路。
 * MP4 里的 H.264 样本本身就是「长度前缀 + NALU」，AAC 是裸帧，正是 RTMP / FLV 需要的格式，
 * 所以这里只做<b>解封装</b>，不转码：
 *
 * <pre>
 * moov/trak/mdia/minf/stbl
 *   ├─ stsd  → avcC（SPS/PPS）/ esds（AudioSpecificConfig）
 *   ├─ stts  → 每帧解码时长   ┐
 *   ├─ ctts  → B 帧显示偏移   ├→ 逐帧 DTS / PTS
 *   ├─ stsz  → 每帧字节数     │
 *   ├─ stsc  → 每个 chunk 帧数 │
 *   └─ stco  → chunk 偏移     ┘
 * </pre>
 *
 * <p>运行：
 * <pre>
 * java -cp "target/classes;target/test-classes;$(cat cp.txt)" \
 *   io.livebridge.tools.Mp4FilePushClient --file=video.mp4 --key=cam01
 * </pre>
 */
public final class Mp4FilePushClient {

    public static void main(String[] args) throws Exception {
        String file = null;
        String key = null;
        String host = "127.0.0.1";
        int port = 1935;
        String app = "live";
        boolean loop = true;
        double speed = 1.0;
        String transport = "rtmp";
        for (String arg : args) {
            String[] kv = arg.split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            switch (kv[0]) {
                case "--file" -> file = kv[1];
                case "--key" -> key = kv[1];
                case "--host" -> host = kv[1];
                case "--port" -> port = Integer.parseInt(kv[1]);
                case "--app" -> app = kv[1];
                case "--loop" -> loop = Boolean.parseBoolean(kv[1]);
                case "--speed" -> speed = Double.parseDouble(kv[1]);
                case "--transport" -> transport = kv[1];
                default -> {
                }
            }
        }
        if (file == null || key == null) {
            System.err.println("用法: Mp4FilePushClient --file=<mp4> --key=<stream_key> [--loop=true] [--speed=1.0]");
            System.exit(2);
        }

        Mp4File mp4 = Mp4File.parse(Path.of(file));
        System.out.printf("解析完成: %s | 视频: %s | 音频: %s | 时长: %.1fs%n",
                file,
                mp4.video != null ? mp4.video.describe() : "无",
                mp4.audio != null ? mp4.audio.describe() : "无",
                mp4.durationMs / 1000.0);

        if ("ws".equalsIgnoreCase(transport)) {
            // WebSocket 通道走 HTTP 端口（默认 8080），--port 需要相应调整
            String url = "ws://" + host + ":" + port + "/ws/publish/" + key;
            WsTagSink sink = WsTagSink.connect(url);
            try (sink) {
                System.out.println("已连接，开始推流: " + url);
                mp4.push(sink, loop, speed);
            }
        } else {
            RtmpTestPublisher publisher = RtmpTestPublisher.connect(host, port, app, key);
            try (publisher) {
                System.out.println("已连接，开始推流: rtmp://" + host + ":" + port + "/" + app + "/" + key);
                TagSink sink = (tagType, timestamp, body) -> publisher.sendTag(
                        tagType == 9 ? RtmpTestPublisher.CSID_VIDEO
                                : tagType == 8 ? RtmpTestPublisher.CSID_AUDIO
                                : RtmpTestPublisher.CSID_COMMAND,
                        tagType, 1, timestamp, body);
                mp4.push(sink, loop, speed);
            }
        }
        System.out.println("推流结束");
    }

    // ==================================================================
    // 数据结构
    // ==================================================================

    /** 一帧。 */
    record Sample(long offset, int size, long dtsMs, long ctsMs, boolean keyframe) {
    }

    /** 一条轨道。 */
    static final class Track {
        String handler;
        int timescale;
        byte[] config;
        int width;
        int height;
        int channels;
        int sampleRate;
        final List<Sample> samples = new ArrayList<>();

        String describe() {
            if ("vide".equals(handler)) {
                return width + "x" + height + " H.264, " + samples.size() + " 帧";
            }
            return channels + "ch " + sampleRate + "Hz AAC, " + samples.size() + " 帧";
        }
    }

    /** 解析后的 MP4。 */
    static final class Mp4File {

        private final byte[] data;
        Track video;
        Track audio;
        long durationMs;

        private Mp4File(byte[] data) {
            this.data = data;
        }

        static Mp4File parse(Path path) throws IOException {
            byte[] data = Files.readAllBytes(path);
            if (data.length > 512 * 1024 * 1024) {
                throw new IOException("文件过大（>512MB），本工具只适合小样片");
            }
            ByteBuffer buf = ByteBuffer.wrap(data);
            int moovStart = -1;
            int moovEnd = -1;
            for (Box box : boxes(buf, 0, data.length)) {
                if ("moov".equals(box.type)) {
                    moovStart = box.payloadStart;
                    moovEnd = box.end;
                    break;
                }
            }
            if (moovStart < 0) {
                throw new IOException("找不到 moov：可能不是标准 MP4（fragmented MP4 暂不支持）");
            }

            Mp4File file = new Mp4File(data);
            for (Box trak : boxes(buf, moovStart, moovEnd)) {
                if (!"trak".equals(trak.type)) {
                    continue;
                }
                Track track = parseTrack(buf, trak.payloadStart, trak.end);
                if (track == null) {
                    continue;
                }
                if ("vide".equals(track.handler)) {
                    file.video = track;
                } else if ("soun".equals(track.handler)) {
                    file.audio = track;
                }
            }
            if (file.video == null && file.audio == null) {
                throw new IOException("没有找到可用的音视频轨道");
            }
            long maxMs = 0;
            for (Track track : new Track[]{file.video, file.audio}) {
                if (track != null && !track.samples.isEmpty()) {
                    maxMs = Math.max(maxMs, track.samples.get(track.samples.size() - 1).dtsMs());
                }
            }
            file.durationMs = maxMs;
            return file;
        }

        // --------------------------------------------------------------
        // 结构解析
        // --------------------------------------------------------------

        private static Track parseTrack(ByteBuffer buf, int start, int end) {
            int mdiaStart = -1;
            int mdiaEnd = -1;
            for (Box box : boxes(buf, start, end)) {
                if ("mdia".equals(box.type)) {
                    mdiaStart = box.payloadStart;
                    mdiaEnd = box.end;
                    break;
                }
            }
            if (mdiaStart < 0) {
                return null;
            }
            Track track = new Track();
            int stblStart = -1;
            int stblEnd = -1;
            for (Box box : boxes(buf, mdiaStart, mdiaEnd)) {
                switch (box.type) {
                    case "mdhd" -> track.timescale = readTimescale(buf, box.payloadStart);
                    case "hdlr" -> track.handler = type(buf, box.payloadStart + 8);
                    case "minf" -> {
                        for (Box inner : boxes(buf, box.payloadStart, box.end)) {
                            if ("stbl".equals(inner.type)) {
                                stblStart = inner.payloadStart;
                                stblEnd = inner.end;
                                break;
                            }
                        }
                    }
                    default -> {
                    }
                }
            }
            if (stblStart < 0 || track.handler == null || track.timescale <= 0) {
                return null;
            }
            parseSampleTable(buf, stblStart, stblEnd, track);
            return track.samples.isEmpty() ? null : track;
        }

        private static void parseSampleTable(ByteBuffer buf, int start, int end, Track track) {
            int[] sizes = null;
            int sampleCount = 0;
            List<int[]> sttsEntries = new ArrayList<>();
            List<int[]> cttsEntries = new ArrayList<>();
            int cttsVersion = 0;
            int[] stscFirstChunk = new int[0];
            int[] stscPerChunk = new int[0];
            long[] chunkOffsets = new long[0];
            List<Integer> syncNumbers = null;

            for (Box box : boxes(buf, start, end)) {
                switch (box.type) {
                    case "stsd" -> parseSampleDescription(buf, box.payloadStart, box.end, track);
                    case "stsz" -> {
                        int p = box.payloadStart + 4;
                        int constantSize = buf.getInt(p);
                        sampleCount = buf.getInt(p + 4);
                        sizes = new int[sampleCount];
                        if (constantSize != 0) {
                            Arrays.fill(sizes, constantSize);
                        } else {
                            int q = p + 8;
                            for (int i = 0; i < sampleCount; i++) {
                                sizes[i] = buf.getInt(q + i * 4);
                            }
                        }
                    }
                    case "stts" -> {
                        int p = box.payloadStart + 4;
                        int entries = buf.getInt(p);
                        for (int i = 0; i < entries; i++) {
                            sttsEntries.add(new int[]{buf.getInt(p + 4 + i * 8), buf.getInt(p + 8 + i * 8)});
                        }
                    }
                    case "ctts" -> {
                        cttsVersion = buf.get(box.payloadStart) & 0xFF;
                        int p = box.payloadStart + 4;
                        int entries = buf.getInt(p);
                        for (int i = 0; i < entries; i++) {
                            cttsEntries.add(new int[]{buf.getInt(p + 4 + i * 8), buf.getInt(p + 8 + i * 8)});
                        }
                    }
                    case "stsc" -> {
                        int p = box.payloadStart + 4;
                        int entries = buf.getInt(p);
                        stscFirstChunk = new int[entries];
                        stscPerChunk = new int[entries];
                        for (int i = 0; i < entries; i++) {
                            stscFirstChunk[i] = buf.getInt(p + 4 + i * 12);
                            stscPerChunk[i] = buf.getInt(p + 8 + i * 12);
                        }
                    }
                    case "stco" -> {
                        int p = box.payloadStart + 4;
                        int entries = buf.getInt(p);
                        chunkOffsets = new long[entries];
                        for (int i = 0; i < entries; i++) {
                            chunkOffsets[i] = buf.getInt(p + 4 + i * 4) & 0xFFFFFFFFL;
                        }
                    }
                    case "co64" -> {
                        int p = box.payloadStart + 4;
                        int entries = buf.getInt(p);
                        chunkOffsets = new long[entries];
                        for (int i = 0; i < entries; i++) {
                            chunkOffsets[i] = buf.getLong(p + 4 + i * 8);
                        }
                    }
                    case "stss" -> {
                        int p = box.payloadStart + 4;
                        int entries = buf.getInt(p);
                        syncNumbers = new ArrayList<>(entries);
                        for (int i = 0; i < entries; i++) {
                            syncNumbers.add(buf.getInt(p + 4 + i * 4));
                        }
                    }
                    default -> {
                    }
                }
            }

            if (sizes == null || sampleCount == 0 || chunkOffsets.length == 0 || stscFirstChunk.length == 0) {
                return;
            }

            long[] dtsDeltas = new long[sampleCount];
            expand(sttsEntries, dtsDeltas, Math.max(1, track.timescale / 25));
            long[] ctsOffsets = new long[sampleCount];
            expand(cttsEntries, ctsOffsets, 0);
            if (cttsVersion != 1) {
                // 版本 0 是无符号偏移，但极少出现超过 2^31 的情况，按无符号处理即可
                for (int i = 0; i < ctsOffsets.length; i++) {
                    ctsOffsets[i] = ctsOffsets[i] & 0xFFFFFFFFL;
                }
            }
            boolean[] syncSamples = null;
            if (syncNumbers != null) {
                syncSamples = new boolean[sampleCount + 1];
                for (int number : syncNumbers) {
                    if (number >= 1 && number <= sampleCount) {
                        syncSamples[number] = true;
                    }
                }
            }

            int sampleIndex = 0;
            long dts = 0;
            for (int chunk = 1; chunk <= chunkOffsets.length && sampleIndex < sampleCount; chunk++) {
                int perChunk = samplesPerChunk(stscFirstChunk, stscPerChunk, chunk);
                long offset = chunkOffsets[chunk - 1];
                for (int i = 0; i < perChunk && sampleIndex < sampleCount; i++) {
                    int size = sizes[sampleIndex];
                    boolean keyframe = syncSamples != null
                            ? syncSamples[sampleIndex + 1]
                            : "vide".equals(track.handler) && containsIdr(buf, (int) offset, size);
                    long dtsCount = dts;
                    long ctsCount = ctsOffsets[sampleIndex];
                    track.samples.add(new Sample(offset, size,
                            dtsCount * 1000 / track.timescale,
                            ctsCount * 1000 / track.timescale,
                            keyframe));
                    offset += size;
                    dts += dtsDeltas[sampleIndex];
                    sampleIndex++;
                }
            }
        }

        private static void expand(List<int[]> entries, long[] target, long fallback) {
            int index = 0;
            for (int[] entry : entries) {
                for (int i = 0; i < entry[0] && index < target.length; i++) {
                    target[index++] = entry[1];
                }
            }
            while (index < target.length) {
                target[index++] = fallback;
            }
        }

        private static int samplesPerChunk(int[] firstChunk, int[] perChunk, int chunk) {
            int result = perChunk.length == 0 ? 0 : perChunk[0];
            for (int i = 0; i < firstChunk.length; i++) {
                if (firstChunk[i] <= chunk) {
                    result = perChunk[i];
                } else {
                    break;
                }
            }
            return result;
        }

        private static void parseSampleDescription(ByteBuffer buf, int start, int end, Track track) {
            for (Box entry : boxes(buf, start + 8, end)) {
                if ("avc1".equals(entry.type) || "avc3".equals(entry.type)) {
                    track.width = buf.getShort(entry.payloadStart + 24) & 0xFFFF;
                    track.height = buf.getShort(entry.payloadStart + 26) & 0xFFFF;
                    for (Box child : boxes(buf, entry.payloadStart + 78, entry.end)) {
                        if ("avcC".equals(child.type)) {
                            track.config = slice(buf, child.payloadStart, child.end);
                        }
                    }
                } else if ("mp4a".equals(entry.type)) {
                    track.channels = buf.getShort(entry.payloadStart + 16) & 0xFFFF;
                    track.sampleRate = buf.getInt(entry.payloadStart + 24) >>> 16;
                    for (Box child : boxes(buf, entry.payloadStart + 28, entry.end)) {
                        if ("esds".equals(child.type)) {
                            track.config = parseEsds(buf, child.payloadStart, child.end);
                        }
                    }
                }
            }
        }

        /** 从 esds 里取出 AudioSpecificConfig（DecoderSpecificInfo，tag 0x05）。 */
        private static byte[] parseEsds(ByteBuffer buf, int start, int end) {
            int[] cursor = {start + 4};
            Tag es = readTag(buf, cursor, end);
            if (es == null) {
                return null;
            }
            int q = es.payloadStart + 2;
            int flags = buf.get(q) & 0xFF;
            q += 1;
            if ((flags & 0x80) != 0) {
                q += 2;
            }
            if ((flags & 0x40) != 0) {
                q += 1 + (buf.get(q) & 0xFF);
            }
            if ((flags & 0x20) != 0) {
                q += 2;
            }
            int[] cursor2 = {q};
            Tag decoderConfig = readTag(buf, cursor2, end);
            if (decoderConfig == null) {
                return null;
            }
            int[] cursor3 = {decoderConfig.payloadStart + 13};
            Tag specific = readTag(buf, cursor3, end);
            return specific == null ? null : slice(buf, specific.payloadStart, specific.payloadStart + specific.length);
        }

        private record Tag(int tag, int payloadStart, int length) {
        }

        private static Tag readTag(ByteBuffer buf, int[] cursor, int limit) {
            int p = cursor[0];
            if (p >= limit) {
                return null;
            }
            int tag = buf.get(p) & 0xFF;
            p++;
            int length = 0;
            for (int i = 0; i < 4 && p < limit; i++) {
                int b = buf.get(p++) & 0xFF;
                length = (length << 7) | (b & 0x7F);
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            if (p + length > limit) {
                return null;
            }
            cursor[0] = p + length;
            return new Tag(tag, p, length);
        }

        private static int readTimescale(ByteBuffer buf, int start) {
            int version = buf.get(start) & 0xFF;
            return version == 1 ? buf.getInt(start + 20) : buf.getInt(start + 12);
        }

        /** 判断一个 AVCC 样本里是否含 IDR（nal_unit_type = 5）。 */
        private static boolean containsIdr(ByteBuffer buf, int offset, int size) {
            int p = offset;
            int end = offset + size;
            while (p + 4 <= end) {
                int length = buf.getInt(p);
                p += 4;
                if (length <= 0 || p + length > end) {
                    return false;
                }
                if ((buf.get(p) & 0x1F) == 5) {
                    return true;
                }
                p += length;
            }
            return false;
        }

        // --------------------------------------------------------------
        // 推送
        // --------------------------------------------------------------

        private record Frame(boolean video, long dtsMs, byte[] payload) {
        }

        void push(TagSink sink, boolean loop, double speed) throws Exception {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("duration", 0.0);
            metadata.put("width", video != null ? (double) video.width : 0.0);
            metadata.put("height", video != null ? (double) video.height : 0.0);
            metadata.put("videocodecid", 7.0);
            metadata.put("audiocodecid", audio != null ? 10.0 : 0.0);
            if (audio != null) {
                metadata.put("audiosamplerate", (double) audio.sampleRate);
                metadata.put("stereo", audio.channels > 1);
            }
            metadata.put("encoder", "LiveBridge Mp4FilePushClient");
            sink.send(18, 0, io.livebridge.rtmp.amf.Amf0.encode("@setDataFrame", "onMetaData", metadata));

            // 序列头：avcC 与 AudioSpecificConfig 都要先发，客户端才能解码
            if (video != null && video.config != null) {
                sink.send(9, 0, videoConfigTag(video.config));
            }
            if (audio != null && audio.config != null) {
                sink.send(8, 0, audioConfigTag(audio.config));
            }

            long loopOffset = 0;
            int round = 0;
            while (true) {
                round++;
                long startedAt = System.currentTimeMillis();
                List<Frame> frames = merge(loopOffset);
                for (Frame frame : frames) {
                    // 节拍要按「本轮内的相对时间」算：frame.dtsMs 含跨轮累计偏移，
                    // 直接拿它当相对时间会让每轮开头空等一个片长
                    long relativeMs = frame.dtsMs - loopOffset;
                    long target = startedAt + (long) (relativeMs / speed);
                    long wait = target - System.currentTimeMillis();
                    if (wait > 0) {
                        Thread.sleep(wait);
                    }
                    sink.send(frame.video ? 9 : 8, frame.dtsMs, frame.payload);
                }
                System.out.printf("第 %d 轮推送完成（%d 帧）%n", round, frames.size());
                if (!loop) {
                    return;
                }
                loopOffset = durationMs + 40;
            }
        }

        /** 把音视频帧按 DTS 归并成一条时间轴。 */
        private List<Frame> merge(long offset) {
            List<Frame> frames = new ArrayList<>();
            int i = 0;
            int j = 0;
            while ((video != null && i < video.samples.size()) || (audio != null && j < audio.samples.size())) {
                boolean takeVideo;
                if (video == null || i >= video.samples.size()) {
                    takeVideo = false;
                } else if (audio == null || j >= audio.samples.size()) {
                    takeVideo = true;
                } else {
                    takeVideo = video.samples.get(i).dtsMs() <= audio.samples.get(j).dtsMs();
                }
                if (takeVideo) {
                    Sample sample = video.samples.get(i++);
                    frames.add(new Frame(true, sample.dtsMs() + offset, videoTag(sample)));
                } else {
                    Sample sample = audio.samples.get(j++);
                    frames.add(new Frame(false, sample.dtsMs() + offset, audioTag(sample)));
                }
            }
            return frames;
        }

        /** FLV 视频 tag：frametype|codecid + AVCPacketType=1 + compositionTime(3B) + AVCC 样本。 */
        private byte[] videoTag(Sample sample) {
            byte[] out = new byte[5 + sample.size()];
            out[0] = (byte) (sample.keyframe ? 0x17 : 0x27);
            out[1] = 0x01;
            int cts = (int) sample.ctsMs();
            out[2] = (byte) (cts >> 16);
            out[3] = (byte) (cts >> 8);
            out[4] = (byte) cts;
            System.arraycopy(data, (int) sample.offset(), out, 5, sample.size());
            return out;
        }

        /** FLV 音频 tag：0xAF + AACPacketType=1 + 裸 AAC 帧。 */
        private byte[] audioTag(Sample sample) {
            byte[] out = new byte[2 + sample.size()];
            out[0] = (byte) 0xAF;
            out[1] = 0x01;
            System.arraycopy(data, (int) sample.offset(), out, 2, sample.size());
            return out;
        }

        private static byte[] videoConfigTag(byte[] avcC) {
            byte[] out = new byte[5 + avcC.length];
            out[0] = 0x17;
            out[1] = 0x00; // AVCPacketType = sequence header
            System.arraycopy(avcC, 0, out, 5, avcC.length);
            return out;
        }

        private static byte[] audioConfigTag(byte[] audioSpecificConfig) {
            byte[] out = new byte[2 + audioSpecificConfig.length];
            out[0] = (byte) 0xAF;
            out[1] = 0x00; // AACPacketType = sequence header
            System.arraycopy(audioSpecificConfig, 0, out, 2, audioSpecificConfig.length);
            return out;
        }
    }

    // ==================================================================
    // MP4 box 工具
    // ==================================================================

    /** 一个 box：payloadStart 是内容起点（跳过 header），end 是 box 结束位置。 */
    private record Box(String type, int payloadStart, int end) {
    }

    private static List<Box> boxes(ByteBuffer buf, int start, int end) {
        List<Box> result = new ArrayList<>();
        int p = start;
        while (p + 8 <= end) {
            long size = buf.getInt(p) & 0xFFFFFFFFL;
            String boxType = type(buf, p + 4);
            int header = 8;
            if (size == 1) {
                if (p + 16 > end) {
                    break;
                }
                size = buf.getLong(p + 8);
                header = 16;
            } else if (size == 0) {
                size = end - p;
            }
            if (size < header || p + size > end) {
                break;
            }
            result.add(new Box(boxType, p + header, (int) (p + size)));
            p += (int) size;
        }
        return result;
    }

    private static String type(ByteBuffer buf, int offset) {
        byte[] bytes = new byte[4];
        for (int i = 0; i < 4; i++) {
            bytes[i] = buf.get(offset + i);
        }
        return new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    private static byte[] slice(ByteBuffer buf, int start, int end) {
        byte[] out = new byte[end - start];
        for (int i = 0; i < out.length; i++) {
            out[i] = buf.get(start + i);
        }
        return out;
    }

    private Mp4FilePushClient() {
    }
}
