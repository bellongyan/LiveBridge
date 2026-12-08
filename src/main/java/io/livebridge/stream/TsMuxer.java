package io.livebridge.stream;

import java.io.ByteArrayOutputStream;

/**
 * 极简 MPEG-TS 复用器（HLS 切片用）。
 *
 * <p>只做 HLS 必需的部分：PAT / PMT + 单路 H.264 视频 PES + 单路 AAC 音频 PES。
 * 每个 TS 包固定 188 字节，视频 PES 首包携带 PCR（节目时钟参考）。
 *
 * <p>TS 包结构：
 * <pre>
 * sync(0x47) | TEI/PUSI/priority | PID(13bit) | scrambling/AF/Priority | CC(4bit) | [AF] | payload
 * </pre>
 */
final class TsMuxer {

    static final int PACKET_SIZE = 188;

    private static final int PID_PAT = 0x0000;
    private static final int PID_PMT = 0x1000;
    private static final int PID_VIDEO = 0x0100;
    private static final int PID_AUDIO = 0x0101;

    /** ISO/IEC 13818-1 中 H.264 的 stream_type。 */
    private static final int STREAM_TYPE_H264 = 0x1B;
    /** ISO/IEC 13818-1 中 AAC（ADTS）的 stream_type。 */
    private static final int STREAM_TYPE_AAC = 0x0F;

    private static final byte[] EMPTY = new byte[0];

    private final ByteArrayOutputStream out = new ByteArrayOutputStream(512 * 1024);
    /** 每个 PID 的连续性计数器（4 bit 循环）。 */
    private final byte[] continuity = new byte[0x2000];

    /** 开始一个新切片：清空缓冲并写入 PAT/PMT。 */
    void startSegment() {
        out.reset();
        writePat();
        writePmt();
    }

    /** 取出当前切片已复用的 TS 数据，并清空缓冲。 */
    byte[] take() {
        if (out.size() == 0) {
            return EMPTY;
        }
        byte[] data = out.toByteArray();
        out.reset();
        return data;
    }

    /**
     * 写入一个视频访问单元。
     *
     * @param pts90k   显示时间戳（90kHz）
     * @param dts90k   解码时间戳（90kHz）
     * @param keyframe 是否为关键帧（决定是否置随机访问标志）
     * @param annexB   Annex-B 格式的 H.264 数据（含起始码）
     */
    void writeVideo(long pts90k, long dts90k, boolean keyframe, byte[] annexB) {
        byte[] pes = buildPes(0xE0, pts90k, dts90k, annexB, true);
        writePes(PID_VIDEO, pes, dts90k, keyframe);
    }

    /**
     * 写入一个音频访问单元。
     *
     * @param pts90k   时间戳（90kHz）
     * @param adtsFrame 已带 ADTS 头的 AAC 帧
     */
    void writeAudio(long pts90k, byte[] adtsFrame) {
        byte[] pes = buildPes(0xC0, pts90k, -1, adtsFrame, false);
        writePes(PID_AUDIO, pes, -1, false);
    }

    // ------------------------------------------------------------------
    // PSI（PAT / PMT）
    // ------------------------------------------------------------------

    private void writePat() {
        byte[] section = new byte[16];
        section[0] = 0x00;                       // table_id = PAT
        section[1] = (byte) 0xB0;                // section_syntax_indicator=1, '0', '11'
        section[2] = 13;                         // section_length
        section[3] = 0x00;                       // transport_stream_id
        section[4] = 0x01;
        section[5] = (byte) 0xC1;                // '11' + version 0 + current_next 1
        section[6] = 0x00;                       // section_number
        section[7] = 0x00;                       // last_section_number
        section[8] = 0x00;                       // program_number = 1
        section[9] = 0x01;
        section[10] = (byte) (0xE0 | (PID_PMT >> 8));
        section[11] = (byte) (PID_PMT & 0xFF);
        writeCrc(section, 12);
        writeSection(PID_PAT, section);
    }

