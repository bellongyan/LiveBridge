package io.livebridge.stream;

import io.livebridge.config.LiveBridgeProperties;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一条直播流在内存中的全部状态，是「推流接入」与「分发」之间的中枢。
 *
 * <p>职责：
 * <ul>
 *   <li>接收来自 RTMP 的音频/视频/脚本消息，封装成 FLV tag；</li>
 *   <li>维护 GOP 缓存，让新观众从最近的关键帧开始解码，实现秒开；</li>
 *   <li>把 tag 推给所有 HTTP-FLV 订阅者，同时喂给 HLS 切片器；</li>
 *   <li>维护推流会话生命周期（开始 / 结束 / 被踢下线）。</li>
 * </ul>
 *
 * <p>并发模型：所有状态变更都在 {@code synchronized(this)} 内完成。
 * 推流侧是 Netty IO 线程，观看侧是 WebFlux 的请求线程，锁竞争点少且临界区短（只做内存拷贝与入队）。
 */
public final class LiveStream {

    private static final Logger log = LoggerFactory.getLogger(LiveStream.class);

    private final String streamKey;
    private final LiveBridgeProperties properties;

    /** 当前 HTTP-FLV 订阅者。 */
    private final Set<FlvSubscriber> subscribers = ConcurrentHashMap.newKeySet();
    /** GOP 缓存：最近一个关键帧起的所有 tag。 */
    private final Deque<byte[]> gopCache = new ArrayDeque<>();
    private int gopCacheBytes;

    /** 推流方发来的元数据 tag（onMetaData）。 */
    private byte[] scriptTag;
    /** AVC sequence header（含 SPS/PPS）。 */
    private byte[] videoConfigTag;
    /** AAC sequence header（AudioSpecificConfig）。 */
    private byte[] audioConfigTag;

    private volatile boolean publishing;
    private volatile long publishStartedAt;
    /** 最近一次推流结束的时间；用于判定「这个流已经彻底闲置」，供自动房间回收使用。 */
    private volatile long publishEndedAt;
    private volatile HlsStream hls;
    /** 踢掉推流方的钩子（由 RTMP 层注入，避免流媒体层直接依赖 Netty）。 */
    private volatile Runnable publisherDisconnect;

    private final AtomicLong videoFrames = new AtomicLong();
    private final AtomicLong audioFrames = new AtomicLong();
    private final AtomicLong bytesIn = new AtomicLong();
    private final AtomicLong totalViewers = new AtomicLong();

    /**
     * 时间戳基准。
     *
     * <p>有些推流端（例如浏览器 WebCodecs 采集标签页）给出的时间戳是从浏览器启动算起的绝对值，
     * 可能高达数天。直接拿去生成 FLV tag 或转 90kHz PTS 会溢出 33 位，播放器直接解不出来。
     * 这里对"起点超过 1 小时"的流做一次归零，正常从 0 开始的推流端不受影响。
     */
    private long timestampBase;
    private boolean timestampBaseResolved;

    public LiveStream(String streamKey, LiveBridgeProperties properties) {
        this.streamKey = streamKey;
        this.properties = properties;
    }

    // ------------------------------------------------------------------
    // 推流会话
    // ------------------------------------------------------------------

    /**
     * 开始一次推流会话，重置所有会话级状态。
     *
     * @param disconnectHook 用于强制断开推流连接的钩子
     * @return true 表示进入推流态；false 表示该 stream_key 已有推流者（同一路流只允许一个推流源）
     */
    public synchronized boolean startPublish(Runnable disconnectHook) {
        if (publishing) {
            return false;
        }
        this.publisherDisconnect = disconnectHook;
        this.publishing = true;
        this.publishStartedAt = System.currentTimeMillis();
        this.publishEndedAt = 0;
        this.gopCache.clear();
        this.gopCacheBytes = 0;
        this.scriptTag = null;
        this.videoConfigTag = null;
        this.audioConfigTag = null;
        this.videoFrames.set(0);
        this.audioFrames.set(0);
        this.bytesIn.set(0);
        this.timestampBase = 0;
        this.timestampBaseResolved = false;
        this.hls = properties.hls().enabled() ? new HlsStream(streamKey, properties.hls()) : null;
        log.info("【直播】推流开始 streamKey={}", streamKey);
        return true;
    }

