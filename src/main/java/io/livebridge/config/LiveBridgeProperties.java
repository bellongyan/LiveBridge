package io.livebridge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * LiveBridge 全部可配置项，绑定 {@code livebridge.*} 前缀。
 *
 * <p>使用 record + 构造器绑定（不可变配置），缺省值通过 {@link DefaultValue} 声明，
 * 保证不写 application.yml 时也能以合理默认值启动。
 */
@ConfigurationProperties(prefix = "livebridge")
public record LiveBridgeProperties(
        @DefaultValue Rtmp rtmp,
        @DefaultValue Http http,
        @DefaultValue Flv flv,
        @DefaultValue Hls hls,
        @DefaultValue Dlna dlna,
        @DefaultValue Rooms rooms) {

    /** RTMP 推流接入配置。 */
    public record Rtmp(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("1935") int port,
            @DefaultValue("live") String appName,
            @DefaultValue("1") int bossThreads,
            @DefaultValue("0") int workerThreads,
            @DefaultValue("true") boolean acceptUnknownStreamKeys,
            @DefaultValue("30000") long publishIdleTimeoutMs) {
    }

    /** HTTP 对外地址配置。 */
    public record Http(@DefaultValue("") String publicBaseUrl) {
    }

    /** HTTP-FLV 分发配置。 */
    public record Flv(
            @DefaultValue("4194304") int maxPendingBytes,
            @DefaultValue("8388608") int gopCacheMaxBytes) {
    }

    /** HLS 兜底配置。 */
    public record Hls(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("4000") long targetDurationMs,
            @DefaultValue("6") int playlistSize,
            @DefaultValue("12") int segmentMaxCount) {
    }

    /** DLNA 投屏配置。 */
    public record Dlna(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("3000") long scanTimeoutMs,
            @DefaultValue("") String publicBaseUrl,
            @DefaultValue Recovery recovery) {
    }

    /**
     * 投屏中断自动恢复配置。
     *
     * <p>判定依据是「设备是否还在消费数据」：FLV 看设备 IP 对应的订阅者是否还在收帧，
     * HLS 看设备 IP 最近是否还在拉切片。连续 {@code consumeTimeoutMs} 没有消费，
     * 且设备可达时，重新下发 SetAVTransportURI + Play。
     */
    public record Recovery(
            @DefaultValue("true") boolean enabled,
            /** 多久没有消费数据就判定为中断。 */
            @DefaultValue("15000") long consumeTimeoutMs,
            /** 巡检间隔。 */
            @DefaultValue("3000") long checkIntervalMs,
            /** 首次重连前的等待时间，之后按倍数退避。 */
            @DefaultValue("5000") long retryBackoffMs,
            /** 退避上限。 */
            @DefaultValue("60000") long retryMaxBackoffMs,
            /** 连续重连失败上限，0 表示不设上限。 */
            @DefaultValue("0") int retryMaxAttempts,
            /** FLV 订阅者多久没有真正写出数据，就不再算「正在消费」。 */
            @DefaultValue("8000") long flvActiveWindowMs) {
    }

    /**
     * 房间生命周期配置。
     *
     * <p>只作用于「推流端自动创建」的房间：默认接受未知 stream_key 时，任何人推一次流就会留下
     * 一个房间 + 一个流对象，不回收的话内存只增不减。
     */
    public record Rooms(
            @DefaultValue("600000") long autoRemoveIdleMs,
            @DefaultValue("30000") long reapIntervalMs) {
    }
}
