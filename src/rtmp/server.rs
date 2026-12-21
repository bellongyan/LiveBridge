use crate::config::Config;
use crate::rtmp::amf::{self, AmfValue};
use crate::rtmp::chunk::{
    RtmpChunkDecoder, RtmpMessage, AUDIO, COMMAND_AMF0, COMMAND_AMF3, DATA_AMF0, VIDEO,
};
use crate::rtmp::writer::RtmpWriter;
use crate::service::{RoomService, StreamRegistry};
use crate::stream::LiveStream;
use rand::RngCore;
use std::io;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::io::AsyncReadExt;
use tokio::net::tcp::OwnedReadHalf;
use tokio::net::{TcpListener, TcpStream};
use tokio::task::JoinHandle;
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;
use tracing::{debug, info, warn};

const HANDSHAKE_SIZE: usize = 1536;
const C0C1_SIZE: usize = 1 + HANDSHAKE_SIZE;

pub struct RtmpStatus {
    listening: AtomicBool,
}

impl Default for RtmpStatus {
    fn default() -> Self {
        Self::new()
    }
}

impl RtmpStatus {
    pub fn new() -> Self {
        Self {
            listening: AtomicBool::new(false),
        }
    }

    pub fn set_listening(&self, value: bool) {
        self.listening.store(value, Ordering::SeqCst);
    }

    pub fn is_listening(&self) -> bool {
        self.listening.load(Ordering::SeqCst)
    }
}

#[derive(Clone)]
pub struct RtmpContext {
    pub config: Arc<Config>,
    pub room_service: Arc<RoomService>,
    pub stream_registry: Arc<StreamRegistry>,
    pub status: Arc<RtmpStatus>,
}

/// 启动 RTMP 推流服务端（独立端口，默认 1935）。
pub async fn spawn_server(ctx: RtmpContext) -> io::Result<Option<JoinHandle<()>>> {
    let rtmp_cfg = ctx.config.livebridge.rtmp.clone();
    if !rtmp_cfg.enabled {
        warn!("【RTMP】推流服务已被配置关闭（livebridge.rtmp.enabled=false）");
        return Ok(None);
    }
    let listener = TcpListener::bind(("0.0.0.0", rtmp_cfg.port))
        .await
        .map_err(|e| {
            io::Error::new(
                e.kind(),
                format!(
                    "RTMP 服务启动失败，端口 {} 可能已被占用：{}",
                    rtmp_cfg.port, e
                ),
            )
        })?;
    let bound_port = listener
        .local_addr()
        .map(|addr| addr.port())
        .unwrap_or(rtmp_cfg.port);
    ctx.status.set_listening(true);
    info!(
        "【RTMP】服务已启动 0.0.0.0:{} 推流地址 rtmp://localhost:{}/{}/{{streamKey}}",
        bound_port, bound_port, rtmp_cfg.app_name
    );
    let handle = tokio::spawn(async move {
        loop {
            match listener.accept().await {
                Ok((stream, remote)) => {
                    let ctx = ctx.clone();
                    tokio::spawn(async move {
                        handle_connection(stream, remote, ctx).await;
                    });
                }
                Err(err) => {
                    warn!("【RTMP】accept 失败 error={}", err);
                    tokio::time::sleep(Duration::from_millis(100)).await;
                }
            }
        }
    });
    Ok(Some(handle))
}

struct ConnBuffer {
    stream: OwnedReadHalf,
    buf: Vec<u8>,
    start: usize,
}

impl ConnBuffer {
    fn available(&self) -> usize {
        self.buf.len() - self.start
    }

    fn slice(&self) -> &[u8] {
        &self.buf[self.start..]
    }

    fn consume(&mut self, n: usize) {
        self.start = (self.start + n).min(self.buf.len());
    }

    fn compact(&mut self) {
        if self.start > 0 {
            self.buf.drain(..self.start);
            self.start = 0;
        }
    }

    fn take(&mut self, n: usize) -> Vec<u8> {
        let out = self.buf[self.start..self.start + n].to_vec();
        self.start += n;
        out
    }