    /** 结束推流会话：收尾 HLS 切片，并通知所有 FLV 观众结束。 */
    public synchronized void stopPublish() {
        if (!publishing) {
            return;
        }
        publishing = false;
        publisherDisconnect = null;
        long durationMs = publishStartedAt > 0 ? System.currentTimeMillis() - publishStartedAt : 0;
        publishStartedAt = 0;
        publishEndedAt = System.currentTimeMillis();
        HlsStream current = hls;
        if (current != null) {
            current.end();
        }
        for (FlvSubscriber subscriber : subscribers) {
            subscriber.complete();
        }
        subscribers.clear();
        // 释放会话级缓存：GOP 缓存最大 8MB，元数据/序列头虽然小但也没有跨会话的意义，
        // 下次推流开始时都会重新填充。不清理的话，「推一次就再也不推」的未知 key 会长期占住内存。
        gopCache.clear();
        gopCacheBytes = 0;
        scriptTag = null;
        videoConfigTag = null;
        audioConfigTag = null;
        // hls 故意保留：segment-max-count 已经给了硬上限，停流后还能用它回看最后几片；
        // 真正回收发生在房间被删除时（StreamRegistry.remove）。
        log.info("【直播】推流结束 streamKey={} 时长={}ms 视频帧={} 音频帧={} 接收={}KB",
                streamKey, durationMs, videoFrames.get(), audioFrames.get(), bytesIn.get() / 1024);
    }

    /** 强制断开推流连接（删除房间时使用）。 */
    public void kickPublisher() {
        Runnable hook = publisherDisconnect;
        if (hook != null) {
            hook.run();
        }
    }

    public boolean isPublishing() {
        return publishing;
    }

    public long publishStartedAt() {
        return publishStartedAt;
    }

    /**
     * 最近一次推流结束的时间戳（{@code System.currentTimeMillis()}），从未推流过返回 0。
     * 供自动房间回收判断空闲时长使用。
     */
    public long publishEndedAt() {
        return publishEndedAt;
    }

    public long uptimeMs() {
        long started = publishStartedAt;
        return started > 0 ? System.currentTimeMillis() - started : 0;
    }

    // ------------------------------------------------------------------
    // 媒体数据处理
    // ------------------------------------------------------------------

    /**
     * 处理一个 RTMP 媒体消息。
     *
     * @param tagType     FLV tag 类型：8 音频 / 9 视频 / 18 脚本
     * @param timestampMs 消息时间戳（毫秒）
     * @param payload     消息体（与 FLV tag body 格式一致）
     */
    public void onMedia(int tagType, long timestampMs, byte[] payload) {
        if (payload == null || payload.length == 0) {
            return;
        }
        bytesIn.addAndGet(payload.length);
        synchronized (this) {
            if (!publishing) {
                return;
            }
            timestampMs = normalizeTimestamp(tagType, payload, timestampMs);
            switch (tagType) {
                case FlvTag.TYPE_SCRIPT -> {
                    scriptTag = FlvTag.of(FlvTag.TYPE_SCRIPT, timestampMs, payload);
                    push(scriptTag, false);
                }
                case FlvTag.TYPE_VIDEO -> onVideo(timestampMs, payload);
                case FlvTag.TYPE_AUDIO -> onAudio(timestampMs, payload);
                default -> {
                    // 其它类型（如 AMF3 数据）直接忽略
                }
            }
        }
    }

    /**
     * 把时间戳换算成从 0 开始的相对值。
     *
     * <p>基准必须由**第一个真正的媒体帧**决定：序列头通常是 ts=0 发的，
     * 如果拿它当基准，后面那些带绝对时间基准的帧就永远对不上。
     *
     * <p>只对「起点 > 1 小时」的流归零，正常从 0 开始的推流端（OBS / ffmpeg）不受影响。
     */
    private long normalizeTimestamp(int tagType, byte[] payload, long timestampMs) {
        if (!timestampBaseResolved && isMediaFrame(tagType, payload)) {
            timestampBaseResolved = true;
            timestampBase = timestampMs > 3_600_000L ? timestampMs : 0;
            if (timestampBase > 0) {
                log.info("【直播】时间戳起点异常（{}ms），已归零 streamKey={}", timestampBase, streamKey);
            }
        }
        return Math.max(0, timestampMs - timestampBase);
    }

