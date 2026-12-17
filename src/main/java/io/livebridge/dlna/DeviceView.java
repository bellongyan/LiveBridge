package io.livebridge.dlna;

import java.time.Instant;

/**
 * DLNA 设备对外视图（设备信息 + 当前投屏状态）。
 *
 * @param udn               设备唯一标识
 * @param name              设备显示名
 * @param model             型号
 * @param manufacturer      厂商
 * @param online            设备是否在线（最近一次扫描是否还能发现）
 * @param streamKey         正在投送的流（null 表示空闲）
 * @param roomId            对应的房间
 * @param roomName          房间名
 * @param format            投送格式：flv / hls
 * @param mediaUrl          实际推送给设备的媒体地址
 * @param streamOnline      对应的流是否还在推（推流端断开后为 false，页面据此提示）
 * @param castedAt          推送开始时间
 * @param castStatus        投屏健康状态：CONNECTING / PLAYING / STALLED / WAITING_DEVICE / RECOVERING / FAILED
 * @param reconnectAttempts 已自动重连次数
 * @param lastConsumedAt    最近一次确认设备在消费数据的时间
 */
public record DeviceView(
        String udn,
        String name,
        String model,
        String manufacturer,
        boolean online,
        String streamKey,
        String roomId,
        String roomName,
        String format,
        String mediaUrl,
        boolean streamOnline,
        Instant castedAt,
        String castStatus,
        int reconnectAttempts,
        Instant lastConsumedAt) {

    public boolean casting() {
        return streamKey != null;
    }

    /** 由设备描述 + 投屏会话组装视图。 */
    public static DeviceView of(DeviceDescription description, boolean online, CastSession session,
                                boolean streamOnline) {
        if (session == null) {
            return new DeviceView(description.udn(), description.friendlyName(), description.modelName(),
                    description.manufacturer(), online, null, null, null, null, null, false, null,
                    null, 0, null);
        }
        return new DeviceView(description.udn(), description.friendlyName(), description.modelName(),
                description.manufacturer(), online, session.streamKey(), session.roomId(),
                session.roomName(), session.format(), session.mediaUrl(), streamOnline, session.castedAt(),
                session.status().name(), session.attempts(), session.lastConsumedAt());
    }
}