    async fn ensure(&mut self, needed: usize, idle: Option<Duration>) -> io::Result<bool> {
        while self.available() < needed {
            self.compact();
            let mut tmp = [0u8; 8192];
            let n = match idle {
                Some(duration) => match timeout(duration, self.stream.read(&mut tmp)).await {
                    Err(_) => {
                        return Err(io::Error::new(io::ErrorKind::TimedOut, "idle timeout"));
                    }
                    Ok(result) => result?,
                },
                None => self.stream.read(&mut tmp).await?,
            };
            if n == 0 {
                return Ok(false);
            }
            self.buf.extend_from_slice(&tmp[..n]);
        }
        Ok(true)
    }
}

async fn read_more(stream: &mut OwnedReadHalf, idle: Option<Duration>) -> io::Result<Vec<u8>> {
    let mut tmp = [0u8; 8192];
    let n = match idle {
        Some(duration) => match timeout(duration, stream.read(&mut tmp)).await {
            Err(_) => return Err(io::Error::new(io::ErrorKind::TimedOut, "idle timeout")),
            Ok(result) => result?,
        },
        None => stream.read(&mut tmp).await?,
    };
    Ok(tmp[..n].to_vec())
}

fn idle_duration(ctx: &RtmpContext) -> Option<Duration> {
    let ms = ctx.config.livebridge.rtmp.publish_idle_timeout_ms;
    if ms > 0 {
        Some(Duration::from_millis(ms as u64))
    } else {
        None
    }
}

