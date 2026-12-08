package io.livebridge.stream;

/**
 * FLV 封装工具。
 *
 * <p>RTMP 的音频（type=8）、视频（type=9）、脚本数据（type=18）消息体与 FLV tag body 是同一套格式，
 * 因此推流转发到 HTTP-FLV 时无需转码或重新解析，只需补上 FLV tag header（11 字节）与
 * PreviousTagSize（4 字节）即可，这也是 HTTP-FLV 能做到低延迟、低 CPU 占用的根本原因。
 *
 * <p>FLV tag 结构：
 * <pre>
 * ┌────────┬──────────────┬─────────────┬──────────────┬───────────────┬───────────┐
 * │ TagType│ DataSize(3B) │ Timestamp(3B)│ TSExp(1B)   │ StreamID(3B=0)│ Data      │
 * └────────┴──────────────┴─────────────┴──────────────┴───────────────┴───────────┘
 * 其后紧跟 4 字节 PreviousTagSize = 11 + DataSize
 * </pre>
 */
public final class FlvTag {

    /** FLV tag 类型：音频。 */
    public static final int TYPE_AUDIO = 8;
    /** FLV tag 类型：视频。 */
    public static final int TYPE_VIDEO = 9;
    /** FLV tag 类型：脚本数据（onMetaData）。 */
    public static final int TYPE_SCRIPT = 18;

    private static final int TAG_HEADER_SIZE = 11;

    private FlvTag() {
    }

    /**
     * 构造 FLV 文件头（9 字节）+ 首个 PreviousTagSize（4 字节），共 13 字节。
     *
     * @param hasAudio 是否包含音频轨
     * @param hasVideo 是否包含视频轨
     */
    public static byte[] fileHeader(boolean hasAudio, boolean hasVideo) {
        byte[] header = new byte[13];
        header[0] = 'F';
        header[1] = 'L';
        header[2] = 'V';
        header[3] = 0x01; // version
        header[4] = (byte) ((hasAudio ? 0x04 : 0) | (hasVideo ? 0x01 : 0));
        // dataOffset = 9（大端 4 字节）
        header[8] = 0x09;
        // PreviousTagSize0 = 0（数组默认值即 0）
        return header;
    }

    /**
     * 把一个 RTMP 消息体封装成完整的 FLV tag（含尾部 PreviousTagSize）。
     *
     * @param type         tag 类型，见 {@link #TYPE_AUDIO} / {@link #TYPE_VIDEO} / {@link #TYPE_SCRIPT}
     * @param timestampMs  时间戳（毫秒）
     * @param payload      消息体
     */
    public static byte[] of(int type, long timestampMs, byte[] payload) {
        return of(type, timestampMs, payload, 0, payload.length);
    }

    /**
     * 同 {@link #of(int, long, byte[])}，但支持只取 payload 的一段。
     */
    public static byte[] of(int type, long timestampMs, byte[] payload, int offset, int length) {
        int ts = (int) (timestampMs & 0xFFFFFFFFL);
        int total = TAG_HEADER_SIZE + length + 4;
        byte[] tag = new byte[total];
        tag[0] = (byte) type;
        tag[1] = (byte) (length >>> 16);
        tag[2] = (byte) (length >>> 8);
        tag[3] = (byte) length;
        tag[4] = (byte) (ts >>> 16);
        tag[5] = (byte) (ts >>> 8);
        tag[6] = (byte) ts;
        tag[7] = (byte) (ts >>> 24); // 时间戳高 8 位
        // tag[8..10]：StreamID，恒为 0
        System.arraycopy(payload, offset, tag, TAG_HEADER_SIZE, length);
        writePreviousTagSize(tag, total - 4, TAG_HEADER_SIZE + length);
        return tag;
    }

    private static void writePreviousTagSize(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }
}
