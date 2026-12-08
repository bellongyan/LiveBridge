package io.livebridge.tools;

/**
 * 推流目标的抽象：RTMP 通道与 WebSocket 通道都实现它，媒体封装逻辑只写一遍。
 */
@FunctionalInterface
public interface TagSink {

    /**
     * 发送一个 FLV tag。
     *
     * @param tagType     8=音频 9=视频 18=脚本
     * @param timestampMs 时间戳（毫秒）
     * @param flvTagBody  FLV tag body
     */
    void send(int tagType, long timestampMs, byte[] flvTagBody) throws Exception;
}