    private void writePmt() {
        byte[] section = new byte[26];
        section[0] = 0x02;                       // table_id = PMT
        section[1] = (byte) 0xB0;
        section[2] = 23;                         // section_length
        section[3] = 0x00;                       // program_number = 1
        section[4] = 0x01;
        section[5] = (byte) 0xC1;
        section[6] = 0x00;
        section[7] = 0x00;
        section[8] = (byte) (0xE0 | (PID_VIDEO >> 8)); // PCR_PID
        section[9] = (byte) (PID_VIDEO & 0xFF);
        section[10] = (byte) 0xF0;               // program_info_length = 0
        section[11] = 0x00;
        // 视频流
        section[12] = STREAM_TYPE_H264;
        section[13] = (byte) (0xE0 | (PID_VIDEO >> 8));
        section[14] = (byte) (PID_VIDEO & 0xFF);
        section[15] = (byte) 0xF0;
        section[16] = 0x00;
        // 音频流
        section[17] = STREAM_TYPE_AAC;
        section[18] = (byte) (0xE0 | (PID_AUDIO >> 8));
        section[19] = (byte) (PID_AUDIO & 0xFF);
        section[20] = (byte) 0xF0;
        section[21] = 0x00;
        writeCrc(section, 22);
        writeSection(PID_PMT, section);
    }

    /** 写一个 PSI section 到 TS 包（payload 空闲部分用 0xFF 填充）。 */
    private void writeSection(int pid, byte[] section) {
        byte[] packet = new byte[PACKET_SIZE];
        java.util.Arrays.fill(packet, (byte) 0xFF);
        packet[0] = 0x47;
        packet[1] = (byte) (0x40 | ((pid >> 8) & 0x1F)); // payload_unit_start_indicator = 1
        packet[2] = (byte) (pid & 0xFF);
        packet[3] = (byte) (0x10 | nextContinuity(pid));
        packet[4] = 0x00;                        // pointer_field
        System.arraycopy(section, 0, packet, 5, section.length);
        out.write(packet, 0, PACKET_SIZE);
    }

    // ------------------------------------------------------------------
    // PES
    // ------------------------------------------------------------------

    /**
     * 构造 PES 包。
     *
     * @param streamId 0xE0 视频 / 0xC0 音频
     * @param pts90k   显示时间戳
     * @param dts90k   解码时间戳，负数表示只有 PTS
     * @param payload  ES 数据
     * @param video    是否为视频（视频超过 64KB 时 PES_packet_length 允许写 0）
     */
    private static byte[] buildPes(int streamId, long pts90k, long dts90k, byte[] payload, boolean video) {
        boolean hasDts = dts90k >= 0 && dts90k != pts90k;
        int headerDataLength = hasDts ? 10 : 5;
        int packetLength = 3 + headerDataLength + payload.length;
        byte[] pes = new byte[6 + 3 + headerDataLength + payload.length];

        pes[0] = 0x00;
        pes[1] = 0x00;
        pes[2] = 0x01;
        pes[3] = (byte) streamId;
        int lengthField = (video && packetLength > 0xFFFF) ? 0 : packetLength;
        pes[4] = (byte) (lengthField >> 8);
        pes[5] = (byte) lengthField;
        pes[6] = (byte) 0x80;                    // '10' + scrambling 00 + priority 0
        pes[7] = (byte) (hasDts ? 0xC0 : 0x80);  // PTS_DTS_flags
        pes[8] = (byte) headerDataLength;

        int p = 9;
        if (hasDts) {
            writeTimestamp(pes, p, 0x30, pts90k);
            p += 5;
            writeTimestamp(pes, p, 0x10, dts90k);
            p += 5;
        } else {
            writeTimestamp(pes, p, 0x20, pts90k);
            p += 5;
        }
        System.arraycopy(payload, 0, pes, p, payload.length);
        return pes;
    }

