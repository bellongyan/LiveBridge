/// H.264 的 AVCDecoderConfigurationRecord 解析结果（SPS/PPS）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AvcConfig {
    pub length_size: usize,
    pub sps: Vec<u8>,
    pub pps: Vec<u8>,
}

impl AvcConfig {
    pub fn new(length_size: usize, sps: Vec<u8>, pps: Vec<u8>) -> Self {
        Self {
            length_size,
            sps,
            pps,
        }
    }

    /// 解析 AVCDecoderConfigurationRecord（跳过 FLV VideoTagHeader 的 5 字节）。
    pub fn parse(data: &[u8], offset: usize) -> Option<Self> {
        let mut p = offset;
        if p + 7 > data.len() {
            return None;
        }
        let length_size = (data[p + 4] & 0x03) as usize + 1;
        let num_sps = (data[p + 5] & 0x1F) as usize;
        p += 6;
        let mut sps: Option<Vec<u8>> = None;
        for _ in 0..num_sps {
            if p + 2 > data.len() {
                return None;
            }
            let len = ((data[p] as usize) << 8) | data[p + 1] as usize;
            p += 2;
            if len == 0 || p + len > data.len() {
                return None;
            }
            if sps.is_none() {
                sps = Some(data[p..p + len].to_vec());
            }
            p += len;
        }
        let sps = sps?;
        if p >= data.len() {
            return None;
        }
        let num_pps = data[p] as usize;
        p += 1;
        let mut pps: Option<Vec<u8>> = None;
        for _ in 0..num_pps {
            if p + 2 > data.len() {
                return None;
            }
            let len = ((data[p] as usize) << 8) | data[p + 1] as usize;
            p += 2;
            if len == 0 || p + len > data.len() {
                return None;
            }
            if pps.is_none() {
                pps = Some(data[p..p + len].to_vec());
            }
            p += len;
        }
        let pps = pps?;
        Some(Self {
            length_size,
            sps,
            pps,
        })
    }
}
