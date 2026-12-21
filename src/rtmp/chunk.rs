use std::collections::HashMap;
use tracing::debug;

pub const SET_CHUNK_SIZE: u8 = 1;
pub const ABORT: u8 = 2;
pub const ACKNOWLEDGEMENT: u8 = 3;
pub const USER_CONTROL: u8 = 4;
pub const WINDOW_ACK_SIZE: u8 = 5;
pub const SET_PEER_BANDWIDTH: u8 = 6;
pub const AUDIO: u8 = 8;
pub const VIDEO: u8 = 9;
pub const DATA_AMF3: u8 = 15;
pub const SHARED_OBJECT_AMF3: u8 = 16;
pub const COMMAND_AMF3: u8 = 17;
pub const DATA_AMF0: u8 = 18;
pub const SHARED_OBJECT_AMF0: u8 = 19;
pub const COMMAND_AMF0: u8 = 20;

const DEFAULT_CHUNK_SIZE: usize = 128;
const MAX_MESSAGE_SIZE: i64 = 16 * 1024 * 1024;

#[derive(Debug, Clone)]
pub struct RtmpMessage {
    pub msg_type: u8,
    pub stream_id: u32,
    pub timestamp: i64,
    pub payload: Vec<u8>,
}

#[derive(Clone, Default)]
struct ChunkStreamState {
    timestamp: i64,
    timestamp_delta: i64,
    message_length: i64,
    message_type: u8,
    message_stream_id: u32,
    extended_timestamp: bool,
    payload: Option<Vec<u8>>,
    payload_size: usize,
}

/// RTMP Chunk 流解码器：把 chunk 流重组成完整的 `RtmpMessage`。
/// 采用「先试探、后提交」：只有整块 payload 都在缓冲区里才修改状态并消费字节。
pub struct RtmpChunkDecoder {
    chunk_size: usize,
    chunk_streams: HashMap<u32, ChunkStreamState>,
}

impl Default for RtmpChunkDecoder {
    fn default() -> Self {
        Self::new()
    }
}

impl RtmpChunkDecoder {
    pub fn new() -> Self {
        Self {
            chunk_size: DEFAULT_CHUNK_SIZE,
            chunk_streams: HashMap::new(),
        }
    }