    /** 写入 33 bit 的 PTS/DTS 字段。 */
    private static void writeTimestamp(byte[] target, int offset, int prefix, long timestamp) {
        long v = timestamp & 0x1FFFFFFFFL;
        target[offset] = (byte) ((prefix << 4) | ((v >> 29) & 0x0E) | 0x01);
        target[offset + 1] = (byte) (v >> 22);
        target[offset + 2] = (byte) (((v >> 14) & 0xFE) | 0x01);
        target[offset + 3] = (byte) (v >> 7);
        target[offset + 4] = (byte) (((v << 1) & 0xFE) | 0x01);
    }

    /**
     * 把一个 PES 包切成若干 TS 包，必要时用适配域做填充，并在首包写入 PCR。
     *
     * @param pcr90k PCR（90kHz），负数表示本包不携带 PCR
     */
    private void writePes(int pid, byte[] pes, long pcr90k, boolean randomAccess) {
        int offset = 0;
        boolean first = true;
        while (offset < pes.length) {
            boolean withPcr = first && pcr90k >= 0;
            int capacity = withPcr ? 176 : 184;   // 带 PCR 时适配域固定占 8 字节
            int payloadLength = Math.min(capacity, pes.length - offset);
            // 适配域总字节数（含 adaptation_field_length 本身）= 184 - 负载长度
            int adaptationTotal = PACKET_SIZE - 4 - payloadLength;

            byte[] packet = new byte[PACKET_SIZE];
            packet[0] = 0x47;
            packet[1] = (byte) ((first ? 0x40 : 0x00) | ((pid >> 8) & 0x1F));
            packet[2] = (byte) (pid & 0xFF);
            // adaptation_field_control：'11'(0x30) = 适配域 + 负载，'01'(0x10) = 只有负载。
            // 写成 0x20（'10' = 只有适配域）的话，解复用器会认为这个包没有数据，
            // 把所有视频包直接丢掉 —— 症状是切片结构看着正常，播放器却解不出画面。
            packet[3] = (byte) ((adaptationTotal > 0 ? 0x30 : 0x10) | nextContinuity(pid));

            int index = 4;
            if (adaptationTotal > 0) {
                packet[index++] = (byte) (adaptationTotal - 1); // adaptation_field_length
                if (adaptationTotal >= 2) {
                    int flags = 0;
                    if (withPcr) {
                        flags |= 0x10;
                    }
                    if (first && randomAccess) {
                        flags |= 0x40; // random_access_indicator
                    }
                    packet[index++] = (byte) flags;
                    if (withPcr) {
                        writePcr(packet, index, pcr90k);
                        index += 6;
                    }
                    while (index < 4 + adaptationTotal) {
                        packet[index++] = (byte) 0xFF; // stuffing
                    }
                }
            }
            System.arraycopy(pes, offset, packet, index, payloadLength);
            out.write(packet, 0, PACKET_SIZE);

            offset += payloadLength;
            first = false;
        }
    }

    /** 写入 6 字节 PCR（33 bit base + 9 bit extension）。 */
    private static void writePcr(byte[] target, int offset, long pcr90k) {
        long base = (pcr90k * 300L) & 0x1FFFFFFFFL;
        int extension = 0;
        target[offset] = (byte) (base >> 25);
        target[offset + 1] = (byte) (base >> 17);
        target[offset + 2] = (byte) (base >> 9);
        target[offset + 3] = (byte) (base >> 1);
        target[offset + 4] = (byte) (((base & 0x01) << 7) | 0x7E | ((extension >> 8) & 0x01));
        target[offset + 5] = (byte) (extension & 0xFF);
    }

    private int nextContinuity(int pid) {
        int value = continuity[pid] & 0x0F;
        continuity[pid] = (byte) ((value + 1) & 0x0F);
        return value;
    }

    /** MPEG-2 CRC32（多项式 0x04C11DB7，非反射，初值全 1，无末尾异或）。 */
    private static void writeCrc(byte[] target, int crcOffset) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < crcOffset; i++) {
            crc ^= (target[i] & 0xFF) << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
        }
        target[crcOffset] = (byte) (crc >>> 24);
        target[crcOffset + 1] = (byte) (crc >>> 16);
        target[crcOffset + 2] = (byte) (crc >>> 8);
        target[crcOffset + 3] = (byte) crc;
    }
}
