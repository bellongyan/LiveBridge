use crate::api::AppState;
use axum::body::Bytes;
use axum::extract::ws::{CloseFrame, Message, Utf8Bytes, WebSocket, WebSocketUpgrade};
use axum::extract::{ConnectInfo, Path, State};
use axum::response::Response;
use std::net::SocketAddr;
use std::time::Duration;
use tokio_util::sync::CancellationToken;
use tracing::{debug, info, warn};

const MAX_BODY_BYTES: usize = 16 * 1024 * 1024;
const MAX_FRAME_PAYLOAD: usize = 16 * 1024 * 1024;
const HEADER_BYTES: usize = 9;

/// WebSocket 推流接入：`ws://host:8080/ws/publish/{stream_key}`
pub async fn publish(
    ws: WebSocketUpgrade,
    Path(stream_key): Path<String>,
    State(state): State<AppState>,
    connect_info: ConnectInfo<SocketAddr>,
) -> Response {
    let remote = connect_info.0.to_string();
    ws.max_message_size(MAX_FRAME_PAYLOAD)
        .max_frame_size(MAX_FRAME_PAYLOAD)
        .on_upgrade(move |socket| handle_socket(socket, state, stream_key, remote))
}

async fn close_with(socket: &mut WebSocket, code: u16, reason: &'static str) {
    let _ = socket
        .send(Message::Close(Some(CloseFrame {
            code,
            reason: Utf8Bytes::from_static(reason),
        })))
        .await;
}

async fn handle_socket(mut socket: WebSocket, state: AppState, stream_key: String, remote: String) {
    if stream_key.trim().is_empty() || stream_key.contains('/') {
        warn!("【WS】非法推流路径 uri=/ws/publish/{}", stream_key);
        close_with(&mut socket, 1007, "路径必须为 /ws/publish/{stream_key}").await;
        return;
    }

    let mut room = state.rooms.find_by_stream_key(&stream_key);
    if room.is_none() {
        if !state.config.livebridge.rtmp.accept_unknown_stream_keys {
            warn!("【WS】未注册的 stream_key streamKey={}", stream_key);
            close_with(&mut socket, 1008, "stream_key 未注册").await;
            return;
        }
        match state.rooms.ensure_room_for_stream(&stream_key) {
            Ok(created) => room = Some(created),
            Err(err) => {
                // 非法 key（长度/字符集越界）直接拒绝，避免它进 URL、房间名和日志
                warn!(
                    "【WS】拒绝非法 stream_key streamKey={} reason={}",
                    stream_key, err.message
                );
                close_with(&mut socket, 1008, "stream_key 非法").await;
                return;
            }
        }
    }
    let room = room.unwrap();

    let stream = state.streams.get_or_create(&stream_key);
    let token = CancellationToken::new();
    if !stream.start_publish(token.clone()) {
        warn!("【WS】重复推流被拒绝 streamKey={}", stream_key);
        close_with(&mut socket, 1008, "该 stream_key 正在推流中").await;
        return;
    }

    info!(
        "【WS】推流连接建立 streamKey={} roomId={} remote={}",
        stream_key, room.room_id, remote
    );

    let ack = format!(
        "{{\"status\":\"ready\",\"streamKey\":\"{}\",\"roomId\":\"{}\"}}",
        stream_key, room.room_id
    );
    if socket.send(Message::Text(ack.into())).await.is_err() {
        stream.stop_publish();
        return;
    }

    let idle_ms = state.config.livebridge.rtmp.publish_idle_timeout_ms;
    let end_reason;
    loop {
        let outcome = tokio::select! {
            biased;
            _ = token.cancelled() => {
                end_reason = "连接断开";
                break;
            }
            outcome = recv_with_timeout(&mut socket, idle_ms) => outcome,
        };
        match outcome {
            RecvOutcome::Message(Message::Text(text)) => {
                if text.as_str().contains("\"ping\"") {
                    if socket
                        .send(Message::Text("{\"type\":\"pong\"}".into()))
                        .await
                        .is_err()
                    {
                        end_reason = "连接断开";
                        break;
                    }
                } else {
                    debug!("【WS】忽略控制消息 {}", text.as_str());
                }
            }
            RecvOutcome::Message(Message::Binary(bytes)) => {
                dispatch_binary(&stream, &bytes);
            }
            RecvOutcome::Message(Message::Close(_)) => {
                end_reason = "连接断开";
                break;
            }
            RecvOutcome::Message(_) => {}
            RecvOutcome::Closed => {
                end_reason = "连接断开";
                break;
            }
            RecvOutcome::Idle => {
                warn!("【WS】读空闲超时，主动断开 streamKey={}", stream_key);
                end_reason = "读空闲超时";
                break;
            }
            RecvOutcome::Error(err) => {
                warn!("【WS】接收异常 streamKey={} error={}", stream_key, err);
                end_reason = "接收异常";
                break;
            }
        }
    }
    stream.stop_publish();
    info!(
        "【WS】推流结束 streamKey={} 原因={}",
        stream_key, end_reason
    );
}

fn dispatch_binary(stream: &std::sync::Arc<crate::stream::LiveStream>, bytes: &Bytes) {
    let size = bytes.len();
    if size <= HEADER_BYTES || size > MAX_BODY_BYTES {
        return;
    }
    let tag_type = bytes[0];
    let timestamp = i64::from_be_bytes([
        bytes[1], bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7], bytes[8],
    ]);
    if tag_type != 8 && tag_type != 9 && tag_type != 18 {
        debug!("【WS】忽略未知 tag 类型 {}", tag_type);
        return;
    }
    stream.on_media(tag_type, timestamp, &bytes[HEADER_BYTES..]);
}

enum RecvOutcome {
    Message(Message),
    Closed,
    Idle,
    Error(String),
}

async fn recv_with_timeout(socket: &mut WebSocket, idle_ms: i64) -> RecvOutcome {
    let result = if idle_ms > 0 {
        match tokio::time::timeout(Duration::from_millis(idle_ms as u64), socket.recv()).await {
            Err(_) => return RecvOutcome::Idle,
            Ok(result) => result,
        }
    } else {
        socket.recv().await
    };
    match result {
        None => RecvOutcome::Closed,
        Some(Ok(message)) => RecvOutcome::Message(message),
        Some(Err(err)) => RecvOutcome::Error(err.to_string()),
    }
}
