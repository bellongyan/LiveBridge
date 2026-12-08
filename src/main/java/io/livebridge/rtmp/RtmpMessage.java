package io.livebridge.rtmp;

/**
 * 一个完整的 RTMP 消息（已从 chunk 流中重组）。
 *
 * @param type      消息类型，见 {@link RtmpMessageType}
 * @param streamId  消息流 ID
 * @param timestamp 绝对时间戳（毫秒）
 * @param payload   消息体
 */
public record RtmpMessage(int type, int streamId, long timestamp, byte[] payload) {
}
