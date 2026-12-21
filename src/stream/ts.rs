/// 极简 MPEG-TS 复用器（HLS 切片用）。
/// 只做 HLS 必需的部分：PAT / PMT + 单路 H.264 视频 PES + 单路 AAC 音频 PES。
pub const PACKET_SIZE: usize = 188;

const PID_PAT: u16 = 0x0000;
const PID_PMT: u16 = 0x1000;
const PID_VIDEO: u16 = 0x0100;
const PID_AUDIO: u16 = 0x0101;

const STREAM_TYPE_H264: u8 = 0x1B;
const STREAM_TYPE_AAC: u8 = 0x0F;

pub struct TsMuxer {
    out: Vec<u8>,
    continuity: Vec<u8>,
}

impl Default for TsMuxer {
    fn default() -> Self {
        Self::new()
    }
}

impl TsMuxer {
    pub fn new() -> Self {
        Self {
            out: Vec::with_capacity(512 * 1024),
            continuity: vec![0u8; 0x2000],
        }
    }

    /// 开始一个新切片：清空缓冲并写入 PAT/PMT。
    pub fn start_segment(&mut self) {
        self.out.clear();
        self.write_pat();
        self.write_pmt();
    }

    /// 取出当前切片已复用的 TS 数据，并清空缓冲。
    pub fn take(&mut self) -> Vec<u8> {
        if self.out.is_empty() {
            return Vec::new();
        }
        std::mem::take(&mut self.out)
    }

    pub fn write_video(&mut self, pts90k: i64, dts90k: i64, keyframe: bool, annex_b: &[u8]) {
        let pes = build_pes(0xE0, pts90k, dts90k, annex_b, true);
        self.write_pes(PID_VIDEO, &pes, dts90k, keyframe);
    }

    pub fn write_audio(&mut self, pts90k: i64, adts_frame: &[u8]) {
        let pes = build_pes(0xC0, pts90k, -1, adts_frame, false);
        self.write_pes(PID_AUDIO, &pes, -1, false);
    }

    fn write_pat(&mut self) {
        let mut section = [0u8; 16];
        section[0] = 0x00;
        section[1] = 0xB0;
        section[2] = 13;
        section[3] = 0x00;
        section[4] = 0x01;
        section[5] = 0xC1;
        section[6] = 0x00;
        section[7] = 0x00;
        section[8] = 0x00;
        section[9] = 0x01;
        section[10] = 0xE0 | ((PID_PMT >> 8) as u8);
        section[11] = PID_PMT as u8;
        write_crc(&mut section, 12);
        self.write_section(PID_PAT, &section);
    }

    fn write_pmt(&mut self) {
        let mut section = [0u8; 26];
        section[0] = 0x02;
        section[1] = 0xB0;
        section[2] = 23;
        section[3] = 0x00;
        section[4] = 0x01;
        section[5] = 0xC1;
        section[6] = 0x00;
        section[7] = 0x00;
        section[8] = 0xE0 | ((PID_VIDEO >> 8) as u8);
        section[9] = PID_VIDEO as u8;
        section[10] = 0xF0;
        section[11] = 0x00;
        section[12] = STREAM_TYPE_H264;
        section[13] = 0xE0 | ((PID_VIDEO >> 8) as u8);
        section[14] = PID_VIDEO as u8;
        section[15] = 0xF0;
        section[16] = 0x00;
        section[17] = STREAM_TYPE_AAC;
        section[18] = 0xE0 | ((PID_AUDIO >> 8) as u8);
        section[19] = PID_AUDIO as u8;
        section[20] = 0xF0;
        section[21] = 0x00;
        write_crc(&mut section, 22);
        self.write_section(PID_PMT, &section);
    }

    fn write_section(&mut self, pid: u16, section: &[u8]) {
        let mut packet = [0xFFu8; PACKET_SIZE];
        packet[0] = 0x47;
        packet[1] = 0x40 | (((pid >> 8) & 0x1F) as u8);
        packet[2] = (pid & 0xFF) as u8;
        packet[3] = 0x10 | self.next_continuity(pid);
        packet[4] = 0x00;
        packet[5..5 + section.len()].copy_from_slice(section);
        self.out.extend_from_slice(&packet);
    }

