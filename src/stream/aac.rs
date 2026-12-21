/// AAC 的 AudioSpecificConfig 解析结果，用于生成 ADTS 头。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AacConfig {
    pub object_type: i32,
    pub sample_rate_index: i32,
    pub channel_config: i32,
}

const SAMPLE_RATES: [i32; 16] = [
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350, 0, 0,
    0,
];

impl AacConfig {
    pub fn new(object_type: i32, sample_rate_index: i32, channel_config: i32) -> Self {
        Self {
            object_type,
            sample_rate_index,
            channel_config,
        }
    }

    /// 解析 AAC AudioSpecificConfig（RTMP 音频消息体中 AACPacketType=0 的负载）。
    /// 格式无法用 ADTS 表达时返回 `None`。
    pub fn parse(data: &[u8], offset: usize) -> Option<Self> {
        let mut reader = BitReader::new(data, offset)?;
        let mut object_type = reader.read(5)?;
        if object_type == 31 {
            object_type = 32 + reader.read(6)?;
        }
        let sample_rate_index = reader.read(4)?;
        if sample_rate_index == 15 {
            return None;
        }
        let channel_config = reader.read(4)?;
        if !(1..=4).contains(&object_type) || channel_config <= 0 {
            return None;
        }
        Some(Self {
            object_type,
            sample_rate_index,
            channel_config,
        })
    }

    pub fn sample_rate(&self) -> i32 {
        SAMPLE_RATES
            .get(self.sample_rate_index as usize)
            .copied()
            .unwrap_or(0)
    }
}

struct BitReader<'a> {
    data: &'a [u8],
    bit_pos: usize,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8], byte_offset: usize) -> Option<Self> {
        if byte_offset > data.len() {
            return None;
        }
        Some(Self {
            data,
            bit_pos: byte_offset * 8,
        })
    }

    fn read(&mut self, bits: usize) -> Option<i32> {
        let mut value = 0i32;
        for _ in 0..bits {
            let byte_index = self.bit_pos >> 3;
            let byte = *self.data.get(byte_index)?;
            let bit = (byte >> (7 - (self.bit_pos & 7))) & 0x01;
            value = (value << 1) | bit as i32;
            self.bit_pos += 1;
        }
        Some(value)
    }
}
