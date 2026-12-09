package io.livebridge.stream;

import io.livebridge.config.LiveBridgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * 单条直播流的 HLS 切片器（内存实现，不落盘）。
 *
 * <p>工作方式：
 * <ol>
 *   <li>来自 RTMP 的 AVC/AAC 帧被 {@link TsMuxer} 复用成 MPEG-TS；</li>
 *   <li>累计时长达到 {@code target-duration-ms} 后，在下一个关键帧处切断切片，
 *       保证每个切片都以 IDR 帧开始（这是 HLS 可随机接入的前提）；</li>
 *   <li>切片以字节数组形式保存在内存环形队列中，由 {@code /hls/{stream_key}.m3u8}
 *       与 {@code /hls/{stream_key}/{seq}.ts} 直接对外提供。</li>
 * </ol>
 *
 * <p>所有方法均为 {@code synchronized}：写侧来自 RTMP 的 IO 线程，读侧来自 HTTP 请求线程。
 */
public final class HlsStream {

    private static final Logger log = LoggerFactory.getLogger(HlsStream.class);

    /** 时间基准：让 PTS 从 1 秒开始，避免时间戳为 0 引起部分播放器异常。 */
    private static final long TIME_BASE_90K = 90_000L;

    /** 切片最短时长：低于这个值不单独成片（避免 #EXTINF:0.001 这类碎片）。 */
    private static final long MIN_SEGMENT_MS = 500L;

    /** 一个 HLS 切片。 */
    public record Segment(long sequence, double duration, byte[] data) {
    }

    private final String streamKey;
    private final LiveBridgeProperties.Hls config;
    private final TsMuxer muxer = new TsMuxer();
    private final Deque<Segment> segments = new ArrayDeque<>();

    private volatile AvcConfig avcConfig;
    private volatile AacConfig aacConfig;

    private long nextSequence;
    private long firstSequence;
    private long segmentStartDts = -1;
    private long lastDts = -1;
    private boolean segmentOpen;
    private boolean ended;
    private long totalBytes;

    public HlsStream(String streamKey, LiveBridgeProperties.Hls config) {
        this.streamKey = streamKey;
        this.config = config;
    }

    /** 缓存视频序列头（SPS/PPS）。 */
    public void setAvcConfig(AvcConfig avcConfig) {
        this.avcConfig = avcConfig;
    }

    /** 缓存音频序列头（AudioSpecificConfig）。 */
    public void setAacConfig(AacConfig aacConfig) {
        this.aacConfig = aacConfig;
    }

    /** 当前已解析的音频序列头；未收到 AAC 序列头时为 {@code null}。 */
    public AacConfig aacConfig() {
        return aacConfig;
    }

    /** 当前已解析的视频序列头；未收到 AVC 序列头时为 {@code null}。 */
    public AvcConfig avcConfig() {
        return avcConfig;
    }

    /**
     * 写入一个视频帧。
     *
     * @param dtsMs   解码时间戳（毫秒，来自 RTMP）
     * @param ptsMs   显示时间戳（毫秒，= dts + compositionTime）
     * @param keyframe 是否为关键帧
     * @param payload RTMP 视频消息体
     * @param offset  H.264 裸数据起始偏移（跳过 FLV VideoTagHeader 与 compositionTime）
     */
    public synchronized void writeVideo(long dtsMs, long ptsMs, boolean keyframe, byte[] payload, int offset) {
        AvcConfig avc = avcConfig;
        if (avc == null || ended) {
            return;
        }
        // 达到目标时长后，在最近的关键帧处切片
        if (keyframe && segmentOpen) {
            long span = dtsMs - segmentStartDts;
            // 只有真正攒够时长才切，否则会把 1ms 的碎片切成一个切片，
            // 播放器拿到 #EXTINF:0.001 会判定播放列表异常
            if (span >= config.targetDurationMs() && span >= minSegmentMs()) {
                closeSegment(dtsMs);
            }
        }
        if (!segmentOpen) {
            openSegment(dtsMs);
        }
        long dts90k = to90k(dtsMs);
        long pts90k = Math.max(to90k(ptsMs), dts90k);
        byte[] annexB = toAnnexB(avc, payload, offset, keyframe);
        if (annexB.length == 0) {
            return;
        }
        muxer.writeVideo(pts90k, dts90k, keyframe, annexB);
        lastDts = dtsMs;
    }

    /**
     * 写入一个音频帧。
     *
     * @param ptsMs   时间戳（毫秒）
     * @param payload RTMP 音频消息体
     * @param offset  AAC 裸数据起始偏移
     */
    public synchronized void writeAudio(long ptsMs, byte[] payload, int offset) {
        AacConfig aac = aacConfig;
        if (aac == null || ended || payload.length <= offset) {
            return;
        }
        if (!segmentOpen) {
            // 纯音频流 / 音频先到：允许音频开启切片，后续视频关键帧会补齐 SPS/PPS
            openSegment(ptsMs);
        }
        byte[] frame = withAdtsHeader(aac, payload, offset);
        muxer.writeAudio(to90k(ptsMs), frame);
        if (lastDts < 0 || ptsMs > lastDts) {
            lastDts = ptsMs;
        }
    }