    fn write_pes(&mut self, pid: u16, pes: &[u8], pcr90k: i64, random_access: bool) {
        let mut offset = 0usize;
        let mut first = true;
        while offset < pes.len() {
            let with_pcr = first && pcr90k >= 0;
            let capacity = if with_pcr { 176 } else { 184 };
            let payload_length = capacity.min(pes.len() - offset);
            let adaptation_total = PACKET_SIZE - 4 - payload_length;

            let mut packet = [0u8; PACKET_SIZE];
            packet[0] = 0x47;
            packet[1] = (if first { 0x40 } else { 0x00 }) | (((pid >> 8) & 0x1F) as u8);
            packet[2] = (pid & 0xFF) as u8;
            packet[3] =
                (if adaptation_total > 0 { 0x30 } else { 0x10 }) | self.next_continuity(pid);

            let mut index = 4usize;
            if adaptation_total > 0 {
                packet[index] = (adaptation_total - 1) as u8;
                index += 1;
                if adaptation_total >= 2 {
                    let mut flags = 0u8;
                    if with_pcr {
                        flags |= 0x10;
                    }
                    if first && random_access {
                        flags |= 0x40;
                    }
                    packet[index] = flags;
                    index += 1;
                    if with_pcr {
                        write_pcr(&mut packet, index, pcr90k);
                        index += 6;
                    }
                    while index < 4 + adaptation_total {
                        packet[index] = 0xFF;
                        index += 1;
                    }
                }
            }
            packet[index..index + payload_length]
                .copy_from_slice(&pes[offset..offset + payload_length]);
            self.out.extend_from_slice(&packet);

            offset += payload_length;
            first = false;
        }
    }

    fn next_continuity(&mut self, pid: u16) -> u8 {
        let index = pid as usize;
        let value = self.continuity[index] & 0x0F;
        self.continuity[index] = (value + 1) & 0x0F;
        value
    }
}

fn build_pes(stream_id: u8, pts90k: i64, dts90k: i64, payload: &[u8], video: bool) -> Vec<u8> {
    let has_dts = dts90k >= 0 && dts90k != pts90k;
    let header_data_length = if has_dts { 10usize } else { 5usize };
    let packet_length = 3 + header_data_length + payload.len();
    let mut pes = Vec::with_capacity(6 + 3 + header_data_length + payload.len());

    pes.extend_from_slice(&[0x00, 0x00, 0x01, stream_id]);
    let length_field = if video && packet_length > 0xFFFF {
        0
    } else {
        packet_length
    };
    pes.push(((length_field >> 8) & 0xFF) as u8);
    pes.push((length_field & 0xFF) as u8);
    pes.push(0x80);
    pes.push(if has_dts { 0xC0 } else { 0x80 });
    pes.push(header_data_length as u8);

    if has_dts {
        write_timestamp(&mut pes, 0x3, pts90k);
        write_timestamp(&mut pes, 0x1, dts90k);
    } else {
        write_timestamp(&mut pes, 0x2, pts90k);
    }
    pes.extend_from_slice(payload);
    pes
}

fn write_timestamp(target: &mut Vec<u8>, prefix: u8, timestamp: i64) {
    let v = (timestamp as u64) & 0x1_FFFF_FFFF;
    target.push((((prefix as u64) << 4) | ((v >> 29) & 0x0E) | 0x01) as u8);
    target.push((v >> 22) as u8);
    target.push((((v >> 14) & 0xFE) | 0x01) as u8);
    target.push((v >> 7) as u8);
    target.push((((v << 1) & 0xFE) | 0x01) as u8);
}

fn write_pcr(target: &mut [u8], offset: usize, pcr90k: i64) {
    let base = ((pcr90k * 300) as u64) & 0x1_FFFF_FFFF;
    let extension = 0u64;
    target[offset] = (base >> 25) as u8;
    target[offset + 1] = (base >> 17) as u8;
    target[offset + 2] = (base >> 9) as u8;
    target[offset + 3] = (base >> 1) as u8;
    target[offset + 4] = ((((base & 0x01) << 7) | 0x7E) | ((extension >> 8) & 0x01)) as u8;
    target[offset + 5] = (extension & 0xFF) as u8;
}

fn write_crc(target: &mut [u8], crc_offset: usize) {
    let mut crc: u32 = 0xFFFF_FFFF;
    for &byte in &target[..crc_offset] {
        crc ^= (byte as u32) << 24;
        for _ in 0..8 {
            if crc & 0x8000_0000 != 0 {
                crc = (crc << 1) ^ 0x04C1_1DB7;
            } else {
                crc <<= 1;
            }
        }
    }
    target[crc_offset] = (crc >> 24) as u8;
    target[crc_offset + 1] = (crc >> 16) as u8;
    target[crc_offset + 2] = (crc >> 8) as u8;
    target[crc_offset + 3] = crc as u8;
}
