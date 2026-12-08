package io.livebridge.domain;

import java.time.Instant;

/**
 * 直播间（内存对象）。
 *
 * <p>只保存业务属性，不保存媒体数据；在线状态由 {@link io.livebridge.stream.LiveStream} 决定。
 */
public final class Room {

    private final String roomId;
    private final String name;
    private final String streamKey;
    private final Instant createdAt;
    /** 是否为推流端自动创建（而非通过 API 创建）。 */
    private final boolean autoCreated;

    public Room(String roomId, String name, String streamKey, Instant createdAt, boolean autoCreated) {
        this.roomId = roomId;
        this.name = name;
        this.streamKey = streamKey;
        this.createdAt = createdAt;
        this.autoCreated = autoCreated;
    }

    public String roomId() {
        return roomId;
    }

    public String name() {
        return name;
    }

    public String streamKey() {
        return streamKey;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public boolean autoCreated() {
        return autoCreated;
    }
}
