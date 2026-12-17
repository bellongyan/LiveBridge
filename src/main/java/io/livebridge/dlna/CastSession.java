package io.livebridge.dlna;

import java.time.Instant;

/**
 * 一次投屏会话：哪个流被推到了哪台设备，以及运行中的健康状态。
 *
 * <p>状态由 {@link CastWatchdog} 在后台更新，页面轮询设备列表时读取。
 * 只有巡检线程写这些字段，所以用 volatile 保证读取线程可见即可。
 */
public final class CastSession {

    /** 投屏当前处于什么阶段。 */
    public enum Status {
        /** 刚下发投屏指令，还没观察到设备消费数据。 */
        CONNECTING,
        /** 设备正在消费数据。 */
        PLAYING,
        /** 超过阈值没有消费数据，等待进一步确认。 */
        STALLED,
        /** 设备控制地址不可达（通常就是掉 WiFi），等它重连。 */
        WAITING_DEVICE,
        /** 正在重新下发投屏指令。 */
        RECOVERING,
        /** 连续重连失败次数达到上限，不再自动尝试。 */
        FAILED
    }

    private final String udn;
    private final String streamKey;
    private final String roomId;
    private final String roomName;
    private final String format;
    private final String mediaUrl;
    private final Instant castedAt;

    private volatile Status status = Status.CONNECTING;
    private volatile long lastConsumedEpochMs;
    private volatile long stalledSince;
    private volatile long nextAttemptAt;
    private volatile int attempts;
    private volatile String lastError;

    public CastSession(String udn, String streamKey, String roomId, String roomName,
                       String format, String mediaUrl, Instant castedAt) {
        this.udn = udn;
        this.streamKey = streamKey;
        this.roomId = roomId;
        this.roomName = roomName;
        this.format = format;
        this.mediaUrl = mediaUrl;
        this.castedAt = castedAt;
    }

    public String udn() {
        return udn;
    }

    public String streamKey() {
        return streamKey;
    }

    public String roomId() {
        return roomId;
    }

    public String roomName() {
        return roomName;
    }

    public String format() {
        return format;
    }

    public String mediaUrl() {
        return mediaUrl;
    }

    public Instant castedAt() {
        return castedAt;
    }

    public Status status() {
        return status;
    }

    public int attempts() {
        return attempts;
    }

    public String lastError() {
        return lastError;
    }

    /** 最近一次观察到消费数据的时间；从未消费过返回 {@code null}。 */
    public Instant lastConsumedAt() {
        long at = lastConsumedEpochMs;
        return at > 0 ? Instant.ofEpochMilli(at) : null;
    }

    long stalledSince() {
        return stalledSince;
    }

    long nextAttemptAt() {
        return nextAttemptAt;
    }

    /** 设备正在消费，恢复健康。 */
    void onConsumed(long now) {
        lastConsumedEpochMs = now;
        stalledSince = 0;
        nextAttemptAt = 0;
        attempts = 0;
        lastError = null;
        status = Status.PLAYING;
    }

    /** 本轮巡检没有看到消费数据；宽限期内保持 CONNECTING，不打扰页面。 */
    void onNotConsumed(long now) {
        if (stalledSince == 0) {
            stalledSince = now;
        }
    }

    /** 宽限期已过，标记为中断（等待设备或重连中的状态保持不变）。 */
    void onGraceExpired() {
        if (status != Status.WAITING_DEVICE && status != Status.FAILED) {
            status = Status.STALLED;
        }
    }

    void waitingDevice(String error, long nextAttemptAt) {
        status = Status.WAITING_DEVICE;
        lastError = error;
        this.nextAttemptAt = nextAttemptAt;
    }

    void defer(long nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }

    void beginRecovery(long nextAttemptAt) {
        attempts++;
        status = Status.RECOVERING;
        lastError = null;
        this.nextAttemptAt = nextAttemptAt;
    }

    void recovered() {
        stalledSince = 0;
        lastError = null;
        status = Status.CONNECTING;
    }

    void recoveryFailed(String error, long nextAttemptAt) {
        status = Status.RECOVERING;
        lastError = error;
        this.nextAttemptAt = nextAttemptAt;
    }

    void gaveUp(String error) {
        status = Status.FAILED;
        lastError = error;
    }
}