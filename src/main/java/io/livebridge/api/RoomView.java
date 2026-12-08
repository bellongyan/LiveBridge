package io.livebridge.api;

import io.livebridge.domain.Room;
import io.livebridge.stream.LiveStream;

import java.time.Instant;

/**
 * 房间视图对象：把内存状态拼装成前端需要的完整信息（含推流/播放地址）。
 */
public record RoomView(
        String roomId,
        String name,
        String streamKey,
        boolean online,
        int viewerCount,
        Instant createdAt,
        Instant publishStartedAt,
        long uptimeMs,
        String rtmpUrl,
        String flvUrl,
        String hlsUrl) {

    public static RoomView of(Room room, LiveStream stream, String httpBase, String rtmpBase) {
        boolean online = stream != null && stream.isPublishing();
        long startedAt = stream == null ? 0 : stream.publishStartedAt();
        return new RoomView(
                room.roomId(),
                room.name(),
                room.streamKey(),
                online,
                stream == null ? 0 : stream.viewerCount(),
                room.createdAt(),
                startedAt > 0 ? Instant.ofEpochMilli(startedAt) : null,
                stream == null ? 0 : stream.uptimeMs(),
                rtmpBase + "/" + room.streamKey(),
                httpBase + "/live/" + room.streamKey() + ".flv",
                httpBase + "/hls/" + room.streamKey() + ".m3u8");
    }
}
