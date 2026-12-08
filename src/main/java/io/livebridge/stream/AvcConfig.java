package io.livebridge.stream;

/**
 * H.264 的 AVCDecoderConfigurationRecord 解析结果。
 *
 * <p>RTMP 推流中，AVC 视频的 sequence header（AVCPacketType=0）就是该结构，里面携带 SPS/PPS。
 * HLS 切片时每个关键帧前都必须重新写入 SPS/PPS（Annex-B 格式），否则中途加入的播放器无法解码。
 *
 * @param lengthSize NALU 长度前缀字节数（通常为 4）
 * @param sps        序列参数集
 * @param pps        图像参数集
 */
public record AvcConfig(int lengthSize, byte[] sps, byte[] pps) {

    /**
     * 解析 AVCDecoderConfigurationRecord。
     *
     * <pre>
     * configurationVersion(1) AVCProfileIndication(1) profile_compatibility(1) AVCLevelIndication(1)
     * lengthSizeMinusOne(1, 低 2 位) numOfSPS(1, 低 5 位) [spsLen(2) sps]* numOfPPS(1) [ppsLen(2) pps]*
     * </pre>
     *
     * @param data   RTMP 视频消息体
     * @param offset 记录体起始位置（跳过 FLV VideoTagHeader 的 5 字节）
     * @return 解析结果；数据非法时返回 {@code null}
     */
    public static AvcConfig parse(byte[] data, int offset) {
        try {
            int p = offset;
            if (p + 7 > data.length) {
                return null;
            }
            int lengthSize = (data[p + 4] & 0x03) + 1;
            int numSps = data[p + 5] & 0x1F;
            p += 6;
            byte[] sps = null;
            for (int i = 0; i < numSps; i++) {
                int len = ((data[p] & 0xFF) << 8) | (data[p + 1] & 0xFF);
                p += 2;
                if (len <= 0 || p + len > data.length) {
                    return null;
                }
                if (sps == null) {
                    sps = new byte[len];
                    System.arraycopy(data, p, sps, 0, len);
                }
                p += len;
            }
            if (sps == null || p >= data.length) {
                return null;
            }
            int numPps = data[p] & 0xFF;
            p += 1;
            byte[] pps = null;
            for (int i = 0; i < numPps; i++) {
                if (p + 2 > data.length) {
                    return null;
                }
                int len = ((data[p] & 0xFF) << 8) | (data[p + 1] & 0xFF);
                p += 2;
                if (len <= 0 || p + len > data.length) {
                    return null;
                }
                if (pps == null) {
                    pps = new byte[len];
                    System.arraycopy(data, p, pps, 0, len);
                }
                p += len;
            }
            if (pps == null) {
                return null;
            }
            return new AvcConfig(lengthSize, sps, pps);
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
