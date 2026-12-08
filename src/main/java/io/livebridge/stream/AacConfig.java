package io.livebridge.stream;

/**
 * AAC 的 AudioSpecificConfig 解析结果，用于生成 ADTS 头。
 *
 * @param objectType     音频对象类型（AAC-LC = 2）
 * @param sampleRateIndex 采样率索引（ADTS 4 bit 字段）
 * @param channelConfig  声道配置（1=单声道，2=立体声）
 */
public record AacConfig(int objectType, int sampleRateIndex, int channelConfig) {

    /** ADTS 中 4 bit 采样率索引对应的采样率。 */
    private static final int[] SAMPLE_RATES = {
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
            16000, 12000, 11025, 8000, 7350, 0, 0, 0
    };

    /**
     * 解析 AAC AudioSpecificConfig（RTMP 音频消息体中 AACPacketType=0 的负载）。
     *
     * <pre>
     * audioObjectType(5, 值为 31 时再读 6 位) samplingFrequencyIndex(4, 值为 15 时再读 24 位显式频率)
     * channelConfiguration(4) ...
     * </pre>
     *
     * @return 解析结果；格式无法用 ADTS 表达时返回 {@code null}
     */
    public static AacConfig parse(byte[] data, int offset) {
        try {
            BitReader reader = new BitReader(data, offset);
            int objectType = reader.read(5);
            if (objectType == 31) {
                objectType = 32 + reader.read(6);
            }
            int sampleRateIndex = reader.read(4);
            if (sampleRateIndex == 15) {
                // 显式频率无法写入 ADTS 的 4 bit 索引，放弃 HLS 音频封装
                return null;
            }
            int channelConfig = reader.read(4);
            if (objectType <= 0 || objectType > 4 || channelConfig <= 0) {
                return null;
            }
            return new AacConfig(objectType, sampleRateIndex, channelConfig);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    public int sampleRate() {
        return SAMPLE_RATES[sampleRateIndex];
    }

    /** 极简 MSB-first 位读取器。 */
    private static final class BitReader {
        private final byte[] data;
        private int bitPos;

        BitReader(byte[] data, int byteOffset) {
            this.data = data;
            this.bitPos = byteOffset * 8;
        }

        int read(int bits) {
            int value = 0;
            for (int i = 0; i < bits; i++) {
                int byteIndex = bitPos >>> 3;
                if (byteIndex >= data.length) {
                    throw new IllegalStateException("AudioSpecificConfig 数据不足");
                }
                int bit = (data[byteIndex] >>> (7 - (bitPos & 7))) & 0x01;
                value = (value << 1) | bit;
                bitPos++;
            }
            return value;
        }
    }
}