async fn handle_connection(stream: TcpStream, remote: SocketAddr, ctx: RtmpContext) {
    let remote_label = remote.to_string();
    info!("【RTMP】连接建立 remote={}", remote_label);
    let _ = stream.set_nodelay(true);
    let (read_half, write_half) = stream.into_split();
    let mut conn = ConnBuffer {
        stream: read_half,
        buf: Vec::with_capacity(8192),
        start: 0,
    };
    let mut writer = RtmpWriter::new(write_half);
    let idle = idle_duration(&ctx);

    // 握手：C0+C1 -> S0+S1+S2 -> C2
    match conn.ensure(C0C1_SIZE, idle).await {
        Ok(false) => return,
        Ok(true) => {}
        Err(err) if err.kind() == io::ErrorKind::TimedOut => {
            warn!("【RTMP】握手超时 remote={}", remote_label);
            return;
        }
        Err(err) => {
            warn!("【RTMP】握手读取失败 remote={} error={}", remote_label, err);
            return;
        }
    }
    let c0c1 = conn.take(C0C1_SIZE);
    if c0c1[0] != 0x03 {
        debug!(
            "【RTMP】不支持的握手版本 remote={} version={}",
            remote_label, c0c1[0]
        );
        return;
    }
    let mut response = Vec::with_capacity(1 + HANDSHAKE_SIZE * 2);
    response.push(0x03);
    // S1: time=0, zero=0, random
    response.extend_from_slice(&[0u8; 8]);
    let mut random = vec![0u8; HANDSHAKE_SIZE - 8];
    rand::thread_rng().fill_bytes(&mut random);
    response.extend_from_slice(&random);
    // S2: 回显 C1（time、time2、random）
    response.extend_from_slice(&c0c1[1..5]);
    response.extend_from_slice(&c0c1[1..5]);
    response.extend_from_slice(&c0c1[9..C0C1_SIZE]);
    if let Err(err) = writer.write_raw(&response).await {
        warn!(
            "【RTMP】握手响应写出失败 remote={} error={}",
            remote_label, err
        );
        return;
    }
    match conn.ensure(HANDSHAKE_SIZE, idle).await {
        Ok(false) => return,
        Ok(true) => {
            conn.take(HANDSHAKE_SIZE);
        }
        Err(err) if err.kind() == io::ErrorKind::TimedOut => {
            warn!("【RTMP】握手 C2 超时 remote={}", remote_label);
            return;
        }
        Err(err) => {
            warn!(
                "【RTMP】握手 C2 读取失败 remote={} error={}",
                remote_label, err
            );
            return;
        }
    }

    let mut decoder = RtmpChunkDecoder::new();
    let mut session = RtmpSession::new(ctx.clone(), remote_label.clone());

    let mut stop_reason = "连接断开";
    let mut idle_timeout = false;
    let mut connection_error: Option<String> = None;

    'outer: loop {
        let mut close = false;
        loop {
            let decoded = {
                let slice = conn.slice();
                decoder.decode(slice)
            };
            match decoded {
                Ok(Some((message_opt, consumed))) => {
                    conn.consume(consumed);
                    if let Some(message) = message_opt {
                        match session.handle(message, &mut writer).await {
                            Ok(should_close) => {
                                if should_close {
                                    close = true;
                                    break;
                                }
                            }
                            Err(err) => {
                                connection_error = Some(err.to_string());
                                close = true;
                                break;
                            }
                        }
                    }
                }
                Ok(None) => break,
                Err(err) => {
                    connection_error = Some(err.clone());
                    close = true;
                    break;
                }
            }
        }
        if close {
            break 'outer;
        }
        conn.compact();

        let cancel_fut = async {
            match (&session.cancel_token, session.publishing) {
                (Some(token), true) => token.cancelled().await,
                _ => std::future::pending::<()>().await,
            }
        };
        let read_result = tokio::select! {
            biased;
            _ = cancel_fut => {
                stop_reason = "连接断开";
                break 'outer;
            }
            result = read_more(&mut conn.stream, idle) => result,
        };
        match read_result {
            Ok(bytes) if bytes.is_empty() => {
                stop_reason = "连接断开";
                break 'outer;
            }
            Ok(bytes) => conn.buf.extend_from_slice(&bytes),
            Err(err) if err.kind() == io::ErrorKind::TimedOut => {
                idle_timeout = true;
                stop_reason = "读空闲超时";
                break 'outer;
            }
            Err(err) => {
                connection_error = Some(err.to_string());
                stop_reason = "连接异常";
                break 'outer;
            }
        }
    }

    if idle_timeout {
        warn!(
            "【RTMP】读空闲超时，主动断开 remote={} streamKey={}",
            remote_label,
            session.stream_key.as_deref().unwrap_or("-")
        );
    } else if let Some(reason) = &connection_error {
        warn!(
            "【RTMP】连接异常 remote={} streamKey={} error={}",
            remote_label,
            session.stream_key.as_deref().unwrap_or("-"),
            reason
        );
    }
    session.stop_publishing(stop_reason);
    info!(
        "【RTMP】连接关闭 remote={} streamKey={}",
        remote_label,
        session.stream_key.as_deref().unwrap_or("-")
    );
}

struct RtmpSession {
    ctx: RtmpContext,
    remote: String,
    app_name: Option<String>,
    connected: bool,
    publishing: bool,
    stream_key: Option<String>,
    live_stream: Option<Arc<LiveStream>>,
    cancel_token: Option<CancellationToken>,
    media_packets: u64,
}

impl RtmpSession {
    fn new(ctx: RtmpContext, remote: String) -> Self {
        Self {
            ctx,
            remote,
            app_name: None,
            connected: false,
            publishing: false,
            stream_key: None,
            live_stream: None,
            cancel_token: None,
            media_packets: 0,
        }
    }

    async fn handle(&mut self, message: RtmpMessage, writer: &mut RtmpWriter) -> io::Result<bool> {
        match message.msg_type {
            COMMAND_AMF0 => self.handle_command(&message.payload, writer).await,
            COMMAND_AMF3 => {
                if message.payload.len() > 1 {
                    let payload = message.payload[1..].to_vec();
                    self.handle_command(&payload, writer).await
                } else {
                    Ok(false)
                }
            }
            AUDIO | VIDEO | DATA_AMF0 => {
                self.handle_media(&message);
                Ok(false)
            }
            _ => Ok(false),
        }
    }