    /// 尝试解出一个 chunk。
    /// 返回 `Ok(None)` 表示数据不足（不消费任何字节）；
    /// 返回 `Ok(Some((message, consumed)))` 表示已消费 `consumed` 字节，并可能产出一个完整消息。
    pub fn decode(&mut self, data: &[u8]) -> Result<Option<(Option<RtmpMessage>, usize)>, String> {
        if data.is_empty() {
            return Ok(None);
        }
        let mut pos = 0usize;
        let first = data[pos];
        pos += 1;
        let fmt = (first >> 6) & 0x03;
        let mut csid = (first & 0x3F) as u32;
        if csid == 0 {
            if data.len() - pos < 1 {
                return Ok(None);
            }
            csid = 64 + data[pos] as u32;
            pos += 1;
        } else if csid == 1 {
            if data.len() - pos < 2 {
                return Ok(None);
            }
            let low = data[pos] as u32;
            let high = data[pos + 1] as u32;
            pos += 2;
            csid = 64 + low + (high << 8);
        }

        // 只取标量快照，避免大帧续包时反复克隆半个 payload
        let (
            ex_timestamp,
            ex_delta,
            ex_length,
            ex_type,
            ex_stream_id,
            ex_extended,
            ex_has_payload,
            ex_payload_size,
        ) = match self.chunk_streams.get(&csid) {
            Some(cs) => (
                cs.timestamp,
                cs.timestamp_delta,
                cs.message_length,
                cs.message_type,
                cs.message_stream_id,
                cs.extended_timestamp,
                cs.payload.is_some(),
                cs.payload_size,
            ),
            None => (0, 0, 0, 0, 0, false, false, 0),
        };
        let payload_cleared = fmt == 0;
        let current_has_payload = !payload_cleared && ex_has_payload;

        let mut timestamp = ex_timestamp;
        let mut timestamp_delta = ex_delta;
        let mut message_length = ex_length;
        let mut message_type = ex_type;
        let mut final_stream_id = ex_stream_id;
        let mut extended = ex_extended;

        match fmt {
            0 => {
                if data.len() - pos < 11 {
                    return Ok(None);
                }
                let ts24 = read_u24(&data[pos..]);
                pos += 3;
                message_length = read_u24(&data[pos..]);
                pos += 3;
                message_type = data[pos];
                pos += 1;
                let mut msid_bytes = [0u8; 4];
                msid_bytes.copy_from_slice(&data[pos..pos + 4]);
                final_stream_id = u32::from_le_bytes(msid_bytes);
                pos += 4;
                timestamp_delta = 0;
                if ts24 == 0xFFFFFF {
                    if data.len() - pos < 4 {
                        return Ok(None);
                    }
                    let mut b = [0u8; 4];
                    b.copy_from_slice(&data[pos..pos + 4]);
                    timestamp = u32::from_be_bytes(b) as i64;
                    pos += 4;
                    extended = true;
                } else {
                    timestamp = ts24;
                    extended = false;
                }
            }
            1 => {
                if data.len() - pos < 7 {
                    return Ok(None);
                }
                timestamp_delta = read_u24(&data[pos..]);
                pos += 3;
                message_length = read_u24(&data[pos..]);
                pos += 3;
                message_type = data[pos];
                pos += 1;
                if timestamp_delta == 0xFFFFFF {
                    if data.len() - pos < 4 {
                        return Ok(None);
                    }
                    timestamp_delta = read_u32_be(&data[pos..]) as i64;
                    pos += 4;
                    extended = true;
                } else {
                    extended = false;
                }
                timestamp = ex_timestamp + timestamp_delta;
            }
            2 => {
                if data.len() - pos < 3 {
                    return Ok(None);
                }
                timestamp_delta = read_u24(&data[pos..]);
                pos += 3;
                if timestamp_delta == 0xFFFFFF {
                    if data.len() - pos < 4 {
                        return Ok(None);
                    }
                    timestamp_delta = read_u32_be(&data[pos..]) as i64;
                    pos += 4;
                    extended = true;
                } else {
                    extended = false;
                }
                timestamp = ex_timestamp + timestamp_delta;
            }
            _ => {
                if extended {
                    if data.len() - pos < 4 {
                        return Ok(None);
                    }
                    pos += 4;
                }
                if !current_has_payload {
                    timestamp = ex_timestamp + ex_delta;
                    timestamp_delta = ex_delta;
                }
            }
        }

        if !(0..=MAX_MESSAGE_SIZE).contains(&message_length) {
            return Err(format!("RTMP 消息长度非法: {}", message_length));
        }

        let already_read = if current_has_payload {
            ex_payload_size
        } else {
            0
        };
        let remaining = message_length - already_read as i64;
        let to_read = (self.chunk_size as i64).min(remaining.max(0)) as usize;
        if data.len() - pos < to_read {
            return Ok(None);
        }

        // —— 数据齐备，提交状态 ——
        let entry = self.chunk_streams.entry(csid).or_default();
        entry.timestamp = timestamp;
        entry.timestamp_delta = timestamp_delta;
        entry.message_length = message_length;
        entry.message_type = message_type;
        entry.message_stream_id = final_stream_id;
        entry.extended_timestamp = extended;
        if payload_cleared {
            entry.payload = None;
            entry.payload_size = 0;
        }
        if entry.payload.is_none() {
            entry.payload = Some(vec![0u8; message_length as usize]);
            entry.payload_size = 0;
        }
        {
            let payload = entry.payload.as_mut().unwrap();
            let start = entry.payload_size;
            payload[start..start + to_read].copy_from_slice(&data[pos..pos + to_read]);
            entry.payload_size += to_read;
        }

        let consumed = pos + to_read;
        if entry.payload_size >= message_length as usize {
            let full_payload = entry.payload.take().unwrap_or_default();
            entry.payload_size = 0;
            if message_type == SET_CHUNK_SIZE {
                if full_payload.len() >= 4 {
                    let new_size = (((full_payload[0] & 0x7F) as usize) << 24)
                        | ((full_payload[1] as usize) << 16)
                        | ((full_payload[2] as usize) << 8)
                        | (full_payload[3] as usize);
                    if new_size > 0 {
                        self.chunk_size = new_size;
                        debug!("RTMP Set Chunk Size -> {}", new_size);
                    }
                }
                Ok(Some((None, consumed)))
            } else {
                Ok(Some((
                    Some(RtmpMessage {
                        msg_type: message_type,
                        stream_id: final_stream_id,
                        timestamp,
                        payload: full_payload,
                    }),
                    consumed,
                )))
            }
        } else {
            Ok(Some((None, consumed)))
        }
    }
}

fn read_u24(data: &[u8]) -> i64 {
    ((data[0] as i64) << 16) | ((data[1] as i64) << 8) | data[2] as i64
}

fn read_u32_be(data: &[u8]) -> u32 {
    u32::from_be_bytes([data[0], data[1], data[2], data[3]])
}
