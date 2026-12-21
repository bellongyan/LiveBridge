use crate::rtmp::amf::{self, AmfValue};
use crate::rtmp::chunk::{COMMAND_AMF0, SET_PEER_BANDWIDTH, USER_CONTROL, WINDOW_ACK_SIZE};
use std::io;
use tokio::io::AsyncWriteExt;
use tokio::net::tcp::OwnedWriteHalf;

const OUT_CHUNK_SIZE: usize = 128;
const CSID: u8 = 3;

/// RTMP 出站消息编码：按 128 字节 chunk 切开写出。
pub struct RtmpWriter {
    writer: OwnedWriteHalf,
}

impl RtmpWriter {
    pub fn new(writer: OwnedWriteHalf) -> Self {
        Self { writer }
    }

    pub async fn write_raw(&mut self, bytes: &[u8]) -> io::Result<()> {
        self.writer.write_all(bytes).await
    }

    async fn write_message(
        &mut self,
        msg_type: u8,
        stream_id: u32,
        payload: &[u8],
    ) -> io::Result<()> {
        let bytes = encode_message(msg_type, stream_id, payload);
        self.writer.write_all(&bytes).await
    }

    pub async fn send_window_ack_size(&mut self, size: u32) -> io::Result<()> {
        self.write_message(WINDOW_ACK_SIZE, 0, &size.to_be_bytes())
            .await
    }

    pub async fn send_peer_bandwidth(&mut self, size: u32, limit_type: u8) -> io::Result<()> {
        let mut payload = [0u8; 5];
        payload[..4].copy_from_slice(&size.to_be_bytes());
        payload[4] = limit_type;
        self.write_message(SET_PEER_BANDWIDTH, 0, &payload).await
    }

    pub async fn send_stream_begin(&mut self, stream_id: u32) -> io::Result<()> {
        let mut payload = [0u8; 6];
        payload[..2].copy_from_slice(&[0x00, 0x00]);
        payload[2..].copy_from_slice(&stream_id.to_be_bytes());
        self.write_message(USER_CONTROL, 0, &payload).await
    }

    pub async fn send_result(
        &mut self,
        transaction_id: f64,
        values: &[AmfValue],
    ) -> io::Result<()> {
        let mut all = Vec::with_capacity(values.len() + 2);
        all.push(AmfValue::String("_result".to_string()));
        all.push(AmfValue::Number(transaction_id));
        all.extend(values.iter().cloned());
        self.write_message(COMMAND_AMF0, 0, &amf::encode(&all))
            .await
    }

    pub async fn send_error(
        &mut self,
        transaction_id: f64,
        code: &str,
        description: &str,
    ) -> io::Result<()> {
        let info = amf::object(vec![
            ("level", AmfValue::String("error".to_string())),
            ("code", AmfValue::String(code.to_string())),
            ("description", AmfValue::String(description.to_string())),
        ]);
        let payload = amf::encode(&[
            AmfValue::String("_error".to_string()),
            AmfValue::Number(transaction_id),
            AmfValue::Null,
            info,
        ]);
        self.write_message(COMMAND_AMF0, 0, &payload).await
    }

    pub async fn send_on_status(
        &mut self,
        transaction_id: f64,
        level: &str,
        code: &str,
        description: &str,
    ) -> io::Result<()> {
        let info = amf::object(vec![
            ("level", AmfValue::String(level.to_string())),
            ("code", AmfValue::String(code.to_string())),
            ("description", AmfValue::String(description.to_string())),
            ("clientid", AmfValue::String("livebridge".to_string())),
        ]);
        let payload = amf::encode(&[
            AmfValue::String("onStatus".to_string()),
            AmfValue::Number(transaction_id),
            AmfValue::Null,
            info,
        ]);
        self.write_message(COMMAND_AMF0, 0, &payload).await
    }
}

pub fn encode_message(msg_type: u8, stream_id: u32, payload: &[u8]) -> Vec<u8> {
    let total = payload.len();
    let mut out = Vec::with_capacity(total + 32);
    let mut offset = 0usize;
    let mut first = true;
    loop {
        if first {
            out.push(CSID);
            out.extend_from_slice(&[0, 0, 0]);
            out.push(((total >> 16) & 0xFF) as u8);
            out.push(((total >> 8) & 0xFF) as u8);
            out.push((total & 0xFF) as u8);
            out.push(msg_type);
            out.extend_from_slice(&stream_id.to_le_bytes());
            first = false;
        } else {
            out.push(0xC0 | CSID);
        }
        let length = OUT_CHUNK_SIZE.min(total - offset);
        out.extend_from_slice(&payload[offset..offset + length]);
        offset += length;
        if offset >= total {
            break;
        }
    }
    out
}
