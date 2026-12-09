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
            @DefaultValue("") String publicBaseUrl) {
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
