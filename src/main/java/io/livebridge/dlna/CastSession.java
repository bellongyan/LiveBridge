package io.livebridge.dlna;

import java.time.Instant;

/**
 * 一次投屏会话：哪个流被推到了哪台设备。
 *
 * @param udn      目标设备
 * @param streamKey 流
 * @param roomId    房间
 * @param roomName  房间名（用作 DIDL 标题）
 * @param format    投送格式：flv / hls
 * @param mediaUrl  实际推送给设备的媒体地址
 * @param castedAt  推送时间
 */
public record CastSession(
        String udn,
        String streamKey,
        String roomId,
        String roomName,
        String format,
        String mediaUrl,
        Instant castedAt) {
}