    /** 是否为媒体帧（排除序列头 / 元数据）。 */
    private static boolean isMediaFrame(int tagType, byte[] payload) {
        if (payload.length < 2) {
            return false;
        }
        if (tagType == FlvTag.TYPE_VIDEO) {
            return (payload[1] & 0xFF) == 1; // AVCPacketType = NALU
        }
        if (tagType == FlvTag.TYPE_AUDIO) {
            int soundFormat = (payload[0] >>> 4) & 0x0F;
            return soundFormat != 10 || (payload[1] & 0xFF) == 1; // AAC raw / 其它音频格式
        }
        return false;
    }

    private void onVideo(long timestampMs, byte[] payload) {
        int frameType = (payload[0] >>> 4) & 0x0F;
        boolean keyframe = frameType == 1;
        int codecId = payload[0] & 0x0F;
        if (codecId != 7 || payload.length < 5) {
            // 非 H.264（如 H.265/VP9）只做 FLV 透传，不参与 HLS 封装
            push(FlvTag.of(FlvTag.TYPE_VIDEO, timestampMs, payload), keyframe);
            return;
        }
        int avcPacketType = payload[1] & 0xFF;
        switch (avcPacketType) {
            case 0 -> {
                // sequence header：解析 SPS/PPS 供 HLS 切片使用
                videoConfigTag = FlvTag.of(FlvTag.TYPE_VIDEO, timestampMs, payload);
                HlsStream current = hls;
                if (current != null) {
                    AvcConfig config = AvcConfig.parse(payload, 5);
                    if (config != null) {
                        current.setAvcConfig(config);
                        log.info("【直播】收到 H.264 序列头 streamKey={} lengthSize={} sps={}B pps={}B",
                                streamKey, config.lengthSize(), config.sps().length, config.pps().length);
                    }
                }
                push(videoConfigTag, false);
            }
            case 1 -> {
                videoFrames.incrementAndGet();
                push(FlvTag.of(FlvTag.TYPE_VIDEO, timestampMs, payload), keyframe);
                HlsStream current = hls;
                if (current != null) {
                    // composition time offset：AVC 的 B 帧会让 PTS 偏离 DTS
                    int compositionTime = readSigned24(payload, 2);
                    current.writeVideo(timestampMs, timestampMs + compositionTime, keyframe, payload, 5);
                }
            }
            default -> {
                // avcPacketType=2 表示序列结束，无需处理
            }
        }
    }

    private void onAudio(long timestampMs, byte[] payload) {
        int soundFormat = (payload[0] >>> 4) & 0x0F;
        if (soundFormat == 10 && payload.length > 2) {
            int aacPacketType = payload[1] & 0xFF;
            if (aacPacketType == 0) {
                audioConfigTag = FlvTag.of(FlvTag.TYPE_AUDIO, timestampMs, payload);
                HlsStream current = hls;
                if (current != null) {
                    AacConfig config = AacConfig.parse(payload, 2);
                    if (config != null) {
                        current.setAacConfig(config);
                        log.info("【直播】收到 AAC 序列头 streamKey={} objectType={} sampleRate={}Hz channels={}",
                                streamKey, config.objectType(), config.sampleRate(), config.channelConfig());
                    }
                }
                push(audioConfigTag, false);
                return;
            }
            audioFrames.incrementAndGet();
            push(FlvTag.of(FlvTag.TYPE_AUDIO, timestampMs, payload), false);
            HlsStream current = hls;
            if (current != null) {
                current.writeAudio(timestampMs, payload, 2);
            }
            return;
        }
        // MP3 等其它音频格式：仅透传
        audioFrames.incrementAndGet();
        push(FlvTag.of(FlvTag.TYPE_AUDIO, timestampMs, payload), false);
    }

    /** 分发一个 tag：更新 GOP 缓存 -> 广播给所有 FLV 订阅者。 */
    private void push(byte[] tag, boolean keyframe) {
        if (keyframe) {
            gopCache.clear();
            gopCacheBytes = 0;
        }
        // 只有从关键帧开始缓存才有意义
        if (keyframe || !gopCache.isEmpty()) {
            gopCache.addLast(tag);
            gopCacheBytes += tag.length;
            int maxBytes = properties.flv().gopCacheMaxBytes();
            while (gopCacheBytes > maxBytes && gopCache.size() > 1) {
                gopCacheBytes -= gopCache.removeFirst().length;
            }
        }
        if (subscribers.isEmpty()) {
            return;
        }
        for (FlvSubscriber subscriber : subscribers) {
            try {
                subscriber.offer(tag, keyframe);
            } catch (RuntimeException ex) {
                // 单个订阅者出错不能打断对其余观众的分发
                log.warn("【FLV】分发失败，移除订阅者 streamKey={}", streamKey, ex);
                subscribers.remove(subscriber);
                subscriber.cancel();
            }
        }
    }