    fn handle_media(&mut self, message: &RtmpMessage) {
        if !self.publishing {
            return;
        }
        let Some(stream) = &self.live_stream else {
            return;
        };
        if self.media_packets == 0 {
            info!(
                "【RTMP】收到首个媒体包 streamKey={} type={} ts={} size={}",
                self.stream_key.as_deref().unwrap_or("-"),
                message.msg_type,
                message.timestamp,
                message.payload.len()
            );
        }
        self.media_packets += 1;
        stream.on_media(message.msg_type, message.timestamp, &message.payload);
    }

    async fn handle_command(
        &mut self,
        payload: &[u8],
        writer: &mut RtmpWriter,
    ) -> io::Result<bool> {
        let values = match amf::decode(payload) {
            Ok(values) => values,
            Err(err) => {
                warn!(
                    "【RTMP】AMF0 解码失败 remote={} streamKey={} error={}",
                    self.remote,
                    self.stream_key.as_deref().unwrap_or("-"),
                    err
                );
                return Ok(true);
            }
        };
        let Some(command) = values.first().and_then(|value| value.as_str()) else {
            return Ok(false);
        };
        let transaction_id = values
            .get(1)
            .and_then(|value| value.as_f64())
            .unwrap_or(0.0);
        let command = command.to_string();

        match command.as_str() {
            "connect" => self.on_connect(transaction_id, &values, writer).await,
            "releaseStream" | "FCPublish" | "_checkbw" => {
                writer
                    .send_result(transaction_id, &[AmfValue::Null])
                    .await?;
                Ok(false)
            }
            "createStream" => {
                writer
                    .send_result(transaction_id, &[AmfValue::Number(1.0)])
                    .await?;
                Ok(false)
            }
            "publish" => self.on_publish(&values, writer).await,
            "play" | "play2" => {
                writer
                    .send_on_status(
                        1.0,
                        "error",
                        "NetStream.Play.Failed",
                        "请使用 HTTP-FLV 或 HLS 地址播放",
                    )
                    .await?;
                Ok(true)
            }
            "deleteStream" | "closeStream" | "FCUnpublish" => {
                self.stop_publishing("客户端主动断流");
                Ok(false)
            }
            "getStreamLength" => {
                writer
                    .send_result(transaction_id, &[AmfValue::Number(0.0)])
                    .await?;
                Ok(false)
            }
            other => {
                debug!("【RTMP】忽略命令 command={} remote={}", other, self.remote);
                Ok(false)
            }
        }
    }

    async fn on_connect(
        &mut self,
        transaction_id: f64,
        values: &[AmfValue],
        writer: &mut RtmpWriter,
    ) -> io::Result<bool> {
        let mut app = String::new();
        if let Some(AmfValue::Object(_)) = values.get(2) {
            if let Some(AmfValue::String(text)) = values[2].get("app") {
                app = text.clone();
            }
        }
        if let Some(index) = app.find('?') {
            app.truncate(index);
        }
        let rtmp_cfg = &self.ctx.config.livebridge.rtmp;
        if !app.trim().is_empty() && app != rtmp_cfg.app_name {
            warn!(
                "【RTMP】应用名不匹配 remote={} app={} 期望={}",
                self.remote, app, rtmp_cfg.app_name
            );
            writer
                .send_error(
                    transaction_id,
                    "NetConnection.Connect.Rejected",
                    &format!(
                        "推流地址应为 rtmp://host:{}/{}/{{stream_key}}",
                        rtmp_cfg.port, rtmp_cfg.app_name
                    ),
                )
                .await?;
            return Ok(true);
        }
        self.app_name = Some(if app.trim().is_empty() {
            rtmp_cfg.app_name.clone()
        } else {
            app
        });
        self.connected = true;

        let server_info = amf::object(vec![
            ("fmsVer", AmfValue::String("FMS/3,5,7,7009".to_string())),
            ("capabilities", AmfValue::Number(31.0)),
            ("mode", AmfValue::Number(1.0)),
        ]);
        let status = amf::object(vec![
            ("level", AmfValue::String("status".to_string())),
            (
                "code",
                AmfValue::String("NetConnection.Connect.Success".to_string()),
            ),
            (
                "description",
                AmfValue::String("LiveBridge 连接成功".to_string()),
            ),
            ("objectEncoding", AmfValue::Number(0.0)),
        ]);
        writer.send_window_ack_size(2_500_000).await?;
        writer.send_peer_bandwidth(2_500_000, 2).await?;
        writer
            .send_result(transaction_id, &[server_info, status])
            .await?;
        info!(
            "【RTMP】connect remote={} app={}",
            self.remote,
            self.app_name.as_deref().unwrap_or("-")
        );
        Ok(false)
    }