    /** 生成 m3u8 播放列表。 */
    public synchronized String playlist() {
        StringBuilder sb = new StringBuilder(512);
        sb.append("#EXTM3U\n");
        sb.append("#EXT-X-VERSION:3\n");
        sb.append("#EXT-X-TARGETDURATION:").append(targetDurationSeconds()).append('\n');
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(firstSequence).append('\n');
        sb.append("#EXT-X-INDEPENDENT-SEGMENTS\n");
        for (Segment segment : segments) {
            sb.append("#EXTINF:")
              .append(String.format(Locale.ROOT, "%.3f", segment.duration()))
              .append(",\n")
              .append(segment.sequence())
              .append(".ts\n");
        }
        if (ended) {
            sb.append("#EXT-X-ENDLIST\n");
        }
        return sb.toString();
    }

    /** 按序号取出切片数据，不存在时返回 {@code null}。 */
    public synchronized byte[] segment(long sequence) {
        for (Segment segment : segments) {
            if (segment.sequence() == sequence) {
                return segment.data();
            }
        }
        return null;
    }

    /** 推流结束：切出最后一个切片并追加 ENDLIST。 */
    public synchronized void end() {
        if (ended) {
            return;
        }
        if (segmentOpen) {
            closeSegment(Math.max(lastDts, segmentStartDts));
        }
        ended = true;
        log.info("【HLS】切片结束 streamKey={} 共{}个切片 累计{}KB",
                streamKey, nextSequence - firstSequence, totalBytes / 1024);
    }

    public synchronized boolean ended() {
        return ended;
    }

    public synchronized long segmentCount() {
        return nextSequence - firstSequence;
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private long to90k(long ms) {
        return TIME_BASE_90K + ms * 90L;
    }

    /** 切片的时长下限，但不会超过配置的目标时长（短目标时长的场景不受影响）。 */
    private long minSegmentMs() {
        return Math.min(MIN_SEGMENT_MS, config.targetDurationMs());
    }

    private int targetDurationSeconds() {
        double max = 0;
        for (Segment segment : segments) {
            max = Math.max(max, segment.duration());
        }
        return (int) Math.max(1, Math.ceil(max));
    }

    private void openSegment(long startDts) {
        muxer.startSegment();
        segmentStartDts = startDts;
        segmentOpen = true;
    }

    private void closeSegment(long endDts) {
        byte[] data = muxer.take();
        segmentOpen = false;
        if (data.length == 0) {
            return;
        }
        // 用「本片段最后一帧的时间戳」算时长。不能用 lastDts：帧到达忽快忽慢时
        // lastDts 可能还停在本片段的起始帧上，算出来就是 0.001 秒的假时长。
        double duration = Math.max(0.001, (endDts - segmentStartDts) / 1000.0);
        segments.addLast(new Segment(nextSequence++, duration, data));
        totalBytes += data.length;
        int retention = Math.max(config.playlistSize(), config.segmentMaxCount());
        while (segments.size() > retention) {
            segments.removeFirst();
            firstSequence++;
        }
    }

    /**
     * 把 AVCC（4 字节长度前缀）格式的 NALU 转成 Annex-B（起始码分隔），
     * 关键帧额外前置 SPS/PPS，保证切片可独立解码。
     */
    private static byte[] toAnnexB(AvcConfig config, byte[] payload, int offset, boolean keyframe) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(payload.length + 64);
        if (keyframe) {
            writeStartCode(bos);
            bos.writeBytes(config.sps());
            writeStartCode(bos);
            bos.writeBytes(config.pps());
        }
        int lengthSize = config.lengthSize();
        int p = offset;
        while (p + lengthSize <= payload.length) {
            int nalLength = readBigEndian(payload, p, lengthSize);
            p += lengthSize;
            if (nalLength <= 0 || p + nalLength > payload.length) {
                break;
            }
            writeStartCode(bos);
            bos.write(payload, p, nalLength);
            p += nalLength;
        }
        return bos.toByteArray();
    }

    private static int readBigEndian(byte[] data, int offset, int length) {
        int value = 0;
        for (int i = 0; i < length; i++) {
            value = (value << 8) | (data[offset + i] & 0xFF);
        }
        return value;
    }

    private static void writeStartCode(ByteArrayOutputStream bos) {
        bos.write(0x00);
        bos.write(0x00);
        bos.write(0x00);
        bos.write(0x01);
    }

    /** 为裸 AAC 帧补 7 字节 ADTS 头（无 CRC）。 */
    private static byte[] withAdtsHeader(AacConfig config, byte[] payload, int offset) {
        int rawLength = payload.length - offset;
        int frameLength = rawLength + 7;
        byte[] frame = new byte[frameLength];
        frame[0] = (byte) 0xFF;
        frame[1] = (byte) 0xF1; // MPEG-4, layer=0, protection_absent=1
        frame[2] = (byte) (((config.objectType() - 1) << 6)
                | (config.sampleRateIndex() << 2)
                | ((config.channelConfig() >> 2) & 0x01));
        frame[3] = (byte) (((config.channelConfig() & 0x03) << 6) | ((frameLength >> 11) & 0x03));
        frame[4] = (byte) ((frameLength >> 3) & 0xFF);
        frame[5] = (byte) (((frameLength & 0x07) << 5) | 0x1F);
        frame[6] = (byte) 0xFC;
        System.arraycopy(payload, offset, frame, 7, rawLength);
        return frame;
    }

    /** 供健康检查 / 调试使用：当前切片时长分布。 */
    public synchronized List<Double> segmentDurations() {
        return segments.stream().map(Segment::duration).toList();
    }
}