    // ------------------------------------------------------------------
    // 订阅
    // ------------------------------------------------------------------

    /**
     * 注册一个 HTTP-FLV 订阅者：在流锁内写入初始数据并加入广播列表，
     * 保证「初始数据」与「实时帧」不会交错。
     */
    public void registerSubscriber(FlvSubscriber subscriber) {
        synchronized (this) {
            subscriber.start(buildInitialBytes());
            subscribers.add(subscriber);
            totalViewers.incrementAndGet();
            log.info("【FLV】新观众接入 streamKey={} 当前观众={}", streamKey, subscribers.size());
        }
    }

    public void removeSubscriber(FlvSubscriber subscriber) {
        if (subscribers.remove(subscriber)) {
            log.info("【FLV】观众离开 streamKey={} 当前观众={}", streamKey, subscribers.size());
        }
    }

    /**
     * 提供给 WebFlux 的推送式 Publisher：每次订阅创建一个独立的 {@link FlvSubscriber}。
     * 返回类型带着 FLV 文件头，浏览器端 flv.js 可以直接当作流式响应解析。
     */
    public Publisher<DataBuffer> flvPublisher(String remoteAddress) {
        return subscriber -> new FlvSubscriber(this, streamKey, properties.flv().maxPendingBytes(), remoteAddress)
                .subscribe(subscriber);
    }

    /**
     * 指定 IP 的观众是否仍在消费数据。
     *
     * <p>只看「订阅者存在」不够：电视掉 WiFi 后 TCP 连接可能很久都收不到 RST，
     * 订阅者还挂在列表里但已经写不出去了。这里要求订阅者近期真的收到过数据。
     *
     * @param address 远端 IP（设备描述里的地址）
     * @param now     当前时间
     * @param idleMs  多久没有写出数据就算不再消费
     */
    public boolean hasActiveSubscriberFrom(String address, long now, long idleMs) {
        String target = ConsumptionTracker.canonicalHost(address);
        if (target == null) {
            return false;
        }
        for (FlvSubscriber subscriber : subscribers) {
            if (!subscriber.isDelivering(now, idleMs)) {
                continue;
            }
            if (target.equals(ConsumptionTracker.canonicalHost(subscriber.remoteAddress()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 组装新观众需要的初始数据：FLV 文件头 + onMetaData + 音视频序列头 + GOP 缓存。
     * 调用方必须持有流锁。
     */
    private byte[] buildInitialBytes() {
        boolean hasVideo = videoConfigTag != null || !gopCache.isEmpty();
        boolean hasAudio = audioConfigTag != null;
        if (!hasVideo && !hasAudio) {
            // 还没有任何帧时，先声明双轨，播放器不会因此报错
            hasVideo = true;
            hasAudio = true;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        out.writeBytes(FlvTag.fileHeader(hasAudio, hasVideo));
        if (scriptTag != null) {
            out.writeBytes(scriptTag);
        }
        if (videoConfigTag != null) {
            out.writeBytes(videoConfigTag);
        }
        if (audioConfigTag != null) {
            out.writeBytes(audioConfigTag);
        }
        for (byte[] tag : gopCache) {
            out.writeBytes(tag);
        }
        return out.toByteArray();
    }

    /** 读取 3 字节有符号整数（AVC composition time offset）。 */
    private static int readSigned24(byte[] data, int offset) {
        int value = ((data[offset] & 0xFF) << 16) | ((data[offset + 1] & 0xFF) << 8) | (data[offset + 2] & 0xFF);
        return (value & 0x800000) != 0 ? value - 0x1000000 : value;
    }

    // ------------------------------------------------------------------
    // 统计
    // ------------------------------------------------------------------

    public String streamKey() {
        return streamKey;
    }

    public int viewerCount() {
        return subscribers.size();
    }

    public long totalViewers() {
        return totalViewers.get();
    }

    public long videoFrames() {
        return videoFrames.get();
    }

    public long audioFrames() {
        return audioFrames.get();
    }

    public long bytesIn() {
        return bytesIn.get();
    }

    public HlsStream hls() {
        return hls;
    }
}