    async fn on_publish(
        &mut self,
        values: &[AmfValue],
        writer: &mut RtmpWriter,
    ) -> io::Result<bool> {
        if !self.connected {
            writer
                .send_error(
                    0.0,
                    "NetConnection.Connect.Rejected",
                    "请先发送 connect 命令",
                )
                .await?;
            return Ok(true);
        }
        let mut name = values.get(3).map(amf_to_display).unwrap_or_default();
        if let Some(index) = name.find('?') {
            name.truncate(index);
        }
        if name.trim().is_empty() {
            writer
                .send_on_status(1.0, "error", "NetStream.Publish.BadName", "stream_key 为空")
                .await?;
            return Ok(true);
        }

        let mut room = self.ctx.room_service.find_by_stream_key(&name);
        if room.is_none() {
            if !self.ctx.config.livebridge.rtmp.accept_unknown_stream_keys {
                warn!(
                    "【RTMP】拒绝未注册的推流密钥 streamKey={} remote={}",
                    name, self.remote
                );
                writer
                    .send_on_status(
                        1.0,
                        "error",
                        "NetStream.Publish.BadName",
                        "stream_key 未注册，请先调用 POST /api/rooms 创建直播间",
                    )
                    .await?;
                return Ok(true);
            }
            match self.ctx.room_service.ensure_room_for_stream(&name) {
                Ok(created) => room = Some(created),
                Err(err) => {
                    warn!(
                        "【RTMP】拒绝非法推流密钥 streamKey={} remote={} reason={}",
                        name, self.remote, err.message
                    );
                    writer
                        .send_on_status(1.0, "error", "NetStream.Publish.BadName", &err.message)
                        .await?;
                    return Ok(true);
                }
            }
        }
        let room = room.unwrap();

        let stream = self.ctx.stream_registry.get_or_create(&name);
        let token = CancellationToken::new();
        if !stream.start_publish(token.clone()) {
            warn!(
                "【RTMP】重复推流被拒绝 streamKey={} remote={}",
                name, self.remote
            );
            writer
                .send_on_status(
                    1.0,
                    "error",
                    "NetStream.Publish.BadName",
                    "该 stream_key 正在推流中，请先断开原推流端",
                )
                .await?;
            return Ok(true);
        }

        self.live_stream = Some(stream);
        self.stream_key = Some(name.clone());
        self.publishing = true;
        self.cancel_token = Some(token);
        self.media_packets = 0;

        writer.send_stream_begin(1).await?;
        writer
            .send_on_status(1.0, "status", "NetStream.Publish.Start", "开始推流")
            .await?;
        info!(
            "【RTMP】publish 成功 streamKey={} roomId={} remote={}",
            name, room.room_id, self.remote
        );
        Ok(false)
    }

    fn stop_publishing(&mut self, reason: &str) {
        if !self.publishing {
            return;
        }
        self.publishing = false;
        self.cancel_token = None;
        if let Some(stream) = self.live_stream.take() {
            stream.stop_publish();
        }
        info!(
            "【RTMP】推流结束 streamKey={} reason={} 媒体包={}",
            self.stream_key.as_deref().unwrap_or("-"),
            reason,
            self.media_packets
        );
    }
}

fn amf_to_display(value: &AmfValue) -> String {
    match value {
        AmfValue::String(text) => text.clone(),
        AmfValue::Number(number) => number.to_string(),
        AmfValue::Boolean(flag) => flag.to_string(),
        AmfValue::Null => "null".to_string(),
        _ => String::new(),
    }
}
