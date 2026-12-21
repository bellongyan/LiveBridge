use bytes::{BufMut, Bytes, BytesMut};

pub const TYPE_AUDIO: u8 = 8;
pub const TYPE_VIDEO: u8 = 9;
pub const TYPE_SCRIPT: u8 = 18;

const TAG_HEADER_SIZE: usize = 11;

/// FLV 文件头（9 字节）+ 首个 PreviousTagSize（4 字节），共 13 字节。
pub fn file_header(has_audio: bool, has_video: bool) -> [u8; 13] {
    let mut header = [0u8; 13];
    header[0] = b'F';
    header[1] = b'L';
    header[2] = b'V';
    header[3] = 0x01;
    header[4] = (if has_audio { 0x04 } else { 0 }) | (if has_video { 0x01 } else { 0 });
    header[8] = 0x09;
    header
}

/// 把一个 RTMP 消息体封装成完整的 FLV tag（含尾部 PreviousTagSize）。
pub fn tag(tag_type: u8, timestamp_ms: i64, payload: &[u8]) -> Bytes {
    let ts = timestamp_ms as u32;
    let len = payload.len();
    let total = TAG_HEADER_SIZE + len + 4;
    let mut out = BytesMut::with_capacity(total);
    out.put_u8(tag_type);
    out.put_u8(((len >> 16) & 0xFF) as u8);
    out.put_u8(((len >> 8) & 0xFF) as u8);
    out.put_u8((len & 0xFF) as u8);
    out.put_u8(((ts >> 16) & 0xFF) as u8);
    out.put_u8(((ts >> 8) & 0xFF) as u8);
    out.put_u8((ts & 0xFF) as u8);
    out.put_u8(((ts >> 24) & 0xFF) as u8);
    // StreamID 恒为 0
    out.put_slice(&[0, 0, 0]);
    out.put_slice(payload);
    out.put_u32(TAG_HEADER_SIZE as u32 + len as u32);
    out.freeze()
}
